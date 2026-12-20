package com.jossephus.chuchu.service.terminal

import android.content.ClipData
import android.os.SystemClock
import android.util.Log
import com.jossephus.chuchu.model.AuthMethod
import com.jossephus.chuchu.model.MultiplexerType
import com.jossephus.chuchu.model.Transport
import com.jossephus.chuchu.service.mosh.MoshBootstrapParser
import com.jossephus.chuchu.service.mosh.MoshEndpointAddress
import com.jossephus.chuchu.service.mosh.MoshEventType
import com.jossephus.chuchu.service.mosh.MoshReconnectPolicy
import com.jossephus.chuchu.service.mosh.MoshState
import com.jossephus.chuchu.service.mosh.NativeMoshService
import com.jossephus.chuchu.service.tailnet.looksLikeTailnetHost
import com.jossephus.chuchu.plugin.Registry
import com.jossephus.chuchu.plugin.api.MultiplexerProvider
import com.jossephus.chuchu.plugin.api.ProgramStatus
import com.jossephus.chuchu.plugin.api.PtySize
import com.jossephus.chuchu.plugin.api.RemoteMultiplexerSession
import com.jossephus.chuchu.plugin.api.TransportConnectRequest
import com.jossephus.chuchu.plugin.api.TransportConnection
import com.jossephus.chuchu.plugin.api.TransportEndedException
import com.jossephus.chuchu.plugin.api.TransportFrame
import com.jossephus.chuchu.plugin.api.TransportProvider
import com.jossephus.chuchu.service.multiplexer.MultiplexerAvailability
import com.jossephus.chuchu.service.multiplexer.MultiplexerCommandResult
import com.jossephus.chuchu.service.multiplexer.MultiplexerSessionAllocator
import com.jossephus.chuchu.service.multiplexer.MultiplexerShell
import com.jossephus.chuchu.service.multiplexer.TmuxCommands
import com.jossephus.chuchu.service.multiplexer.TmuxSessionIdentity
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.io.ByteArrayOutputStream
import kotlin.coroutines.EmptyCoroutineContext
import com.jossephus.chuchu.service.ssh.HostKeyCheck
import com.jossephus.chuchu.service.ssh.HostKeyStore
import com.jossephus.chuchu.service.ssh.NativeSshService
import com.jossephus.chuchu.service.ssh.SocketDialer
import com.jossephus.chuchu.service.ssh.RemoteTerminfo
import com.jossephus.chuchu.service.ssh.SshJumpHost
import com.jossephus.chuchu.service.ssh.SshServerBanner
import com.jossephus.chuchu.service.ssh.TailscaleStatusChecker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

enum class SessionStatus {
    Disconnected,
    Connecting,
    Reconnecting,
    Connected,
    Error,
}

data class SessionState(
    val status: SessionStatus = SessionStatus.Disconnected,
    val sessionKey: String? = null,
    val snapshot: TerminalSnapshot? = null,
    val title: String? = null,
    val pwd: String? = null,
    val bellCount: Int = 0,
    val programStatus: ProgramStatus? = null,
    val progress: TerminalProgress? = null,
    val nativeVersion: String? = null,
    val reconnectAttempt: Int = 0,
    val error: String? = null,
    val handle: Long = 0,
)

data class HostKeyPrompt(
    val host: String,
    val port: Int,
    val algorithm: String,
    val fingerprint: String,
    val previousFingerprint: String?,
)

