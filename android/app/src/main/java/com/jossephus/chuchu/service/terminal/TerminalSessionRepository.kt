package com.jossephus.chuchu.service.terminal

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import com.jossephus.chuchu.model.AuthMethod
import com.jossephus.chuchu.model.MultiplexerType
import com.jossephus.chuchu.model.Transport
import com.jossephus.chuchu.service.multiplexer.MultiplexerRegistry
import com.jossephus.chuchu.service.multiplexer.RemoteMultiplexerSession
import com.jossephus.chuchu.service.multiplexer.TmuxSessionService
import com.jossephus.chuchu.service.multiplexer.TmuxSessionIdentity
import kotlinx.coroutines.withTimeout
import com.jossephus.chuchu.service.forward.LocalLinkTarget
import com.jossephus.chuchu.service.forward.PortForwardManager
import com.jossephus.chuchu.service.forward.SshForwardTransport
import com.jossephus.chuchu.service.ssh.HostKeyCheck
import com.jossephus.chuchu.service.ssh.HostKeyStore
import com.jossephus.chuchu.service.ssh.NativeSshService
import kotlinx.coroutines.withContext
import com.jossephus.chuchu.service.ssh.TailscaleStatusChecker
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A tapped loopback link that must be reached through the tab's SSH server. */
class ForwardableLink(val target: LocalLinkTarget, internal val spec: TabSpec) {
    val hostLabel: String
        get() = spec.tabLabel
}

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionRepository private constructor(application: Application) {
    private enum class Osc52ClipboardPolicy {
        Deny,
        AllowActiveForegroundSession,
    }

    private val appContext = application.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val hostKeyStore =
        HostKeyStore(appContext.getSharedPreferences(HostKeyStore.PREFS_NAME, Application.MODE_PRIVATE))
    private val tailscaleStatusChecker = TailscaleStatusChecker(appContext)
    private val clipboard = appContext.getSystemService(ClipboardManager::class.java)
    private val osc52ClipboardPolicy = Osc52ClipboardPolicy.Deny
    private val portForwards = PortForwardManager()

    private fun publishTerminalClipboard(tabId: String, text: String) {
        if (!canPublishTerminalClipboard(tabId)) return
        clipboard?.setPrimaryClip(ClipData.newPlainText("terminal clipboard", text))
    }

    private fun canPublishTerminalClipboard(tabId: String): Boolean {
        if (osc52ClipboardPolicy != Osc52ClipboardPolicy.AllowActiveForegroundSession) return false
        return attachedClients > 0 && _activeTabId.value == tabId
    }

    private val _tabs = MutableStateFlow<List<TabSession>>(emptyList())
    val tabs: StateFlow<List<TabSession>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    val activeTab: StateFlow<TabSession?> =
        combine(_tabs, _activeTabId) { tabs, id -> tabs.firstOrNull { it.id == id } }
            .stateIn(scope, SharingStarted.Eagerly, null)

    val sessionState: StateFlow<SessionState> =
        activeTab
            .flatMapLatest { tab -> tab?.sessionState ?: flowOf(SessionState()) }
            .stateIn(scope, SharingStarted.Eagerly, SessionState())

    private val _preflightHostKeyPrompt = MutableStateFlow<HostKeyPrompt?>(null)
    private val preflightMutex = Mutex()
    private var preflightEngine: TerminalSessionEngine? = null
    private var preflightPromptJob: Job? = null

    private val activeHostKeyPrompt: StateFlow<HostKeyPrompt?> =
        activeTab
            .flatMapLatest { tab -> tab?.hostKeyPrompt ?: flowOf(null) }
            .stateIn(scope, SharingStarted.Eagerly, null)

    val hostKeyPrompt: StateFlow<HostKeyPrompt?> =
        combine(_preflightHostKeyPrompt, activeHostKeyPrompt) { preflight, active -> preflight ?: active }
            .stateIn(scope, SharingStarted.Eagerly, null)

    val connectedHostIds: StateFlow<Set<Long>> =
        _tabs
            .flatMapLatest { tabs ->
                if (tabs.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(tabs.map { tab -> tab.sessionState.map { state -> tab to state } }) {
                        it.toList()
                    }
                }
            }
            .map { pairs ->
                pairs
                    .asSequence()
                    .filter { (_, state) ->
                        state.status == SessionStatus.Connecting ||
                            state.status == SessionStatus.Connected ||
                            state.status == SessionStatus.Reconnecting
                    }
                    .mapNotNull { (tab, _) -> tab.spec.hostId }
                    .toSet()
            }
            .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private var attachedClients = 0
    private var foregroundServiceRunning = false
    private var foregroundNotificationLabel: String? = null

    init {
        scope.launch {
            combine(_tabs, _activeTabId) { tabs, _ -> tabs }
                .flatMapLatest { tabs ->
                    if (tabs.isEmpty()) {
                        flowOf(emptyList())
                    } else {
                        combine(tabs.map { tab -> tab.sessionState.map { tab to it } }) {
                            it.toList()
                        }
                    }
                }
                .collect { pairs ->
                    val anyAlive =
                        pairs.any { (_, state) ->
                            state.status == SessionStatus.Connecting ||
                                state.status == SessionStatus.Connected ||
                                state.status == SessionStatus.Reconnecting
                        }
                    val label = if (anyAlive) currentNotificationLabel() else null
                    if (anyAlive && (!foregroundServiceRunning || foregroundNotificationLabel != label)) {
                        SessionForegroundService.start(appContext, label ?: "Active session")
                        foregroundServiceRunning = true
                        foregroundNotificationLabel = label
                    } else if (!anyAlive && foregroundServiceRunning) {
                        SessionForegroundService.stop(appContext)
                        foregroundServiceRunning = false
                        foregroundNotificationLabel = null
                    }
                }
        }
    }

    fun attachClient() {
        attachedClients += 1
    }

    fun detachClient() {
        attachedClients = (attachedClients - 1).coerceAtLeast(0)
    }

    private fun currentNotificationLabel(): String {
        val tabs = _tabs.value
        if (tabs.isEmpty()) return "Active session"
        val active = tabs.firstOrNull { it.id == _activeTabId.value } ?: tabs.first()
        if (tabs.size == 1) return active.spec.notificationLabel
        return "${tabs.size} sessions  ·  ${active.spec.notificationLabel}"
    }

    fun tabsForHost(hostId: Long?): List<TabSession> =
        _tabs.value.filter { it.spec.hostId == hostId }

    fun openMultiplexerSessionNamesForHost(
        hostId: Long?,
        multiplexer: MultiplexerType,
    ): List<String> = tabsForHost(hostId)
        .filter { it.spec.multiplexer == multiplexer }
        .mapNotNull { it.spec.multiplexerSessionName }

    suspend fun resolveMultiplexerSessionName(
        spec: TabSpec,
        reuseDetachedChuchuSession: Boolean = false,
    ): String = withPreflightEngine { engine ->
        engine.resolveMultiplexerSessionName(
            spec = spec,
            localSessionNames = openMultiplexerSessionNamesForHost(
                hostId = spec.hostId,
                multiplexer = spec.multiplexer ?: MultiplexerRegistry.defaultType,
            ),
            reuseDetachedChuchuSession = reuseDetachedChuchuSession,
        )
    }

    suspend fun listMultiplexerSessions(spec: TabSpec): List<RemoteMultiplexerSession> =
        withPreflightEngine { engine -> engine.listMultiplexerSessions(spec) }

    suspend fun <T> withTmuxService(
        tabId: String,
        spec: TabSpec,
        block: suspend (TmuxSessionService) -> T,
    ): T =
        withTimeout(30_000) {
            withPreflightEngine { engine ->
                block(
                    TmuxSessionService { command ->
                        check(
                            _activeTabId.value == tabId &&
                                _tabs.value.any { it.id == tabId && it.spec.sameEndpoint(spec) }
                        ) {
                            "Active connection changed. Reopen tmux sessions."
                        }
                        engine.executeTmuxCommand(spec, command)
                    }
                )
            }
        }

    fun recordTmuxSessions(spec: TabSpec, sessions: List<RemoteMultiplexerSession>) {
        _tabs.value
            .filter { it.spec.sameEndpoint(spec) }
            .forEach { tab ->
                val session = sessions.firstOrNull {
                    if (tab.spec.tmuxSessionIdentity != null)
                        it.identity == tab.spec.tmuxSessionIdentity
                    else it.name == tab.spec.multiplexerSessionName
                }
                if (session != null) {
                    tab.spec =
                        tab.spec.copy(
                            multiplexerSessionName = session.name,
                            tmuxSessionIdentity = session.identity,
                            multiplexerCreateIfMissing = false,
                        )
                    session.identity?.let { tab.engine.trackTmuxSession(it, session.name) }
                }
            }
    }

    fun updateTmuxSession(
        spec: TabSpec,
        identity: TmuxSessionIdentity,
        name: String? = null,
        terminated: Boolean = false,
    ) {
        _tabs.value
            .filter {
                it.spec.sameEndpoint(spec) &&
                    it.spec.multiplexer == MultiplexerType.Tmux &&
                    (it.spec.tmuxSessionIdentity == identity ||
                        (it.spec.tmuxSessionIdentity == null &&
                            it.spec.multiplexerSessionName == name))
            }
            .forEach { tab ->
                if (terminated) {
                    // Stop recovery so a killed session is never automatically recreated. Keep the
                    // tab
                    // available for the manager to choose another session or for explicit Close.
                    tab.spec =
                        tab.spec.copy(
                            multiplexerCreateIfMissing = false,
                            tmuxSessionIdentity = identity,
                        )
                    tab.engine.disconnect()
                } else if (name != null) {
                    tab.spec =
                        tab.spec.copy(
                            multiplexerSessionName = name,
                            tmuxSessionIdentity = identity,
                            multiplexerCreateIfMissing = false,
                        )
                    tab.engine.trackTmuxSession(identity, name)
                }
            }
    }

    suspend fun switchTmuxSession(
        tabId: String,
        spec: TabSpec,
        session: RemoteMultiplexerSession,
    ): TabSession {
        check(_activeTabId.value == tabId) { "Active tab changed" }
        val tab = _tabs.value.first { it.id == tabId && it.spec.sameEndpoint(spec) }
        tab.spec =
            tab.spec.copy(
                multiplexerSessionName = session.name,
                tmuxSessionIdentity = session.identity,
                multiplexerCreateIfMissing = false,
            )
        withTimeout(30_000) { reconnectTab(tab).join() }
        check(tab.sessionState.value.status == SessionStatus.Connected) {
            tab.sessionState.value.error ?: "Could not connect to tmux session"
        }
        return tab
    }

    private suspend fun <T> withPreflightEngine(block: suspend (TerminalSessionEngine) -> T): T =
        preflightMutex.withLock {
            val engine =
                TerminalSessionEngine(
                    {},
                    scope,
                    newLocalShellService(),
                    hostKeyStore,
                    tailscaleStatusChecker,
                )
            preflightEngine = engine
            val promptJob = scope.launch {
                engine.hostKeyPrompt.collect { prompt ->
                    if (preflightEngine === engine) {
                        _preflightHostKeyPrompt.value = prompt
                    }
                }
            }
            preflightPromptJob = promptJob
            return@withLock try {
                block(engine)
            } finally {
                promptJob.cancel()
                if (preflightEngine === engine) {
                    preflightEngine = null
                    if (preflightPromptJob === promptJob) preflightPromptJob = null
                    _preflightHostKeyPrompt.value = null
                }
                engine.dispose()
            }
        }

    fun openTab(spec: TabSpec): TabSession {
        val id = UUID.randomUUID().toString()
        val engine =
            TerminalSessionEngine(
                { text -> publishTerminalClipboard(id, text) },
                scope,
                newLocalShellService(),
                hostKeyStore,
                tailscaleStatusChecker,
            )
        val tab = TabSession(id, spec, engine)
        _tabs.value = _tabs.value + tab
        _activeTabId.value = id
        engine.connect(
            host = spec.host,
            port = spec.port,
            username = spec.username,
            password = spec.password,
            authMethod = spec.authMethod,
            publicKeyOpenSsh = spec.publicKeyOpenSsh,
            privateKeyPem = spec.privateKeyPem,
            keyPassphrase = spec.keyPassphrase,
            transport = spec.transport,
            sessionKey = sessionKeyFor(tab),
            postConnectCommand = spec.postConnectCommand,
            multiplexer = spec.multiplexer,
            multiplexerSessionName = spec.multiplexerSessionName,
            multiplexerCreateIfMissing = spec.multiplexerCreateIfMissing,
            tmuxSessionIdentity = spec.tmuxSessionIdentity,
        )
        return tab
    }

    fun selectTab(id: String) {
        if (_tabs.value.any { it.id == id }) {
            _activeTabId.value = id
        }
    }

    fun closeTab(id: String) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        val remaining = _tabs.value.filterNot { it.id == id }
        _tabs.value = remaining
        if (_activeTabId.value == id) {
            val nextSameHost = remaining.firstOrNull { it.spec.hostId == tab.spec.hostId }
            _activeTabId.value = nextSameHost?.id ?: remaining.firstOrNull()?.id
        }
        tab.engine.dispose()
        val endpoint = tab.spec.forwardEndpoint()
        if (remaining.none { it.spec.forwardEndpoint() == endpoint }) {
            portForwards.stopEndpoint(endpoint)
        }
    }

    /**
     * Returns how to reach [url] when it points at the remote machine's own
     * loopback (a dev server's `http://localhost:3000`), or null when the URL
     * should open as-is. Local shell tabs run on the phone, so their loopback
     * links already work.
     */
    fun forwardableLink(url: String): ForwardableLink? {
        val tab = activeTab.value ?: return null
        if (tab.spec.transport == Transport.LocalShell) return null
        val target = LocalLinkTarget.parse(url) ?: return null
        return ForwardableLink(target, tab.spec)
    }

    /**
     * Starts (or reuses) an SSH forward for [link] and returns the URL the phone
     * browser should open. Throws with a readable reason when the forward cannot
     * be set up, e.g. nothing listens on that port on the server.
     */
    suspend fun openForward(link: ForwardableLink): String =
        withContext(Dispatchers.IO) {
            val spec = link.spec
            val forward =
                try {
                    portForwards.ensure(spec.forwardEndpoint(), link.target) {
                        connectForwardTransport(spec)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IllegalStateException(forwardFailureMessage(link, e), e)
                }
            link.target.urlForLocalPort(forward.localPort)
        }

    /** Short reasons for a toast; libssh2's raw text is long and technical. */
    private fun forwardFailureMessage(link: ForwardableLink, error: Exception): String {
        val raw = error.message.orEmpty()
        return when {
            raw.contains("connect failed", ignoreCase = true) ->
                "Nothing is listening on ${link.target.label} on ${link.hostLabel}"
            raw.contains("prohibited", ignoreCase = true) ->
                "${link.hostLabel} does not allow port forwarding"
            else -> "Could not forward ${link.target.label}: ${raw.ifBlank { "unknown error" }}"
        }
    }

    /**
     * Forwards use their own SSH connection so tunnel traffic never competes
     * with, or blocks on, the terminal's channel. The host key was confirmed
     * when the tab connected, so only an exact match is accepted here.
     */
    private fun connectForwardTransport(spec: TabSpec): SshForwardTransport {
        val ssh =
            NativeSshService(
                hostKeyPolicy = { host, port, algorithm, bytes ->
                    hostKeyStore.check(host, port, algorithm, bytes) is HostKeyCheck.Match
                },
            )
        try {
            ssh.connect(
                host = spec.host,
                port = spec.port,
                username = spec.username,
                authMethod = spec.authMethod,
                password = if (spec.authMethod == AuthMethod.Password) spec.password else "",
                publicKeyOpenSsh = spec.publicKeyOpenSsh,
                privateKeyPem = spec.privateKeyPem,
                keyPassphrase = spec.keyPassphrase,
            )
        } catch (e: Throwable) {
            ssh.close()
            throw e
        }
        return SshForwardTransport(ssh)
    }

    private fun TabSpec.forwardEndpoint(): String = "${transport.name}|$username@$host:$port"

    fun reconnectActive() {
        val tab = activeTab.value ?: return
        reconnectTab(tab)
    }

    fun switchActiveMultiplexerSession(sessionName: String): Boolean {
        val tab = activeTab.value ?: return false
        val type = tab.spec.multiplexer ?: MultiplexerRegistry.defaultType
        MultiplexerRegistry.forType(type) ?: return false
        val updatedSpec = tab.spec.copy(
            multiplexer = type,
            multiplexerSessionName = sessionName,
            multiplexerCreateIfMissing = false,
        )
        tab.spec = updatedSpec
        reconnectTab(tab)
        return true
    }

    fun reconnectTab(tab: TabSession): Job {
        val spec = tab.spec
        return tab.engine.connect(
            host = spec.host,
            port = spec.port,
            username = spec.username,
            password = spec.password,
            authMethod = spec.authMethod,
            publicKeyOpenSsh = spec.publicKeyOpenSsh,
            privateKeyPem = spec.privateKeyPem,
            keyPassphrase = spec.keyPassphrase,
            transport = spec.transport,
            sessionKey = sessionKeyFor(tab),
            postConnectCommand = spec.postConnectCommand,
            multiplexer = spec.multiplexer,
            multiplexerSessionName = spec.multiplexerSessionName,
            multiplexerCreateIfMissing = spec.multiplexerCreateIfMissing,
            tmuxSessionIdentity = spec.tmuxSessionIdentity,
        )
    }

    fun disconnect() {
        preflightPromptJob?.cancel()
        preflightPromptJob = null
        preflightEngine?.dispose()
        preflightEngine = null
        _preflightHostKeyPrompt.value = null
        val tabs = _tabs.value
        _tabs.value = emptyList()
        _activeTabId.value = null
        tabs.forEach { it.engine.dispose() }
        portForwards.stopAll()
    }

    private fun activeEngine(): TerminalSessionEngine? = activeTab.value?.engine

    private fun sessionKeyFor(tab: TabSession): String =
        if (tab.spec.transport == Transport.LocalShell) {
            "local-shell:${tab.id}"
        } else {
            tab.spec.sessionKey
        }

    private fun newLocalShellService(): NativeLocalShellService =
        NativeLocalShellService(appContext.filesDir, appContext.cacheDir)

    private fun activeSftpEngine(): TerminalSessionEngine? =
        activeTab.value?.takeIf { it.spec.transport != Transport.LocalShell }?.engine

    private fun sftpEngineForTab(tabId: String): TerminalSessionEngine? =
        _tabs.value.firstOrNull { it.id == tabId && it.spec.transport != Transport.LocalShell }?.engine

    fun resize(
        cols: Int,
        rows: Int,
        cellWidth: Int,
        cellHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        activeEngine()?.resize(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight)
    }

    fun scroll(delta: Int, x: Float, y: Float) {
        activeEngine()?.scroll(delta, x, y)
    }

    fun scrollToActive() {
        activeEngine()?.scrollToActive()
    }

    fun writeKey(
        key: Int,
        codepoint: Int,
        mods: Int,
        action: Int,
        utf8: String? = null,
        consumedMods: Int = 0,
    ) {
        activeEngine()?.writeKey(key, codepoint, mods, action, utf8, consumedMods)
    }

    fun writeText(text: String) {
        activeEngine()?.writeText(text)
    }

    fun writePaste(text: String) {
        activeEngine()?.writePaste(text)
    }

    fun sendFocusEvent(focused: Boolean) {
        activeEngine()?.sendFocusEvent(focused)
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
        activeEngine()?.sendMouseEvent(action, button, mods, x, y, anyButtonPressed, trackLastCell)
    }

    fun setColorScheme(isDark: Boolean) {
        _tabs.value.forEach { it.engine.setColorScheme(isDark) }
    }

    fun setDefaultColors(fg: IntArray?, bg: IntArray?, cursor: IntArray?, palette: ByteArray?) {
        _tabs.value.forEach { it.engine.setDefaultColors(fg, bg, cursor, palette) }
    }

    fun respondToHostKey(accepted: Boolean) {
        if (_preflightHostKeyPrompt.value != null) {
            preflightEngine?.respondToHostKey(accepted)
        } else {
            activeEngine()?.respondToHostKey(accepted)
        }
    }

    suspend fun sftpListDirectory(path: String): List<String> =
        activeSftpEngine()?.sftpListDirectory(path) ?: emptyList()

    suspend fun sftpListDirectory(tabId: String, path: String): List<String> =
        sftpEngineForTab(tabId)?.sftpListDirectory(path) ?: emptyList()

    suspend fun sftpRealpath(path: String): String = activeSftpEngine()?.sftpRealpath(path) ?: "/"

    suspend fun sftpRealpath(tabId: String, path: String): String =
        sftpEngineForTab(tabId)?.sftpRealpath(path) ?: "/"

    suspend fun sftpOpenWrite(path: String) {
        activeSftpEngine()?.sftpOpenWrite(path)
    }

    suspend fun sftpOpenWrite(tabId: String, path: String) {
        sftpEngineForTab(tabId)?.sftpOpenWrite(path)
    }

    suspend fun sftpWriteChunk(data: ByteArray): Int = activeSftpEngine()?.sftpWriteChunk(data) ?: 0

    suspend fun sftpWriteChunk(tabId: String, data: ByteArray): Int =
        sftpEngineForTab(tabId)?.sftpWriteChunk(data) ?: 0

    suspend fun sftpCloseWrite() {
        activeSftpEngine()?.sftpCloseWrite()
    }

    suspend fun sftpCloseWrite(tabId: String) {
        sftpEngineForTab(tabId)?.sftpCloseWrite()
    }

    /**
     * Streams the remote file at [path] into [output], reporting bytes copied
     * so far. Chunks are read one call at a time so the terminal keeps working
     * during long downloads; cancelling the caller stops between chunks.
     */
    suspend fun sftpDownload(
        tabId: String,
        path: String,
        output: java.io.OutputStream,
        onProgress: (Long) -> Unit,
    ): Long {
        val engine = sftpEngineForTab(tabId) ?: throw IllegalStateException("Connection closed")
        engine.sftpOpenRead(path)
        var copied = 0L
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val chunk = engine.sftpReadChunk(DOWNLOAD_CHUNK_BYTES)
                if (chunk.isEmpty()) break
                withContext(Dispatchers.IO) { output.write(chunk) }
                copied += chunk.size
                onProgress(copied)
            }
        } finally {
            withContext(NonCancellable) { runCatching { engine.sftpCloseRead() } }
        }
        return copied
    }

    suspend fun sftpReadFile(tabId: String, path: String, maxBytes: Int): ByteArray =
        sftpEngineForTab(tabId)?.sftpReadFile(path, maxBytes) ?: ByteArray(0)

    suspend fun sftpDelete(tabId: String, path: String, isDirectory: Boolean) {
        sftpEngineForTab(tabId)?.sftpDelete(path, isDirectory)
    }

    companion object {
        /** Matches the native per-call cap; larger chunks are faster over SFTP. */
        private const val DOWNLOAD_CHUNK_BYTES = 256 * 1024

        @Volatile private var instance: TerminalSessionRepository? = null

        fun getInstance(application: Application): TerminalSessionRepository {
            return instance
                ?: synchronized(this) {
                    instance
                        ?: TerminalSessionRepository(application).also { created ->
                            instance = created
                        }
                }
        }
    }
}