class TerminalSessionEngine(
    private val publishClipboardText: (String) -> Unit,
    private val scope: CoroutineScope,
    private val localShellService: NativeLocalShellService,
    private val hostKeyStore: HostKeyStore,
    private val tailscaleStatusChecker: TailscaleStatusChecker,
    private val multiplexers: Registry<MultiplexerProvider>,
    private val transports: Registry<TransportProvider>,
    private val dialer: SocketDialer,
    /** Reads the "install terminfo on servers" setting at connect time. */
    private val ensureRemoteTerminfo: () -> Boolean,
    private val onHostKeyVerificationRequired: ((HostKeyPrompt, ByteArray) -> Unit)? = null,
    // A snapshot is only worth building while a screen is watching it: with the user on another
    // page there is nobody to read the frames, and serialising them still burns CPU. The native
    // terminal keeps consuming output either way, so re-attaching just paints the current state.
    private val hasAttachedClient: () -> Boolean = { true },
) {
    private data class ConnectionParams(
        val host: String,
        val port: Int,
        val username: String,
        val password: String,
        val authMethod: AuthMethod,
        val publicKeyOpenSsh: String,
        val privateKeyPem: String,
        val keyPassphrase: String,
        val transport: Transport,
        val postConnectCommand: String? = null,
        val multiplexer: MultiplexerType? = null,
        val multiplexerSessionName: String? = null,
        val multiplexerCreateIfMissing: Boolean = true,
        val jumpHost: SshJumpHost? = null,
        val transportId: String? = null,
        val transportTarget: String? = null,
        val tmuxSessionIdentity: TmuxSessionIdentity? = null,
    )

    private val dispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r ->
                Thread(r, "terminal-session").apply { isDaemon = true }
            }
            .asCoroutineDispatcher()
    @Volatile private var disposed = false

    private val paintPace = PaintPaceGate()

    private val bridge = GhosttyBridge()
    private val moshContact = MoshContactTracker()
    private val nativeSsh = NativeSshService(hostKeyPolicy = ::verifyHostKey, dialer = dialer)
    private val moshService = NativeMoshService()
    private var pluginConnection: TransportConnection? = null
    private var pluginProvider: TransportProvider? = null
    private class PinnedTarget(val value: String?)
    @Volatile private var pinnedTarget: PinnedTarget? = null
    private val _attachedTarget = MutableStateFlow<String?>(null)

    val attachedTarget: StateFlow<String?>
        get() = _attachedTarget

    private var handle: Long = 0L
    private var readJob: Job? = null
    private var cols = 80
    private var rows = 24
    private var screenWidth = 0
    private var screenHeight = 0
    private var cellWidth = 1
    private var cellHeight = 1
    private var lastSnapshotAtMs = 0L
    private var snapshotScheduled = false
    private var snapshotJob: Job? = null
    private val readWake = Channel<Unit>(Channel.CONFLATED)
    private var lastInputAtMs = 0L
    private var viewportAtActive = true
    private val snapshotIntervalMs = 16L
    private val renderHold = RenderHoldGate()
    private var renderHoldJob: Job? = null
    private var title: String? = null
    private var pwd: String? = null
    private val programStatus = ProgramStatusRecords()
    private var progress: TerminalProgress? = null
    private var progressExpiry: Job? = null
    private val _alerts =
        MutableSharedFlow<TerminalAlert>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Bells and desktop notifications, including those from while no screen was attached. */
    val alerts: SharedFlow<TerminalAlert> = _alerts.asSharedFlow()
    private val _closeRequests =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Emits when the local shell has ended and its tab should close (see [localShellExit]). */
    val closeRequests: SharedFlow<Unit> = _closeRequests.asSharedFlow()

    /** Set once the local shell has ended with a notice on screen; input then only closes the tab. */
    @Volatile private var localShellEnded = false
    @Volatile private var localShellExitStatus: Int? = null
    private var images: List<ImagePlacement> = emptyList()
    private var pendingColorScheme: Int? = null
    private var pendingDefaultColors: DefaultColors? = null
    @Volatile private var lastConnectionParams: ConnectionParams? = null
    private var reconnectJob: Job? = null
    private var remoteResizeJob: Job? = null
    private var disconnectRequested = false


    private val nativeVersion =
        if (bridge.isLoaded()) {
            runCatching { bridge.nativeVersion() }.getOrNull()
        } else {
            null
        }

    private val _state = MutableStateFlow(SessionState(nativeVersion = nativeVersion))
    val state: StateFlow<SessionState> = _state.asStateFlow()

    data class DefaultColors(
        val fg: IntArray?,
        val bg: IntArray?,
        val cursor: IntArray?,
        val palette: ByteArray?,
    )

    private val _hostKeyPrompt = MutableStateFlow<HostKeyPrompt?>(null)
    val hostKeyPrompt: StateFlow<HostKeyPrompt?> = _hostKeyPrompt.asStateFlow()
    private var hostKeyDecision: CompletableDeferred<Boolean>? = null

    fun connect(
        host: String,
        port: Int,
        username: String,
        password: String,
        authMethod: AuthMethod,
        publicKeyOpenSsh: String,
        privateKeyPem: String,
        keyPassphrase: String,
        transport: Transport,
        sessionKey: String,
        postConnectCommand: String? = null,
        multiplexer: MultiplexerType? = null,
        multiplexerSessionName: String? = null,
        multiplexerCreateIfMissing: Boolean = true,
        jumpHost: SshJumpHost? = null,
        transportId: String? = null,
        transportTarget: String? = null,
        tmuxSessionIdentity: TmuxSessionIdentity? = null,
    ): Job {
        disconnectRequested = false
        val params =
            ConnectionParams(
                host = host,
                port = port,
                username = username,
                password = password,
                authMethod = authMethod,
                publicKeyOpenSsh = publicKeyOpenSsh,
                privateKeyPem = privateKeyPem,
                keyPassphrase = keyPassphrase,
                transport = transport,
                postConnectCommand = postConnectCommand,
                multiplexer = multiplexer,
                multiplexerSessionName = multiplexerSessionName,
                multiplexerCreateIfMissing = multiplexerCreateIfMissing,
                jumpHost = jumpHost,
                transportId = transportId,
                transportTarget = transportTarget,
                tmuxSessionIdentity = tmuxSessionIdentity,
            )
        lastConnectionParams = params
        return scope.launch(dispatcher) {
            reconnectJob?.cancel()
            reconnectJob = null
            _state.value =
                _state.value.copy(
                    status = SessionStatus.Connecting,
                    error = null,
                    reconnectAttempt = 0,
                    sessionKey = sessionKey,
                )
            if (!bridge.isLoaded()) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error =
                            "Native terminal library ${bridge.nativeStatus()}. Check ABI/NDK build.",
                    )
                return@launch
            }
            if (
                transport != Transport.Mosh &&
                    transport != Transport.LocalShell &&
                    transport != Transport.Plugin &&
                    !nativeSsh.isAvailable()
            ) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Native SSH unavailable. Check ABI/NDK build.",
                    )
                return@launch
            }
            if (transport == Transport.Mosh && !moshService.isLoaded) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Native mosh unavailable. Check ABI/NDK build.",
                    )
                return@launch
            }
            if (transport == Transport.Mosh && jumpHost != null) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Mosh cannot connect through a jump host. Use SSH for this server.",
                    )
                return@launch
            }
            if (transport == Transport.Mosh && jumpHost != null) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Mosh cannot connect through a jump host. Use SSH for this server.",
                    )
                return@launch
            }
            if (transport.needsUsername && username.isBlank()) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Username required",
                    )
                return@launch
            }
            val multiplexerAvailability = checkMultiplexerAvailability(params)
            val multiplexerError = multiplexerAvailabilityErrorMessage(
                availability = multiplexerAvailability,
                selectedType = params.multiplexer,
            )
            if (multiplexerError != null) {
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = multiplexerError,
                    )
                return@launch
            }
            try {
                verifyTmuxSession(params)
                // The old reader must not consume bytes from the newly opened connection.
                readJob?.cancel()
                readJob = null
                establishConnection(params, username)
                _state.value =
                    _state.value.copy(
                        status = SessionStatus.Connected,
                        error = null,
                        reconnectAttempt = 0,
                        sessionKey = sessionKey,
                    )
                requestSnapshot(force = true)
                startReadLoop()
                sendStartupCommand(params)
            } catch (e: LinkageError) {
                Log.e("TerminalSession", "Connect failed", e)
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "Native terminal backend unavailable: ${e.message}",
                    )
            } catch (e: Exception) {
                Log.e("TerminalSession", "Connect failed", e)
                _state.value =
                    SessionState(
                        status = SessionStatus.Error,
                        sessionKey = sessionKey,
                        error = "${e::class.simpleName}: ${e.message}",
                    )
            }
        }
    }

    /**
     * Paint the current terminal state now, even if no frames were being built.
     *
     * Called when a screen starts watching this session again: [emitSnapshot] drops frames while
     * nobody is attached, so without this the terminal would stay blank on a quiet session until
     * the remote happens to send another byte.
     */
    fun repaintNow() {
        // Serialising a snapshot is native work, so it stays on the session thread like every other
        // read of the terminal state; the caller is usually the UI thread.
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            // The coalescer measures against the last paint; attaching must not wait it out.
            lastSnapshotAtMs = 0L
            snapshotJob?.cancel()
            snapshotScheduled = false
            requestSnapshot(force = true)
        }
    }

    fun writeKey(
        key: Int,
        codepoint: Int,
        mods: Int,
        action: Int,
        utf8: String? = null,
        consumedMods: Int = 0,
    ) {
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            val encoded =
                bridge.nativeEncodeKey(handle, key, codepoint, mods, action, utf8, consumedMods) ?: return@launch
            if (encoded.isEmpty()) return@launch
            try {
                writeRemote(encoded)
            } catch (_: Exception) {}
        }
    }

    fun writeText(text: String) {
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            if (text.isEmpty()) return@launch
            try {
                writeRemote(text.toByteArray(Charsets.UTF_8))
            } catch (_: Exception) {}
        }
    }

    fun writePaste(text: String) {
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            if (text.isEmpty()) return@launch
            val encoded = bridge.nativeEncodePaste(handle, text) ?: return@launch
            if (encoded.isEmpty()) return@launch
            try {
                writeRemote(encoded)
            } catch (_: Exception) {}
        }
    }

    fun setColorScheme(isDark: Boolean) {
        val scheme = if (isDark) 1 else 0
        pendingColorScheme = scheme
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            bridge.nativeSetColorScheme(handle, scheme)
        }
    }

    fun setDefaultColors(fg: IntArray?, bg: IntArray?, cursor: IntArray?, palette: ByteArray?) {
        pendingDefaultColors = DefaultColors(fg, bg, cursor, palette)
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            bridge.nativeSetDefaultColors(handle, fg, bg, cursor, palette)
            requestSnapshot(force = true)
        }
    }

    fun sendFocusEvent(focused: Boolean) {
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            val encoded = bridge.nativeEncodeFocus(handle, focused) ?: return@launch
            if (encoded.isEmpty()) return@launch
            try {
                writeRemote(encoded)
            } catch (_: Exception) {}
        }
    }

    fun sendMouseEvent(
        action: Int,
        button: Int,
        mods: Int,
        x: Float,
        y: Float,
        anyButtonPressed: Boolean,
        trackLastCell: Boolean,
    ) {
        scope.launch(dispatcher) {
            if (handle == 0L) return@launch
            val encoded =
                bridge.nativeEncodeMouse(
                    handle,
                    action,
                    button,
                    mods,
                    x,
                    y,
                    anyButtonPressed,
                    trackLastCell,
                ) ?: return@launch
            if (encoded.isEmpty()) return@launch
            try {
                writeRemote(encoded)
            } catch (_: Exception) {}
        }
    }

    fun resize(
        newCols: Int,
        newRows: Int,
        newCellWidth: Int,
        newCellHeight: Int,
        newScreenWidth: Int,
        newScreenHeight: Int,
    ) {
        scope.launch(dispatcher) {
            try {
                if (newCols <= 0 || newRows <= 0) return@launch
                if (newCellWidth <= 0 || newCellHeight <= 0) return@launch
                cols = newCols
                rows = newRows
                cellWidth = newCellWidth
                cellHeight = newCellHeight
                screenWidth = newScreenWidth
                screenHeight = newScreenHeight
                if (handle != 0L) {
                    bridge.nativeResize(handle, cols, rows, cellWidth, cellHeight)
                    // Flush pty output from the resize (e.g. the DEC 2048 in-band
                    // size report) so Textual-based TUIs detect the resize.
                    flushPtyWrites(fromRemoteOutput = true)
                    bridge.nativeSetMouseEncodingSize(
                        handle,
                        screenWidth,
                        screenHeight,
                        cellWidth,
                        cellHeight,
                        0,
                        0,
                        0,
                        0,
                    )
                    scheduleRemoteResize()
                    requestSnapshot(force = true)
                }
            } catch (e: Exception) {
                handleResizeFailure(e)
            }
        }
    }

    /**
     * Resizes the remote pty once the size stops changing. The keyboard animation
     * changes the grid on most of its frames; each remote resize sends SIGWINCH, so the
     * shell redrew its prompt ~13 times per keyboard toggle (about 10 KB over SSH, and
     * visible stutter on a slow link). The local grid still follows every frame.
     */
    private fun scheduleRemoteResize() {
        remoteResizeJob?.cancel()
        remoteResizeJob =
            scope.launch(dispatcher) {
                delay(REMOTE_RESIZE_SETTLE_MS)
                try {
                    resizeRemote(cols, rows, ptyWidthPx(), ptyHeightPx())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    handleResizeFailure(e)
                }
            }
    }

    private fun handleResizeFailure(e: Exception) {
        Log.e("TerminalSession", "Resize failed", e)
        val transport = lastConnectionParams?.transport
        val shouldReconnect =
            !disconnectRequested &&
                lastConnectionParams != null &&
                readLoopExitAction(transport) == ReadLoopExitAction.AutomaticReconnect
        if (shouldReconnect) {
            scheduleReconnect("Connection interrupted: ${e.message ?: "resize failed"}")
        } else {
            if (transport == Transport.Mosh) {
                readJob?.cancel()
                readJob = null
                moshService.close()
            }
            _state.value =
                _state.value.copy(
                    status = SessionStatus.Error,
                    error = "Resize failed: ${e.message}",
                )
        }
    }

    fun onUserInteraction() {
        pluginConnection?.onUserInteraction()
    }

    // Read on the connect path, written from the repository when the selected tab changes.
    @Volatile private var isActive = false

    /** Marks this tab as the one on screen (or not); see TransportConnection.setActive. */
    fun setActive(active: Boolean) {
        isActive = active
        pluginConnection?.setActive(active)
    }

    fun scroll(delta: Int, x: Float, y: Float) {
        scope.launch(dispatcher) {
            if (handle == 0L || delta == 0) {
                return@launch
            }
            bridge.nativeScroll(handle, delta, x, y)
            viewportAtActive = false
            flushPtyWrites()
            requestSnapshot(force = true)
        }
    }

    fun scrollToActive() {
        scope.launch(dispatcher) {
            if (handle == 0L || viewportAtActive) return@launch
            bridge.nativeScrollToActive(handle)
            viewportAtActive = true
            requestSnapshot(force = true)
        }
    }

    suspend fun sftpListDirectory(path: String): List<String> =
        withContext(dispatcher) { nativeSsh.sftpListDirectory(path) }

    suspend fun sftpRealpath(path: String): String =
        withContext(dispatcher) { nativeSsh.sftpRealpath(path) }

    suspend fun sftpOpenWrite(path: String) =
        withContext(dispatcher) { nativeSsh.sftpOpenWrite(path) }

    suspend fun sftpWriteChunk(data: ByteArray): Int =
        withContext(dispatcher) { nativeSsh.sftpWriteChunk(data) }

    suspend fun sftpCloseWrite() =
        withContext(dispatcher) { nativeSsh.sftpCloseWrite() }

    suspend fun sftpOpenRead(path: String) =
        withContext(dispatcher) { nativeSsh.sftpOpenRead(path) }

    suspend fun sftpReadChunk(maxBytes: Int): ByteArray =
        withContext(dispatcher) { nativeSsh.sftpReadChunk(maxBytes) }

    suspend fun sftpCloseRead() =
        withContext(dispatcher) { nativeSsh.sftpCloseRead() }

    suspend fun sftpReadFile(path: String, maxBytes: Int): ByteArray =
        withContext(dispatcher) { nativeSsh.sftpReadFile(path, maxBytes) }

    suspend fun sftpDelete(path: String, isDirectory: Boolean) =
        withContext(dispatcher) {
            if (isDirectory) nativeSsh.sftpDeleteDirectory(path) else nativeSsh.sftpDeleteFile(path)
        }

    suspend fun checkMultiplexerAvailability(spec: TabSpec): MultiplexerAvailability =
        withContext(dispatcher) { checkMultiplexerAvailability(spec.toConnectionParams()) }

    private fun checkMultiplexerAvailability(params: ConnectionParams): MultiplexerAvailability {
        val type = params.multiplexer ?: return MultiplexerAvailability.Available
        val multiplexer = multiplexers[type.id]
            ?: return MultiplexerAvailability.UnsupportedMultiplexer(type)
        if (!params.transport.hostsMultiplexer) {
            return MultiplexerAvailability.UnsupportedTransport(params.transport)
        }
        return runCatching {
            val result = runMultiplexerCommand(params, multiplexer.availabilityCommand())
            MultiplexerAvailability.fromResult(type, result)
        }.getOrElse { error ->
            MultiplexerAvailability.Error(
                message = error.message ?: "Could not check ${type.label} on this host",
            )
        }
    }

    private fun multiplexerAvailabilityErrorMessage(
        availability: MultiplexerAvailability,
        selectedType: MultiplexerType?,
    ): String? = when (availability) {
        MultiplexerAvailability.Available -> null
        is MultiplexerAvailability.Missing ->
            "${availability.multiplexer.label} executable was not found in the remote SSH command PATH"
        is MultiplexerAvailability.UnsupportedMultiplexer ->
            "${availability.multiplexer.label} is not supported yet"
        is MultiplexerAvailability.UnsupportedTransport ->
            "${selectedType?.label ?: "Multiplexer"} is not supported for ${availability.transport}"
        is MultiplexerAvailability.Error -> availability.message
    }

    fun trackTmuxSession(identity: TmuxSessionIdentity, name: String) {
        val params = lastConnectionParams ?: return
        if (params.multiplexer != MultiplexerType.Tmux) return
        // Recovery must follow a renamed session by identity rather than recreate its old name.
        lastConnectionParams =
            params.copy(
                tmuxSessionIdentity = identity,
                multiplexerSessionName = name,
                multiplexerCreateIfMissing = false,
            )
    }

    private class TmuxSessionUnavailableException :
        IllegalStateException(
            "tmux session changed or no longer exists. Choose a session from the manager."
        )

    private suspend fun verifyTmuxSession(params: ConnectionParams) {
        val identity = params.tmuxSessionIdentity ?: return
        val result =
            runMultiplexerCommand(
                params,
                TmuxCommands.verify(identity),
                cancellationJob = currentCoroutineContext().job,
            )
        if (!result.isSuccess || result.stdout.trim() != identity.token) {
            throw TmuxSessionUnavailableException()
        }
    }

    suspend fun executeTmuxCommand(spec: TabSpec, command: String): MultiplexerCommandResult =
        withContext(dispatcher) {
            check(spec.multiplexer == MultiplexerType.Tmux && spec.usesRuntimeMultiplexer) {
                "tmux management requires an SSH connection with tmux enabled"
            }
            runMultiplexerCommand(
                spec.toConnectionParams(),
                command,
                cancellationJob = currentCoroutineContext().job,
            )
        }

    suspend fun listMultiplexerSessions(spec: TabSpec): List<RemoteMultiplexerSession> =
        withContext(dispatcher) {
            val type = spec.multiplexer ?: throw IllegalStateException("No multiplexer selected")
            val multiplexer = multiplexers[type.id]
                ?: throw IllegalStateException("${type.label} is not supported yet")
            if (!spec.transport.hostsMultiplexer) {
                throw IllegalStateException("${type.label} is not supported for ${spec.transport} connections")
            }
            val result = runMultiplexerCommand(spec.toConnectionParams(), multiplexer.listSessionsCommand())
            if (!result.isSuccess) {
                throw IllegalStateException(result.stderr.ifBlank { "Failed to list ${type.label} sessions" })
            }
            multiplexer.parseSessions(result.stdout)
        }

    suspend fun resolveMultiplexerSessionName(
        spec: TabSpec,
        localSessionNames: Collection<String>,
        reuseDetachedChuchuSession: Boolean = false,
    ): String = withContext(dispatcher) {
        val type = spec.multiplexer ?: MultiplexerType.Default
        val multiplexer = multiplexers[type.id]
            ?: throw IllegalStateException("${type.label} is not supported yet")
        if (!spec.transport.hostsMultiplexer) {
            throw IllegalStateException("${type.label} is not supported for ${spec.transport} connections")
        }
        when (val availability = checkMultiplexerAvailability(spec.copy(multiplexer = type))) {
            MultiplexerAvailability.Available -> Unit
            is MultiplexerAvailability.Missing -> throw IllegalStateException(
                "${availability.multiplexer.label} executable was not found in the remote SSH command PATH",
            )
            is MultiplexerAvailability.UnsupportedMultiplexer -> throw IllegalStateException(
                "${availability.multiplexer.label} is not supported yet",
            )
            is MultiplexerAvailability.UnsupportedTransport -> throw IllegalStateException(
                "${type.label} is not supported for ${availability.transport}",
            )
            is MultiplexerAvailability.Error -> throw IllegalStateException(availability.message)
        }
        spec.tmuxSessionIdentity?.let { identity ->
            // The plugin listing carries names only; identities need the framed tmux listing.
            val result = runMultiplexerCommand(
                spec.toConnectionParams(),
                TmuxCommands.list(),
                cancellationJob = currentCoroutineContext().job,
            )
            check(result.isSuccess) { result.stderr.ifBlank { "Failed to list tmux sessions" } }
            return@withContext TmuxCommands.parse(result.stdout).firstOrNull { it.identity == identity }?.name
                ?: error("tmux session changed or no longer exists. Choose a session from the manager.")
        }
        val remoteSessions = listMultiplexerSessions(spec.copy(multiplexer = type))
        val existingName = spec.multiplexerSessionName?.takeIf { it.isNotBlank() }
        if (existingName != null && spec.multiplexerCreateIfMissing) return@withContext existingName
        if (existingName != null) {
            if (remoteSessions.any { it.name == existingName }) return@withContext existingName
            throw IllegalStateException("${type.label} session \"$existingName\" is no longer available")
        }
        if (reuseDetachedChuchuSession) {
            MultiplexerSessionAllocator.reusableDetachedChuchuSessionName(
                remoteSessions = remoteSessions,
                localSessionNames = localSessionNames,
            )?.let { return@withContext it }
        }
        MultiplexerSessionAllocator.nextChuchuSessionName(remoteSessions, localSessionNames)
    }

    fun disconnect() {
        disconnectRequested = true
        reconnectJob?.cancel()
        reconnectJob = null
        // A pending resize would hit the closed connection and report an error.
        remoteResizeJob?.cancel()
        remoteResizeJob = null
        lastConnectionParams = null
        cancelHostKeyPrompt()
        scope.launch(dispatcher) {
            readJob?.cancel()
            readJob = null
            nativeSsh.close()
            moshService.close()
            localShellService.close()
            closePluginConnection()
            if (handle != 0L) {
                bridge.nativeDestroy(handle)
                handle = 0L
            }
            snapshotScheduled = false
            renderHold.release()
            snapshotJob?.cancel()
            snapshotJob = null
            title = null
            pwd = null
            programStatus.clear()
            clearProgress()
            images = emptyList()
            _state.value =
                SessionState(
                    status = SessionStatus.Disconnected,
                    nativeVersion = nativeVersion,
                    sessionKey = _state.value.sessionKey,
                    snapshot = _state.value.snapshot,
                    title = _state.value.title,
                )
        }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        disconnect()
        dispatcher.close()
    }

    private fun cancelHostKeyPrompt() {
        hostKeyDecision?.cancel()
        hostKeyDecision = null
        _hostKeyPrompt.value = null
    }

    fun respondToHostKey(accepted: Boolean) {
        hostKeyDecision?.complete(accepted)
        hostKeyDecision = null
        _hostKeyPrompt.value = null
    }

    private fun verifyHostKey(host: String, port: Int, algorithm: String, keyBytes: ByteArray): Boolean =
        verifyCommandHostKey(host, port, algorithm, keyBytes, null)

    private fun verifyCommandHostKey(
        host: String,
        port: Int,
        algorithm: String,
        keyBytes: ByteArray,
        cancellationJob: Job?,
    ): Boolean {
        val (fingerprint, previousFingerprint) =
            when (val result = hostKeyStore.check(host, port, algorithm, keyBytes)) {
                is HostKeyCheck.Match -> return true
                is HostKeyCheck.Unknown -> result.fingerprint to null
                is HostKeyCheck.Changed -> result.fingerprint to result.previousFingerprint
            }
        val prompt =
            HostKeyPrompt(
                host = host,
                port = port,
                algorithm = algorithm,
                fingerprint = fingerprint,
                previousFingerprint = previousFingerprint,
            )
        val verificationHandler = onHostKeyVerificationRequired
        if (verificationHandler != null) {
            verificationHandler(prompt, keyBytes.copyOf())
            return false
        }
        val deferred =
            hostKeyDecision
                ?: CompletableDeferred<Boolean>().also {
                    hostKeyDecision = it
                    _hostKeyPrompt.value = prompt
                }
        val accepted = runBlocking(cancellationJob ?: EmptyCoroutineContext) { deferred.await() }
        if (accepted) {
            hostKeyStore.saveKey(host, port, algorithm, keyBytes)
        }
        return accepted
    }

    private fun startReadLoop() {
        readJob =
            scope.launch(dispatcher) {
                val transport = lastConnectionParams?.transport
                var failed = false
                var moshFailureCode: Int? = null
                try {
                    when (transport) {
                        Transport.Mosh -> moshFailureCode = startMoshReadLoop()
                        Transport.LocalShell -> startLocalShellReadLoop()
                        Transport.Plugin -> startPluginReadLoop()
                        else -> startSshReadLoop()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TransportEndedException) {
                    closePluginConnection()
                    pinnedTarget = PinnedTarget(null)
                    _attachedTarget.value = null
                    if (!disconnectRequested) {
                        _state.value =
                            _state.value.copy(
                                status = SessionStatus.Error,
                                error = e.message,
                            )
                    }
                    return@launch
                } catch (e: Exception) {
                    failed = true
                    Log.e("TerminalSession", "Read loop failed", e)
                    if (transport == Transport.LocalShell && !disconnectRequested) {
                        _state.value =
                            _state.value.copy(
                                status = SessionStatus.Error,
                                error = "Local shell failed: ${e.message}",
                            )
                    }
                }
                when (readLoopExitAction(transport)) {
                    ReadLoopExitAction.Disconnect -> {
                        localShellService.close()
                        if (!disconnectRequested && !failed) {
                            programStatus.clear()
                            clearProgress()
                            when (val exit = localShellExit(localShellExitStatus)) {
                                LocalShellExit.CloseTab -> {
                                    _state.value =
                                        _state.value.copy(
                                            status = SessionStatus.Disconnected,
                                            programStatus = null,
                                            progress = null,
                                        )
                                    _closeRequests.tryEmit(Unit)
                                }
                                // Stays Connected so the last output and the notice remain on screen.
                                is LocalShellExit.AwaitEnter -> {
                                    localShellEnded = true
                                    feedRemoteChunk(exit.notice.toByteArray(Charsets.UTF_8))
                                    _state.value = _state.value.copy(programStatus = null, progress = null)
                                }
                            }
                        }
                    }
                    ReadLoopExitAction.RequireManualReconnect -> {
                        moshService.close()
                        if (!disconnectRequested) {
                            val failure = moshFailureCode?.let { " (failure code $it)" }.orEmpty()
                            _state.value =
                                _state.value.copy(
                                    status = SessionStatus.Error,
                                    error = "Mosh session ended$failure. Reconnect to start a new session.",
                                )
                        }
                    }
                    ReadLoopExitAction.AutomaticReconnect -> scheduleReconnect("Connection interrupted")
                }
            }
    }

    private suspend fun startSshReadLoop() {
        val buf = ByteArray(65536)
        var lastActivityMs = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            val chunk = nativeSsh.read(buf.size)
            if (chunk == null) {
                break
            }
            if (chunk.isEmpty()) {
                // Adaptive poll: stay snappy while data is flowing, back off when
                // idle so a quiet session doesn't spin at 500 wakeups/sec.
                awaitReadable(lastActivityMs)
                continue
            }
            lastActivityMs = System.currentTimeMillis()
            feedRemoteChunk(chunk)
        }
    }

    private suspend fun startLocalShellReadLoop() {
        val buf = ByteArray(65536)
        var lastActivityMs = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            val chunk = localShellService.read(buf.size)
            if (chunk == null) {
                // The PTY closes a moment before the shell is reaped.
                localShellExitStatus = localShellService.waitExit(EXIT_WAIT_MS)
                break
            }
            if (chunk.isEmpty()) {
                awaitReadable(lastActivityMs)
                continue
            }
            lastActivityMs = System.currentTimeMillis()
            feedRemoteChunk(chunk)
        }
    }

    private suspend fun startPluginReadLoop() {
        val connection = pluginConnection ?: return
        connection.frames.collect { frame ->
            when (frame) {
                is TransportFrame.Snapshot -> restoreSnapshot(frame.bytes)
                is TransportFrame.Output -> feedRemoteChunk(frame.bytes)
                is TransportFrame.Resize -> applyRemoteSize(frame.cols, frame.rows)
            }
        }
    }

    private fun restoreSnapshot(bytes: ByteArray) {
        if (handle == 0L) return
        check(bridge.nativeRestoreSnapshot(handle, bytes)) { "Could not restore the terminal snapshot" }
        applyTerminalOptions()
        requestSnapshot(force = true)
    }

    private fun applyRemoteSize(newCols: Int, newRows: Int) {
        if (handle == 0L || newCols <= 0 || newRows <= 0) return
        cols = newCols
        rows = newRows
        bridge.nativeResize(handle, cols, rows, cellWidth, cellHeight)
        flushPtyWrites(fromRemoteOutput = true)
        requestSnapshot(force = true)
    }

    private fun closePluginConnection() {
        pluginConnection?.let { connection -> runCatching { connection.close() } }
        pluginConnection = null
        pluginProvider = null
    }

    private fun feedRemoteChunk(chunk: ByteArray) {
        if (handle == 0L) return
        paintPace.onBytes(chunk.size, SystemClock.elapsedRealtime())
        val wasImageLoading = bridge.nativeIsImageLoading(handle)
        flushPtyWrites(fromRemoteOutput = true)
        traceSection("term.feed") { bridge.nativeWriteRemote(handle, chunk) }
        flushPtyWrites(fromRemoteOutput = true)
        val isImageLoading = bridge.nativeIsImageLoading(handle)
        when {
            wasImageLoading && !isImageLoading -> {
                requestDataSnapshot(force = true)
            }
            !isImageLoading -> requestDataSnapshot()
        }
    }

    private suspend fun startMoshReadLoop(): Int? {
        Log.d("TerminalSession", "MOSH: read loop started")
        var loopCount = 0
        var lastActivityMs = System.currentTimeMillis()
        var failureCode: Int? = null
        while (currentCoroutineContext().isActive) {
            loopCount++

            // Drive retransmissions, acks, heartbeats, timeout checks
            val tickOk = moshService.maintenanceTick()
            if (!tickOk) {
                Log.w("TerminalSession", "MOSH: maintenanceTick returned false")
            }

            // Drive the UDP socket (send queued datagrams, receive inbound)
            val pumpOk = moshService.pumpNetwork()
            if (!pumpOk) {
                Log.w("TerminalSession", "MOSH: pumpNetwork returned false")
            }

            // Drain all available output events
            var hadEvent = false
            while (true) {
                val event = moshService.pollOutput() ?: break
                hadEvent = true
                when (event.eventType) {
                    MoshEventType.HostBytes.code -> {
                        if (event.payload.isNotEmpty() && handle != 0L) {
                            feedRemoteChunk(event.payload)
                        }
                    }
                    MoshEventType.Resize.code -> {
                        if (event.cols > 0 && event.rows > 0) {
                            cols = event.cols
                            rows = event.rows
                            bridge.nativeResize(handle, cols, rows, cellWidth, cellHeight)
                        }
                    }
                    MoshEventType.EchoAck.code -> Unit
                    MoshEventType.StateChanged.code -> {
                        Log.d("TerminalSession", "MOSH: STATE_CHANGED: ${String(event.payload)}")
                    }
                    MoshEventType.Diagnostic.code -> {
                        Log.d("TerminalSession", "MOSH: DIAG: ${String(event.payload)}")
                    }
                    else -> {
                        Log.d("TerminalSession", "MOSH: unknown event type=${event.eventType}")
                    }
                }
            }

            if (hadEvent && handle != 0L) {
                requestDataSnapshot()
                lastActivityMs = System.currentTimeMillis()
            }

            // Check session health
            val runtime = moshService.pollState()
            if (runtime != null) {
                updateMoshContactStatus(runtime.pendingOutbound)
                if (runtime.state == MoshState.Failed.code) {
                    failureCode = runtime.lastFailureCode
                    Log.e("TerminalSession", "MOSH: session FAILED code=$failureCode")
                    break
                }
            }

            // Adaptive cadence: Mosh's retransmit/heartbeat timers are coarse, so
            // backing the pump off while idle is safe and avoids a 500 Hz spin.
            awaitReadable(lastActivityMs)
        }
        Log.d("TerminalSession", "MOSH: read loop exited after $loopCount iterations")
        return failureCode
    }

    private fun updateMoshContactStatus(pendingOutbound: Int) {
        val contactLost = moshContact.isContactLost(pendingOutbound, SystemClock.elapsedRealtime())
        val next =
            when (_state.value.status) {
                SessionStatus.Connected -> if (contactLost) SessionStatus.Reconnecting else return
                SessionStatus.Reconnecting -> if (contactLost) return else SessionStatus.Connected
                else -> return
            }
        _state.value = _state.value.copy(status = next)
    }

    private suspend fun establishConnection(params: ConnectionParams, username: String) {
        if (handle != 0L) {
            bridge.nativeDestroy(handle)
            handle = 0L
        }
        nativeSsh.close()
        moshService.close()
        localShellService.close()
        closePluginConnection()
        handle = bridge.nativeCreate(cols, rows, 1000)
        programStatus.clear()
        clearProgress()
        _state.value = _state.value.copy(programStatus = null, progress = null)
        applyTerminalOptions()

        when (params.transport) {
            Transport.Mosh -> establishMoshConnection(params, username)
            Transport.LocalShell -> establishLocalShellConnection()
            Transport.Plugin -> establishPluginConnection(params)
            else -> establishSshConnection(params, username)
        }
    }

    private suspend fun establishPluginConnection(params: ConnectionParams) {
        val provider =
            transports[params.transportId]
                ?: throw IllegalStateException("The '${params.transportId}' transport plugin isn't available")
        val pinned = pinnedTarget
        val target = if (pinned != null) pinned.value else params.transportTarget
        val connection =
            provider.connect(
                TransportConnectRequest(
                    address = params.host,
                    target = target,
                    size = pluginPtySize(),
                ),
            )
        pluginConnection = connection
        pluginProvider = provider
        pinnedTarget = PinnedTarget(connection.target)
        _attachedTarget.value = connection.target
        connection.setActive(isActive)
    }

    private fun pluginPtySize(): PtySize =
        PtySize(
            cols = cols,
            rows = rows,
            widthPx = if (screenWidth > 0) cols * cellWidth else 0,
            heightPx = if (screenHeight > 0) rows * cellHeight else 0,
        )

    private fun establishLocalShellConnection() {
        localShellEnded = false
        localShellExitStatus = null
        localShellService.start(cols, rows, screenWidth, screenHeight)
    }

    private fun establishSshConnection(params: ConnectionParams, username: String) {
        check(nativeSsh.isAvailable()) { "Native SSH unavailable" }
        nativeSsh.connect(
            host = params.host,
            port = params.port,
            username = username,
            authMethod = params.authMethod,
            password = if (params.authMethod == AuthMethod.Password) params.password else "",
            publicKeyOpenSsh = params.publicKeyOpenSsh,
            privateKeyPem = params.privateKeyPem,
            keyPassphrase = params.keyPassphrase,
            jumpHost = params.jumpHost,
        )
        val startupCommand = multiplexerStartupCommand(params)?.trim().orEmpty()
        // Windows has no terminfo; ConPTY doesn't read TERM.
        val windows = SshServerBanner.isWindowsOpenSsh(nativeSsh.serverBanner())
        val term = if (windows) RemoteTerminfo.GHOSTTY_TERM else remoteTerm(params, username)
        if (startupCommand.isEmpty()) {
            nativeSsh.openShell(cols, rows, ptyWidthPx(), ptyHeightPx(), term)
        } else if (windows) {
            nativeSsh.openShell(cols, rows, ptyWidthPx(), ptyHeightPx(), term)
            nativeSsh.write("$startupCommand\r".toByteArray(Charsets.UTF_8))
        } else {
            // Run through /bin/sh: the exec request is parsed by the login shell, which may be fish.
            nativeSsh.openExecPty(
                MultiplexerShell.command(startupCommand), cols, rows, ptyWidthPx(), ptyHeightPx(), term,
            )
        }
    }

    /**
     * Picks TERM for the shell, first making sure the server has the xterm-ghostty
     * terminfo entry (see [RemoteTerminfo]). Runs on the just-authenticated session;
     * the shell channel opened next replaces the exec channel. The answer is cached
     * per user and host for the app's lifetime, so reconnects skip the round trip.
     * That includes "unknown": a server that never answers (e.g. a forced command)
     * would otherwise add the timeout to every reconnect.
     */
    private fun remoteTerm(params: ConnectionParams, username: String): String {
        // Off keeps the old behavior: nothing runs on the server.
        if (!ensureRemoteTerminfo()) return RemoteTerminfo.GHOSTTY_TERM
        val hostKey = "$username@${params.host}:${params.port}"
        remoteTerms[hostKey]?.let { return it }
        val status =
            runCatching { checkRemoteTerminfo() }
                .onFailure { Log.w("TerminalSession", "terminfo check failed on ${params.host}", it) }
                .getOrNull()
        val term = RemoteTerminfo.termFor(status)
        Log.i("TerminalSession", "terminfo on ${params.host}: ${status ?: "unknown"}, TERM=$term")
        remoteTerms[hostKey] = term
        return term
    }

    // Check first, and send the source only when it's missing: a command that has
    // already exited can't take stdin, and most servers need just the check.
    private fun checkRemoteTerminfo(): RemoteTerminfo.Status? {
        val status = runTerminfoCommand(install = false)
        if (status != RemoteTerminfo.Status.Missing) return status
        return runTerminfoCommand(install = true)
    }

    private fun runTerminfoCommand(install: Boolean): RemoteTerminfo.Status? {
        if (!nativeSsh.openExec(RemoteTerminfo.command(install))) return null
        if (install) {
            nativeSsh.write(RemoteTerminfo.stdinPayload(nativeSsh.ghosttyTerminfoSource()))
        }
        val output = readExecOutput(nativeSsh, REMOTE_TERMINFO_TIMEOUT_MS).stdout
        return RemoteTerminfo.parseStatus(output)
    }

    private suspend fun establishMoshConnection(params: ConnectionParams, username: String) {
        Log.d("TerminalSession", "MOSH: Phase 1 — SSH bootstrap start")
        moshContact.reset()
        check(nativeSsh.isAvailable()) { "Native SSH unavailable for mosh bootstrap" }
        // Mosh's UDP goes straight to the host, so its SSH bootstrap must too: the built-in
        // tailnet only relays TCP, and a relayed socket has no peer IP for the UDP endpoint.
        try {
            nativeSsh.connect(
                host = params.host,
                port = params.port,
                username = username,
                authMethod = params.authMethod,
                password = if (params.authMethod == AuthMethod.Password) params.password else "",
                publicKeyOpenSsh = params.publicKeyOpenSsh,
                privateKeyPem = params.privateKeyPem,
                keyPassphrase = params.keyPassphrase,
                ipv4Only = true,
                direct = true,
            )
        } catch (err: IllegalStateException) {
            if (!looksLikeTailnetHost(params.host)) throw err
            throw IllegalStateException(
                "${err.message}. Mosh connects directly and can't use the built-in tailnet; " +
                    "use SSH for this server, or turn on the Tailscale app.",
                err,
            )
        }
        val endpointHost =
            try {
                MoshEndpointAddress.fromSshPeer(params.host, nativeSsh.peerAddress())
            } catch (err: Exception) {
                nativeSsh.close()
                throw err
            }
        Log.d("TerminalSession", "MOSH: endpoint host=$endpointHost from profile host=${params.host}")
        // Use exec channel to bypass shell init noise and MOTD.
        // Falls back to shell if the remote server doesn't support exec.
        val moshCommand = MoshReconnectPolicy.bootstrapCommand()
        val execOpened = runCatching { nativeSsh.openExec(moshCommand) }.getOrDefault(false)
        if (!execOpened) {
            Log.w("TerminalSession", "MOSH: exec channel unavailable, falling back to shell")
            nativeSsh.openShell(cols, rows, ptyWidthPx(), ptyHeightPx())
            val fallback = "$moshCommand\n"
            nativeSsh.write(fallback.toByteArray(Charsets.UTF_8))
        }
        Log.d(
            "TerminalSession",
            "MOSH: SSH connected, ${if (execOpened) "exec" else "shell"} channel opened",
        )

        // Read output until we find MOSH CONNECT, the channel hits EOF, or
        // we time out. If the first window has no output and no EOF on exec,
        // extend once to distinguish slow remote bootstrap from hard failure.
        val outputBuffer = StringBuilder()
        suspend fun readBootstrapWindow(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val chunk = nativeSsh.read(4096)
                if (chunk != null && chunk.isNotEmpty()) {
                    val text = String(chunk, Charsets.UTF_8)
                    outputBuffer.append(text)
                    val result = MoshBootstrapParser.parse(endpointHost, outputBuffer.toString())
                    if (result is MoshBootstrapParser.ParseResult.Success) {
                        Log.d(
                            "TerminalSession",
                            "MOSH: Parsed endpoint host=${result.endpoint.host} port=${result.endpoint.port}",
                        )
                        nativeSsh.close()
                        val configJson =
                            JSONObject()
                                .apply {
                                    put("host", result.endpoint.host)
                                    put("port", result.endpoint.port)
                                    put("keyBase64_22", result.endpoint.key)
                                    put("networkTimeoutMs", MoshReconnectPolicy.CLIENT_NETWORK_TIMEOUT_MS)
                                    put("maxRetransmitCount", MoshReconnectPolicy.CLIENT_MAX_RETRANSMIT_COUNT)
                                    put("useNetworkCrypto", true)
                                }
                                .toString()
                        if (!moshService.create(configJson)) {
                            throw IllegalStateException("Failed to create mosh client")
                        }
                        Log.d("TerminalSession", "MOSH: mosh client created, starting...")
                        if (!moshService.start()) {
                            throw IllegalStateException("Failed to start mosh client")
                        }
                        Log.d("TerminalSession", "MOSH: mosh client started, resizing $cols x $rows")
                        moshService.resize(cols, rows)
                        return true
                    }
                } else {
                    if (execOpened && nativeSsh.isChannelEof()) {
                        Log.d("TerminalSession", "MOSH: exec channel EOF reached")
                        return false
                    }
                    delay(50)
                }
            }
            return false
        }

        var found = readBootstrapWindow(timeoutMs = 10_000)
        if (!found && execOpened && outputBuffer.isEmpty() && !nativeSsh.isChannelEof()) {
            Log.w("TerminalSession", "MOSH: bootstrap still running after 10s with no output; extending window by 15s")
            found = readBootstrapWindow(timeoutMs = 15_000)
        }
        if (!found) {
            val eofBeforeClose = if (execOpened) nativeSsh.isChannelEof() else true
            nativeSsh.close()
            val rawOutput = outputBuffer.toString()
            val reason =
                if (rawOutput.isBlank()) {
                    if (execOpened && !eofBeforeClose) {
                        "Mosh bootstrap command still running after timeout (no output, no EOF)"
                    } else {
                        "Mosh bootstrap produced no output"
                    }
                } else {
                    rawOutput.trim()
                }
            Log.e("TerminalSession", "MOSH: Bootstrap failed: $reason")
            throw IllegalStateException(reason)
        }
        Log.d("TerminalSession", "MOSH: Phase 2 — mosh client ready")
    }

    private fun multiplexerStartupCommand(params: ConnectionParams): String? {
        val type = params.multiplexer ?: return null
        if (!params.transport.hostsMultiplexer) return null
        val sessionName = params.multiplexerSessionName?.takeIf { it.isNotBlank() } ?: return null
        // A manager-selected session attaches by identity, so a reused name never
        // silently lands in a different (or freshly created) session.
        if (type == MultiplexerType.Tmux) params.tmuxSessionIdentity?.let { return TmuxCommands.attach(it) }
        return multiplexers[type.id]?.launchCommand(sessionName, params.multiplexerCreateIfMissing)
    }

    private fun TabSpec.toConnectionParams(): ConnectionParams = ConnectionParams(
        host = host,
        port = port,
        username = username,
        password = password,
        authMethod = authMethod,
        publicKeyOpenSsh = publicKeyOpenSsh,
        privateKeyPem = privateKeyPem,
        keyPassphrase = keyPassphrase,
        transport = transport,
        postConnectCommand = postConnectCommand,
        multiplexer = multiplexer,
        multiplexerSessionName = multiplexerSessionName,
        multiplexerCreateIfMissing = multiplexerCreateIfMissing,
        jumpHost = jumpHost,
        transportId = transportId,
        transportTarget = transportTarget?.value,
        tmuxSessionIdentity = tmuxSessionIdentity,
    )

    private fun runMultiplexerCommand(
        params: ConnectionParams,
        command: String,
        timeoutMs: Long = 20_000,
        cancellationJob: Job? = null,
    ): MultiplexerCommandResult {
        val ssh = NativeSshService(
            hostKeyPolicy = { host, port, algorithm, bytes ->
                verifyCommandHostKey(host, port, algorithm, bytes, cancellationJob)
            },
            dialer = dialer,
        )
        ssh.use { service ->
            service.connect(
                host = params.host,
                port = params.port,
                username = params.username,
                authMethod = params.authMethod,
                password = if (params.authMethod == AuthMethod.Password) params.password else "",
                publicKeyOpenSsh = params.publicKeyOpenSsh,
                privateKeyPem = params.privateKeyPem,
                keyPassphrase = params.keyPassphrase,
                jumpHost = params.jumpHost,
            )
            cancellationJob?.ensureActive()
            if (!service.openExec(MultiplexerShell.execCommand(command))) {
                return MultiplexerCommandResult(1, "", "Remote server did not open an exec channel")
            }
            return readExecOutput(service, timeoutMs, cancellationJob)
        }
    }

    private fun readExecOutput(
        service: NativeSshService,
        timeoutMs: Long,
        cancellationJob: Job? = null,
    ): MultiplexerCommandResult {
        val output = ByteArrayOutputStream()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            cancellationJob?.ensureActive()
            val chunk = service.read(4096)
            if (chunk != null && chunk.isNotEmpty()) {
                output.write(chunk)
                if (output.size() > 1_048_576) return MultiplexerCommandResult(125, "", "Command output exceeded 1 MiB")
            } else if (service.isChannelEof()) {
                return MultiplexerShell.parseResult(output.toString("UTF-8"))
            } else {
                Thread.sleep(25)
            }
        }
        return MultiplexerCommandResult(124, "", "Command timed out")
    }

    private fun scheduleReconnect(reason: String) {
        if (disconnectRequested) {
            _state.value = _state.value.copy(status = SessionStatus.Disconnected)
            return
        }
        if (lastConnectionParams == null) {
            _state.value = _state.value.copy(status = SessionStatus.Disconnected)
            return
        }
        if (reconnectJob?.isActive == true) return
        reconnectJob =
            scope.launch(dispatcher) {
                readJob?.cancel()
                readJob = null
                var attempt = 0
                while (currentCoroutineContext().isActive && !disconnectRequested) {
                    attempt += 1
                    _state.value =
                        _state.value.copy(
                            status = SessionStatus.Reconnecting,
                            reconnectAttempt = attempt,
                            error = reason,
                        )
                    val delayMs = (1_000L shl (attempt - 1).coerceAtMost(5)).coerceAtMost(60_000L)
                    delay(delayMs)
                    val params = lastConnectionParams ?: return@launch
                    if (params.transport.needsUsername && params.username.isBlank()) {
                        _state.value =
                            _state.value.copy(
                                status = SessionStatus.Error,
                                error = "Username required",
                            )
                        return@launch
                    }
                    try {
                        verifyTmuxSession(params)
                        establishConnection(params, params.username)
                        _state.value =
                            _state.value.copy(
                                status = SessionStatus.Connected,
                                reconnectAttempt = 0,
                                error = null,
                            )
                        requestSnapshot(force = true)
                        startReadLoop()
                        sendStartupCommand(params)
                        return@launch
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: TmuxSessionUnavailableException) {
                        _state.value = _state.value.copy(status = SessionStatus.Error, error = e.message)
                        return@launch
                    } catch (e: Exception) {
                        Log.e("TerminalSession", "Reconnect attempt $attempt failed", e)
                        if (attempt >= 8) {
                            _state.value =
                                _state.value.copy(
                                    status = SessionStatus.Error,
                                    error = "Reconnect failed: ${e.message}",
                                )
                            return@launch
                        }
                    }
                }
            }
    }

    private fun applyTerminalOptions() {
        val localHandle = handle
        if (localHandle == 0L) return
        pendingColorScheme?.let { scheme -> bridge.nativeSetColorScheme(localHandle, scheme) }
        pendingDefaultColors?.let { colors ->
            bridge.nativeSetDefaultColors(
                localHandle,
                colors.fg,
                colors.bg,
                colors.cursor,
                colors.palette,
            )
        }
        if (screenWidth > 0 && screenHeight > 0) {
            bridge.nativeSetMouseEncodingSize(
                localHandle,
                screenWidth,
                screenHeight,
                cellWidth,
                cellHeight,
                0,
                0,
                0,
                0,
            )
        }
    }

    private fun writeRemote(data: ByteArray) {
        lastInputAtMs = System.currentTimeMillis()
        readWake.trySend(Unit)
        traceSection("term.write") {
            when (lastConnectionParams?.transport) {
                Transport.Mosh -> moshService.sendInput(data)
                Transport.LocalShell ->
                    if (localShellEnded) {
                        if (closesEndedShell(data)) _closeRequests.tryEmit(Unit)
                    } else {
                        localShellService.write(data)
                    }
                Transport.Plugin -> pluginConnection?.write(data)
                else -> nativeSsh.write(data)
            }
        }
    }

    private fun publishClipboard(text: String) {
        scope.launch(Dispatchers.Main.immediate) {
            runCatching {
                publishClipboardText(text)
            }.onFailure { error ->
                Log.w("TerminalSession", "OSC 52 clipboard update failed", error)
            }
        }
    }

    private suspend fun sendStartupCommand(params: ConnectionParams) {
        // Multiplexer startup is dispatched through openExecPty before this runs. Later writes on
        // that PTY follow the exec request, so the command is consumed by the attached session.
        sendPostConnectCommand(params.postConnectCommand)
    }

    private fun sendPostConnectCommand(command: String?) {
        val trimmed = command?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        sendInteractiveCommand(trimmed, "post-connect command")
    }

    private fun sendInteractiveCommand(command: String, logLabel: String) {
        try {
            writeRemote("$command\n".toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e("TerminalSession", "$logLabel failed", e)
        }
    }

    private fun flushPtyWrites(fromRemoteOutput: Boolean = false) {
        if (handle == 0L) return
        if (fromRemoteOutput && pluginProvider?.behavior?.remoteAnswersQueries == true) {
            bridge.nativeDrainPtyWrites(handle)
            return
        }
        repeat(8) {
            val ptyWrites = bridge.nativeDrainPtyWrites(handle)
            if (ptyWrites.isEmpty()) return
            try {
                writeRemote(ptyWrites)
            } catch (e: Exception) {
                Log.e("TerminalSession", "flushPtyWrites failed: ${e.message}")
                scope.launch(dispatcher) {
                    _state.value =
                        _state.value.copy(
                            status = SessionStatus.Error,
                            error = "Connection lost: ${e.message}",
                        )
                }
                return
            }
        }
    }

    // Pixel size reported to the remote pty (ws_xpixel/ypixel): the integer grid
    // extent (cols*cellW x rows*cellH), not the full canvas — apps derive
    // px-per-cell as ws_xpixel/cols, so the canvas would misplace Kitty graphics.
    // Falls back to the canvas before the first real cell size.
    private fun ptyWidthPx(): Int = if (cellWidth > 0) cols * cellWidth else screenWidth
    private fun ptyHeightPx(): Int = if (cellHeight > 0) rows * cellHeight else screenHeight

    private fun resizeRemote(cols: Int, rows: Int, widthPx: Int, heightPx: Int) {
        when (lastConnectionParams?.transport) {
            Transport.Mosh -> {
                Log.d("TerminalSession", "MOSH: resizeRemote ${cols}x${rows}")
                moshService.resize(cols, rows)
            }
            Transport.LocalShell -> localShellService.resize(cols, rows, widthPx, heightPx)
            Transport.Plugin -> pluginConnection?.resize(pluginPtySize())
            else -> nativeSsh.resize(cols, rows, widthPx, heightPx)
        }
    }

    private companion object {
        // A shell is normally reaped within milliseconds of its PTY closing; the cap
        // only matters when a background job keeps the PTY open after the shell exits.
        private const val EXIT_WAIT_MS = 500
        // TERM chosen per user@host:port; see remoteTerm.
        private val remoteTerms = ConcurrentHashMap<String, String>()
        // Per exec. A healthy server answers in well under a second; this only caps
        // the wait on one that never does, e.g. a forced command waiting for input.
        private const val REMOTE_TERMINFO_TIMEOUT_MS = 5_000L
        // Longer than the gap between keyboard animation frames, short enough that the
        // remote program reflows promptly once the keyboard has settled.
        private const val REMOTE_RESIZE_SETTLE_MS = 150L
        // Idle thresholds and the poll delay for each tier.
        private const val ACTIVE_WINDOW_MS = 50L
        private const val NEAR_IDLE_WINDOW_MS = 500L
        private const val IDLE_WINDOW_MS = 3_000L
        private const val MIN_READ_DELAY_MS = 2L
        private const val NEAR_IDLE_DELAY_MS = 8L
        private const val IDLE_DELAY_MS = 24L
        private const val MAX_READ_DELAY_MS = 64L
    }

    // Read-loop poll interval as a function of how long the session has been idle:
    // MIN while data is flowing (snappy echo), ramping to MAX once quiet so an idle
    // terminal stops spinning. The first byte after idle restores MIN within one
    // MAX interval.
    private suspend fun awaitReadable(lastActivityMs: Long) {
        val lastEventMs = maxOf(lastActivityMs, lastInputAtMs)
        val waitMs = idleReadDelayMs(System.currentTimeMillis() - lastEventMs)
        withTimeoutOrNull(waitMs) { readWake.receive() }
    }

    private fun idleReadDelayMs(idleForMs: Long): Long =
        when {
            idleForMs < ACTIVE_WINDOW_MS -> MIN_READ_DELAY_MS
            idleForMs < NEAR_IDLE_WINDOW_MS -> NEAR_IDLE_DELAY_MS
            idleForMs < IDLE_WINDOW_MS -> IDLE_DELAY_MS
            else -> MAX_READ_DELAY_MS
        }

    private fun requestDataSnapshot(force: Boolean = false) {
        if (handle == 0L) return
        val hold = bridge.nativeRenderHoldActive(handle)
        when (renderHold.onChunk(hold, SystemClock.elapsedRealtime())) {
            RenderHoldAction.Skip -> {
                // The remote program asked us to stop painting (DECSET 2026) while it
                // repaints, so a full-screen redraw never shows intermediate frames.
                // PTY writes and terminal state keep flowing.
                // A frame may already be queued from the chunk before the hold began;
                // drop it, otherwise one half-drawn frame still gets painted.
                snapshotJob?.cancel()
                snapshotScheduled = false
                scheduleRenderHoldRelease()
            }
            RenderHoldAction.PaintForced -> requestSnapshot(force = true)
            RenderHoldAction.Paint -> requestSnapshot(force)
        }
    }

    private fun scheduleRenderHoldRelease() {
        if (disposed || renderHoldJob?.isActive == true) return
        renderHoldJob =
            scope.launch(dispatcher) {
                // Keep checking while the hold lasts: a single check would give up
                // after the first quiet tick and freeze the screen for good.
                while (true) {
                    delay(renderHold.stallCheckMs)
                    if (handle == 0L || !renderHold.isHeld) return@launch
                    if (!renderHold.stallDue(SystemClock.elapsedRealtime())) continue
                    renderHold.release()
                    requestSnapshot(force = true)
                    return@launch
                }
            }
    }

    private fun requestSnapshot(force: Boolean = false) {
        if (handle == 0L) return
        val now = System.currentTimeMillis()
        val elapsed = now - lastSnapshotAtMs
        // Interactive sessions coalesce at the frame rate; a flood is paced down to the gate's
        // floor so the phone stops drawing frames nobody can read.
        val intervalMs =
            maxOf(snapshotIntervalMs, paintPace.paintIntervalFloorMs(SystemClock.elapsedRealtime()))
        if (force || elapsed >= intervalMs) {
            snapshotScheduled = false
            // A forced paint supersedes the pending one; letting both run paints twice.
            snapshotJob?.cancel()
            snapshotJob = null
            emitSnapshot()
            lastSnapshotAtMs = now
            return
        }
        if (snapshotScheduled) return
        snapshotScheduled = true
        val waitMs = (intervalMs - elapsed).coerceAtLeast(1L)
        snapshotJob =
            scope.launch(dispatcher) {
                delay(waitMs)
                snapshotScheduled = false
                if (handle == 0L) return@launch
                emitSnapshot()
                lastSnapshotAtMs = System.currentTimeMillis()
            }
    }

    private fun emitSnapshot() {
        if (handle == 0L) return
        if (!hasAttachedClient()) {
            // Dropped, not deferred: the terminal state is still current, so the forced paint on
            // attach is enough and the skipped frames are never missed.
            // An OSC 52 request received while nobody watched is dropped too: it would otherwise
            // land on the clipboard at the next repaint, overwriting what the user copied since.
            bridge.nativePollClipboard(handle)
            // Bells, notifications and program status are what a hidden tab should still report,
            // so those are read even though the frame is not.
            drainAlerts()
            val status = drainProgramStatus()
            val currentProgress = drainProgress()
            if (status != _state.value.programStatus || currentProgress != _state.value.progress) {
                _state.value = _state.value.copy(programStatus = status, progress = currentProgress)
            }
            lastSnapshotAtMs = System.currentTimeMillis()
            return
        }
        traceSection("term.emitSnapshot") { emitSnapshotTraced() }
    }

    private fun drainProgramStatus(): ProgramStatus? {
        bridge.nativeDrainProgramStatus(handle)?.let(programStatus::apply)
        return programStatus.current
    }

    private fun clearProgress() {
        progress = null
        progressExpiry?.cancel()
        progressExpiry = null
    }

    /** Applies a new OSC 9;4 report, if any, and restarts the timer that clears a stale one. */
    private fun drainProgress(): TerminalProgress? {
        val code = bridge.nativePollProgress(handle)
        if (code == TerminalProgress.UNCHANGED) return progress
        progress = TerminalProgress.next(progress, code)
        progressExpiry?.cancel()
        progressExpiry =
            if (progress == null) {
                null
            } else {
                scope.launch(dispatcher) {
                    delay(TerminalProgress.STALE_AFTER_MS)
                    progress = null
                    _state.value = _state.value.copy(progress = null)
                }
            }
        return progress
    }

    /** Publishes pending bells and OSC 9/777 notifications; returns the bell count. */
    private fun drainAlerts(): Int {
        val bellCount = bridge.nativeDrainBellCount(handle)
        if (bellCount > 0) _alerts.tryEmit(TerminalAlert.Bell)
        bridge.nativeDrainDesktopNotifications(handle)
            ?.let(TerminalAlert::parseNotifications)
            ?.forEach { _alerts.tryEmit(it) }
        return bellCount
    }

    private fun emitSnapshotTraced() {
        try {
            val raw = traceSection("term.nativeSnapshot") { bridge.nativeSnapshot(handle) }
            images = traceSection("term.images") {
                TerminalSnapshot.parseImages(bridge.nativeSnapshotImages(handle))
            }
            val snap = traceSection("term.parseSnapshot") { TerminalSnapshot.fromByteBuffer(raw, images) }
            val nextTitle = bridge.nativePollTitle(handle)
            val nextPwd = bridge.nativePollPwd(handle)
            val nextClipboard = bridge.nativePollClipboard(handle)
            val bellCount = drainAlerts()
            val currentProgramStatus = drainProgramStatus()
            val currentProgress = drainProgress()
            if (nextTitle != null) {
                title = nextTitle
            }
            if (nextPwd != null) {
                pwd = terminalPwdPath(nextPwd)
            }
            if (nextClipboard != null) {
                publishClipboard(nextClipboard.toString(Charsets.UTF_8))
            }
            _state.value =
                _state.value.copy(
                    snapshot = snap,
                    title = title,
                    pwd = pwd,
                    bellCount = bellCount,
                    programStatus = currentProgramStatus,
                    progress = currentProgress,
                    nativeVersion = nativeVersion,
                    handle = handle,
                )
        } catch (e: Exception) {
            Log.e("TerminalSession", "emitSnapshot failed", e)
        }
    }

}
