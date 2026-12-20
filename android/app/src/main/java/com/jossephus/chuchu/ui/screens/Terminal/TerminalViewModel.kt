package com.jossephus.chuchu.ui.screens.Terminal

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.jossephus.chuchu.R
import com.jossephus.chuchu.data.db.AppDatabase
import com.jossephus.chuchu.data.repository.HostRepository
import com.jossephus.chuchu.data.repository.SettingsRepository
import com.jossephus.chuchu.data.repository.SshKeyRepository
import com.jossephus.chuchu.model.HostProfile
import com.jossephus.chuchu.model.LocalEnvironment
import com.jossephus.chuchu.model.MultiplexerType
import com.jossephus.chuchu.model.Transport
import com.jossephus.chuchu.plugin.PluginManager
import com.jossephus.chuchu.plugin.api.RemoteMultiplexerSession
import com.jossephus.chuchu.service.multiplexer.TmuxSessionInfo
import com.jossephus.chuchu.service.ssh.SshJumpHost
import com.jossephus.chuchu.service.ssh.TailscaleStatusChecker
import com.jossephus.chuchu.service.terminal.TerminalAlert
import com.jossephus.chuchu.service.terminal.ForwardableLink
import com.jossephus.chuchu.service.terminal.HostKeyPrompt
import com.jossephus.chuchu.service.terminal.SessionState
import com.jossephus.chuchu.service.terminal.TabSession
import com.jossephus.chuchu.service.multiplexer.TmuxSessionIdentity
import com.jossephus.chuchu.service.terminal.TabSpec
import com.jossephus.chuchu.service.terminal.sameEndpoint
import com.jossephus.chuchu.service.terminal.TerminalMouseAction
import com.jossephus.chuchu.service.terminal.TerminalMouseButton
import com.jossephus.chuchu.service.terminal.TerminalSessionRepository
import com.jossephus.chuchu.ui.screens.Files.ConnectionTab
import com.jossephus.chuchu.ui.screens.Files.FileBrowserEntry
import com.jossephus.chuchu.ui.screens.Files.FileBrowserUiState
import com.jossephus.chuchu.ui.screens.Files.FileEntryType
import com.jossephus.chuchu.ui.screens.Files.FileSort
import com.jossephus.chuchu.ui.screens.Files.UploadProgress
import com.jossephus.chuchu.ui.terminal.GhosttyKeyAction
import com.jossephus.chuchu.ui.terminal.resolveRemotePath
import com.jossephus.chuchu.ui.terminal.pathFallbacks
import com.jossephus.chuchu.ui.terminal.HardwareKeyEvent
import com.jossephus.chuchu.ui.terminal.TerminalSpecialKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val tailscaleStatusChecker = TailscaleStatusChecker(application)
    private val sessionRepository = TerminalSessionRepository.getInstance(application)
    private val database = AppDatabase.getInstance(application)
    private val hostRepository = HostRepository(database.hostProfileDao())
    private val sshKeyRepository = SshKeyRepository(database.sshKeyDao())
    private val settingsRepository = SettingsRepository.getInstance(application)
    private val plugins = PluginManager.getInstance(application)

    private sealed class PendingMultiplexerAction(open val spec: TabSpec) {
        data class Open(override val spec: TabSpec) : PendingMultiplexerAction(spec)
        data class Reconnect(val tabId: String, override val spec: TabSpec) : PendingMultiplexerAction(spec)
    }

    private val _multiplexerState = MutableStateFlow(MultiplexerUiState())
    val multiplexerState: StateFlow<MultiplexerUiState> = _multiplexerState.asStateFlow()
    private val _drawerServerSessions = MutableStateFlow(DrawerServerSessionsState())
    val drawerServerSessions: StateFlow<DrawerServerSessionsState> = _drawerServerSessions.asStateFlow()
    private var drawerServerSessionsJob: Job? = null
    private var pendingMultiplexerAction: PendingMultiplexerAction? = null
    private var multiplexerActionGeneration = 0L
    private var multiplexerSessionListGeneration = 0L
    private var multiplexerDuplicateInFlight = false

    val tmuxManager =
        TmuxManagerController(
            viewModelScope,
            object : TmuxManagerBackend {
                override fun currentContext(): TmuxManagerContext? =
                    sessionRepository.tabs.value
                        .firstOrNull { it.id == sessionRepository.activeTabId.value }
                        ?.let { TmuxManagerContext(it.id, it.spec) }

                override suspend fun list(
                    context: TmuxManagerContext
                ): List<TmuxSessionInfo> {
                    val sessions =
                        sessionRepository.withTmuxService(context.tabId, context.spec) { it.list() }
                    sessionRepository.recordTmuxSessions(context.spec, sessions)
                    return sessions
                }

                override suspend fun create(
                    context: TmuxManagerContext,
                    name: String,
                    directory: String,
                ) {
                    sessionRepository.withTmuxService(context.tabId, context.spec) {
                        it.create(
                            name,
                            directory,
                            sessionRepository.openMultiplexerSessionNamesForHost(
                                context.spec.hostId,
                                MultiplexerType.Tmux,
                            ),
                        )
                    }
                }

                override suspend fun rename(
                    context: TmuxManagerContext,
                    session: TmuxSessionInfo,
                    name: String,
                ) {
                    val identity = requireNotNull(session.identity)
                    sessionRepository.withTmuxService(context.tabId, context.spec) {
                        it.rename(identity, name)
                    }
                    sessionRepository.updateTmuxSession(context.spec, identity, name = name)
                }

                override suspend fun terminate(
                    context: TmuxManagerContext,
                    session: TmuxSessionInfo,
                ) {
                    val identity = requireNotNull(session.identity)
                    sessionRepository.withTmuxService(context.tabId, context.spec) {
                        it.terminate(identity)
                    }
                    sessionRepository.updateTmuxSession(
                        context.spec,
                        identity,
                        name = session.name,
                        terminated = true,
                    )
                }

                override suspend fun preview(
                    context: TmuxManagerContext,
                    session: TmuxSessionInfo,
                ): String =
                    sessionRepository.withTmuxService(context.tabId, context.spec) {
                        it.preview(requireNotNull(session.identity))
                    }

                override suspend fun connect(
                    context: TmuxManagerContext,
                    session: TmuxSessionInfo,
                ) {
                    sessionRepository.withTmuxService(context.tabId, context.spec) {
                        it.verify(requireNotNull(session.identity))
                    }
                    sessionRepository.switchTmuxSession(context.tabId, context.spec, session)
                }
            },
        )

    private val _tailscaleActive = MutableStateFlow(tailscaleStatusChecker.isActive())
    val tailscaleActive: StateFlow<Boolean> = _tailscaleActive.asStateFlow()

    val tabs: StateFlow<List<TabSession>> = sessionRepository.tabs
    val activeTabId: StateFlow<String?> = sessionRepository.activeTabId
    val activeTab: StateFlow<TabSession?> = sessionRepository.activeTab
    val sessionState: StateFlow<SessionState> = sessionRepository.sessionState

    /**
     * The session without its terminal snapshot. The snapshot changes on every frame of
     * output and every resize, so screen chrome that reads [sessionState] recomposed the
     * whole terminal screen per frame; only the viewport reads the snapshot itself.
     */
    val sessionChrome: StateFlow<SessionState> =
        sessionState
            .map { it.copy(snapshot = null) }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, sessionState.value.copy(snapshot = null))

    /** Whether the terminal has drawn anything yet, without following each new snapshot. */
    val hasSnapshot: StateFlow<Boolean> =
        sessionState
            .map { it.snapshot != null }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, sessionState.value.snapshot != null)
    val hostKeyPrompt: StateFlow<HostKeyPrompt?> = sessionRepository.hostKeyPrompt
    val hosts: StateFlow<List<HostProfile>> =
        hostRepository.observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val hostsLoaded: StateFlow<Boolean> =
        hosts.map { true }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // The screen attaches while it is the one on show. Hiding it (Settings, backgrounding) drops the
    // attachment so the session stops serialising snapshots nobody can see.
    private var screenVisible = false

    fun onScreenVisible() {
        if (screenVisible) return
        screenVisible = true
        sessionRepository.attachClient()
    }

    fun onScreenHidden() {
        if (!screenVisible) return
        screenVisible = false
        sessionRepository.detachClient()
    }

    init {
        viewModelScope.launch {
            activeTabId.collect { tmuxManager.connectionChanged() }
        }
    }

    private val _connectionTabByTab = MutableStateFlow<Map<String, ConnectionTab>>(emptyMap())
    private val _fileBrowserStateByTab =
        MutableStateFlow<Map<String, FileBrowserUiState>>(emptyMap())
    private val fileHomeByTab = ConcurrentHashMap<String, String>()
    // One in-flight job per tab for each operation; launching a new one cancels
    // the previous, so stale responses can never overwrite newer state.
    private val fileBrowserRefreshJobs = ConcurrentHashMap<String, Job>()
    private val fileBrowserResolverJobs = ConcurrentHashMap<String, Job>()

    val selectedTab: StateFlow<ConnectionTab> =
        combine(activeTabId, _connectionTabByTab) { id, map ->
                if (id == null) ConnectionTab.Terminal else map[id] ?: ConnectionTab.Terminal
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ConnectionTab.Terminal)

    val fileBrowserState: StateFlow<FileBrowserUiState> =
        combine(activeTabId, _fileBrowserStateByTab) { id, map ->
                if (id == null) FileBrowserUiState() else map[id] ?: FileBrowserUiState()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, FileBrowserUiState())

    fun selectTabForHost(hostId: Long?): TabSession? {
        val existing = sessionRepository.tabsForHost(hostId)
        if (existing.isEmpty()) return null
        val activeId = sessionRepository.activeTabId.value
        val target = existing.firstOrNull { it.id == activeId } ?: existing.last()
        sessionRepository.selectTab(target.id)
        return target
    }

    fun selectTabForTarget(hostId: Long, target: String): TabSession? {
        val existing = sessionRepository.tabsForHost(hostId).firstOrNull { it.target == target } ?: return null
        sessionRepository.selectTab(existing.id)
        return existing
    }

    fun selectLocalShellTab(environment: LocalEnvironment): TabSession? {
        val existing = sessionRepository.tabs.value.filter { it.spec.isLocal(environment) }
        if (existing.isEmpty()) return null
        val activeId = sessionRepository.activeTabId.value
        val target = existing.firstOrNull { it.id == activeId } ?: existing.last()
        sessionRepository.selectTab(target.id)
        return target
    }

    fun openTab(spec: TabSpec): TabSession {
        refreshTailscaleStatus()
        return sessionRepository.openTab(spec)
    }

    data class PreparedTabOpen(
        val spec: TabSpec,
        val requiresVerification: Boolean,
    )

    suspend fun prepareTabOpenForHost(hostId: Long): PreparedTabOpen? {
        val host = hostRepository.getById(hostId) ?: return null
        return prepareTabOpen(host)
    }

    suspend fun prepareTabOpen(host: HostProfile): PreparedTabOpen {
        val key = host.keyId?.let { sshKeyRepository.getById(it) }
        val spec = TabSpec.fromHostProfile(
            host = host,
            multiplexers = plugins.multiplexers,
            publicKeyOpenSsh = key?.publicKeyOpenSsh.orEmpty(),
            privateKeyPem = key?.privateKeyPem.orEmpty(),
            jumpHost = resolveJumpHost(host),
        )
        val requiresVerification =
            settingsRepository.requireAuthOnConnect.value || host.requireAuthOnConnect
        return PreparedTabOpen(spec = spec, requiresVerification = requiresVerification)
    }

    private suspend fun resolveJumpHost(host: HostProfile): SshJumpHost? {
        val jumpHostId = host.jumpHostId?.takeIf { it != host.id } ?: return null
        val jump = hostRepository.getById(jumpHostId) ?: return null
        val key = jump.keyId?.let { sshKeyRepository.getById(it) }
        return SshJumpHost.fromHostProfile(jump, key)
    }

    fun duplicateActiveTab(): TabSession? {
        val current = sessionRepository.activeTab.value ?: return null
        return duplicate(current)
    }

    fun duplicateTab(tabId: String): TabSession? {
        val tab = sessionRepository.tabs.value.firstOrNull { it.id == tabId } ?: return null
        return duplicate(tab)
    }

    private fun duplicate(tab: TabSession): TabSession? {
        if (tab.spec.usesRuntimeMultiplexer) {
            startMultiplexerDuplicate(tab.spec)
            return null
        }
        return openTab(sessionRepository.duplicateSpec(tab))
    }

    private fun startMultiplexerDuplicate(spec: TabSpec) {
        if (multiplexerDuplicateInFlight) return
        multiplexerDuplicateInFlight = true
        _multiplexerState.value =
            _multiplexerState.value.copy(
                duplicateLoading = true,
                preflightError = null,
            )
        val duplicateSpec = spec.copy(
            multiplexer = spec.multiplexer ?: MultiplexerType.Default,
            multiplexerSessionName = null,
            tmuxSessionIdentity = null,
            multiplexerCreateIfMissing = true,
        )
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = runCatching { sessionRepository.resolveMultiplexerSessionName(duplicateSpec) }
                withContext(Dispatchers.Main) {
                    result.fold(
                        onSuccess = { name ->
                            openTab(duplicateSpec.copy(multiplexerSessionName = name))
                        },
                        onFailure = { error ->
                            _multiplexerState.value = _multiplexerState.value.copy(
                                preflightError =
                                    error.message
                                        ?: app.getString(R.string.terminal_error_create_mux),
                            )
                        },
                    )
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    multiplexerDuplicateInFlight = false
                    _multiplexerState.value = _multiplexerState.value.copy(duplicateLoading = false)
                }
            }
        }
    }

    fun initiateMultiplexerOpen(spec: TabSpec) {
        beginMultiplexerAction(PendingMultiplexerAction.Open(spec))
    }

    private fun initiateMultiplexerReconnect(tab: TabSession) {
        beginMultiplexerAction(PendingMultiplexerAction.Reconnect(tab.id, tab.spec))
    }

    private fun beginMultiplexerAction(action: PendingMultiplexerAction) {
        val preparedAction = when (action) {
            is PendingMultiplexerAction.Open -> action.copy(
                spec = action.spec.copy(multiplexer = action.spec.multiplexer ?: MultiplexerType.Default),
            )
            is PendingMultiplexerAction.Reconnect -> action.copy(
                spec = action.spec.copy(multiplexer = action.spec.multiplexer ?: MultiplexerType.Default),
            )
        }
        if (
            pendingMultiplexerAction == preparedAction &&
                _multiplexerState.value.preflightLoading
        ) {
            // Keep the original generation alive while its host-key prompt is awaiting a decision.
            return
        }
        val actionGeneration = ++multiplexerActionGeneration
        pendingMultiplexerAction = preparedAction
        val spec = preparedAction.spec
        val label = spec.multiplexer?.label ?: MultiplexerType.Default.label
        val reconnectRecovery = preparedAction is PendingMultiplexerAction.Reconnect
        if (spec.transport == Transport.Mosh) {
            _multiplexerState.value = MultiplexerUiState(
                preflightError =
                    app.getString(R.string.terminal_error_mosh_unsupported, label),
                reconnectRecovery = reconnectRecovery,
            )
            return
        }
        if (spec.multiplexer != null && plugins.multiplexers[spec.multiplexer.id] == null) {
            _multiplexerState.value = MultiplexerUiState(
                preflightError =
                    app.getString(
                        R.string.terminal_error_multiplexer_unsupported,
                        spec.multiplexer.label,
                    ),
                reconnectRecovery = reconnectRecovery,
            )
            return
        }
        _multiplexerState.value = MultiplexerUiState(
            preflightLoading = true,
            preflightHostLabel = spec.tabLabel,
            reconnectRecovery = reconnectRecovery,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching {
                sessionRepository.resolveMultiplexerSessionName(
                    spec = spec,
                    reuseDetachedChuchuSession =
                        preparedAction is PendingMultiplexerAction.Open &&
                            spec.multiplexerSessionName.isNullOrBlank(),
                )
            }
            withContext(Dispatchers.Main) {
                if (!isCurrentMultiplexerAction(actionGeneration, preparedAction)) return@withContext
                result.fold(
                    onSuccess = { sessionName ->
                        completeMultiplexerAction(actionGeneration, preparedAction, sessionName)
                    },
                    onFailure = { error ->
                        _multiplexerState.value = _multiplexerState.value.copy(
                            preflightLoading = false,
                            preflightHostLabel = null,
                            preflightError =
                                error.message
                                    ?: app.getString(R.string.terminal_error_prepare_mux),
                        )
                    },
                )
            }
        }
    }

    private fun isCurrentMultiplexerAction(actionGeneration: Long, action: PendingMultiplexerAction): Boolean =
        multiplexerActionGeneration == actionGeneration && pendingMultiplexerAction == action

    private fun completeMultiplexerAction(
        actionGeneration: Long,
        action: PendingMultiplexerAction,
        sessionName: String,
    ) {
        if (!isCurrentMultiplexerAction(actionGeneration, action)) return
        val nextSpec = action.spec.copy(
            multiplexer = action.spec.multiplexer ?: MultiplexerType.Default,
            multiplexerSessionName = sessionName,
            multiplexerCreateIfMissing = action.spec.multiplexerCreateIfMissing,
        )
        pendingMultiplexerAction = null
        _multiplexerState.value = MultiplexerUiState()
        when (action) {
            is PendingMultiplexerAction.Open -> openTab(nextSpec)
            is PendingMultiplexerAction.Reconnect -> {
                if (!reconnectTabWithSpec(action.tabId, nextSpec)) {
                    _multiplexerState.value = MultiplexerUiState(
                        preflightError = app.getString(R.string.terminal_error_session_gone),
                        reconnectRecovery = true,
                    )
                }
            }
        }
    }

    private fun reconnectTabWithSpec(tabId: String, spec: TabSpec): Boolean {
        val tab = sessionRepository.tabs.value.firstOrNull { it.id == tabId } ?: return false
        refreshTailscaleStatus()
        tab.spec = spec
        sessionRepository.reconnectTab(tab)
        return true
    }

    fun listMultiplexerSessionsForCurrentHost() {
        val tab = sessionRepository.activeTab.value ?: return
        val requestGeneration = ++multiplexerSessionListGeneration
        val sourceTabId = tab.id
        val sourceHostId = tab.spec.hostId
        val spec = tab.spec.copy(multiplexer = tab.spec.multiplexer ?: MultiplexerType.Default)
        _multiplexerState.value = _multiplexerState.value.copy(
            sessions = emptyList(),
            sessionsLoading = true,
            sessionsError = null,
            sessionsSourceTabId = sourceTabId,
            sessionsSourceHostId = sourceHostId,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { sessionRepository.listMultiplexerSessions(spec) }
            withContext(Dispatchers.Main) {
                val activeTab = sessionRepository.activeTab.value
                if (requestGeneration != multiplexerSessionListGeneration || activeTab?.id != sourceTabId) {
                    return@withContext
                }
                result.fold(
                    onSuccess = { sessions ->
                        _multiplexerState.value = _multiplexerState.value.copy(
                            sessions = sessions,
                            sessionsLoading = false,
                            sessionsError = null,
                            sessionsSourceTabId = sourceTabId,
                            sessionsSourceHostId = sourceHostId,
                        )
                    },
                    onFailure = { error ->
                        _multiplexerState.value = _multiplexerState.value.copy(
                            sessions = emptyList(),
                            sessionsLoading = false,
                            sessionsError =
                                error.message
                                    ?: app.getString(R.string.terminal_error_list_sessions),
                            sessionsSourceTabId = sourceTabId,
                            sessionsSourceHostId = sourceHostId,
                        )
                    },
                )
            }
        }
    }

    fun createNextMultiplexerSession() {
        val tab = sessionRepository.activeTab.value ?: return
        if (tab.spec.multiplexer == MultiplexerType.Tmux) {
            tmuxManager.openCreateDialog()
            return
        }
        val nextSpec = tab.spec.copy(
            multiplexer = tab.spec.multiplexer ?: MultiplexerType.Default,
            multiplexerSessionName = null,
            tmuxSessionIdentity = null,
            multiplexerCreateIfMissing = true,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { sessionRepository.resolveMultiplexerSessionName(nextSpec) }
            withContext(Dispatchers.Main) {
                result.fold(
                    onSuccess = { name ->
                        openTab(nextSpec.copy(multiplexerSessionName = name))
                        listMultiplexerSessionsForCurrentHost()
                    },
                    onFailure = { error ->
                        _multiplexerState.value = _multiplexerState.value.copy(
                            sessionsError =
                                error.message
                                    ?: app.getString(R.string.terminal_error_create_mux),
                        )
                    },
                )
            }
        }
    }

    fun switchToMultiplexerSession(name: String, sourceTabId: String?) {
        val activeTab = sessionRepository.activeTab.value
        val state = _multiplexerState.value
        val activeHostId = activeTab?.spec?.hostId
        val sessionListMatchesTab = sourceTabId != null && state.sessionsSourceTabId == sourceTabId && activeTab?.id == sourceTabId
        val sourceTab = sessionRepository.tabs.value.firstOrNull { it.id == sourceTabId }
        val sessionListMatchesHost = sourceTab != null && activeTab != null && sourceTab.spec.sameEndpoint(activeTab.spec)
        if (activeTab == null || (!sessionListMatchesTab && !sessionListMatchesHost)) {
            _multiplexerState.value = state.copy(
                sessions = emptyList(),
                sessionsLoading = false,
                sessionsError = app.getString(R.string.terminal_error_session_list_stale),
                sessionsSourceTabId = activeTab?.id,
                sessionsSourceHostId = activeHostId,
            )
            return
        }
        if (activeTab.spec.multiplexer == MultiplexerType.Tmux) {
            viewModelScope.launch {
                try {
                    // The panel lists names only; resolve the identity so the switch
                    // attaches to exactly this session rather than recreating a name.
                    val session =
                        sessionRepository.withTmuxService(activeTab.id, activeTab.spec) { service ->
                            service.list()
                                .firstOrNull { it.name == name && it.identity != null }
                                ?.also { service.verify(requireNotNull(it.identity)) }
                        } ?: error("tmux session \"$name\" is no longer available")
                    sessionRepository.switchTmuxSession(activeTab.id, activeTab.spec, session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _multiplexerState.value = _multiplexerState.value.copy(sessionsError = e.message)
                }
            }
        } else sessionRepository.switchActiveMultiplexerSession(name)
    }

    /**
     * Lists the multiplexer sessions on the active tab's host for the session drawer. Kept
     * apart from [multiplexerState], which the tab manager's attach panel owns, so opening
     * the drawer never clears or redirects that panel.
     */
    fun takeUnseenAlert(tabId: String): TerminalAlert.Notification? = sessionRepository.takeUnseenAlert(tabId)

    fun refreshDrawerServerSessions() {
        val tab = sessionRepository.activeTab.value
        if (tab == null || !tab.spec.usesRuntimeMultiplexer) {
            drawerServerSessionsJob?.cancel()
            _drawerServerSessions.value = DrawerServerSessionsState()
            return
        }
        val tabId = tab.id
        val spec = tab.spec.copy(multiplexer = tab.spec.multiplexer ?: MultiplexerType.Default)
        val previous = _drawerServerSessions.value
        _drawerServerSessions.value =
            DrawerServerSessionsState(
                tabId = tabId,
                // Keep the last list for this tab visible while refreshing to avoid a flicker.
                sessions = if (previous.tabId == tabId) previous.sessions else emptyList(),
                loading = true,
            )
        drawerServerSessionsJob?.cancel()
        drawerServerSessionsJob =
            viewModelScope.launch {
                val result = runCatching { listServerSessions(tabId, spec) }
                result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                if (_drawerServerSessions.value.tabId != tabId) return@launch
                _drawerServerSessions.value =
                    result.fold(
                        onSuccess = { DrawerServerSessionsState(tabId = tabId, sessions = it) },
                        onFailure = {
                            DrawerServerSessionsState(
                                tabId = tabId,
                                error = it.message ?: app.getString(R.string.terminal_error_list_sessions),
                            )
                        },
                    )
            }
    }

    private suspend fun listServerSessions(tabId: String, spec: TabSpec): List<DrawerServerSession> =
        if (spec.multiplexer == MultiplexerType.Tmux) {
            // tmux reports identities, window counts and directories; the generic list has names only.
            sessionRepository.withTmuxService(tabId, spec) { it.list() }.map { session ->
                DrawerServerSession(
                    name = session.name,
                    attached = session.clientCount > 0,
                    windowCount = session.windowCount,
                    workingDirectory = session.workingDirectory,
                    tmuxIdentity = session.identity,
                )
            }
        } else {
            withContext(Dispatchers.IO) { sessionRepository.listMultiplexerSessions(spec) }.map {
                DrawerServerSession(name = it.name, attached = it.attached)
            }
        }

    /**
     * Opens an existing multiplexer session from the drawer in a new tab on the same host,
     * leaving the current tab attached where it is. tmux sessions are re-verified by identity
     * first so a session renamed or replaced since the list was read is not attached by name.
     */
    fun openServerSession(session: DrawerServerSession, onOpened: () -> Unit = {}) {
        val source = sessionRepository.activeTab.value ?: return
        val state = _drawerServerSessions.value
        if (state.tabId != source.id || state.opening != null) return
        _drawerServerSessions.value = state.copy(opening = session.name, error = null)
        val spec =
            source.spec.copy(
                multiplexer = source.spec.multiplexer ?: MultiplexerType.Default,
                multiplexerSessionName = session.name,
                tmuxSessionIdentity = session.tmuxIdentity,
                multiplexerCreateIfMissing = false,
            )
        viewModelScope.launch {
            try {
                val identity = session.tmuxIdentity
                if (spec.multiplexer == MultiplexerType.Tmux) {
                    checkNotNull(identity) { "tmux session \"${session.name}\" has no identity; refresh the list" }
                    sessionRepository.withTmuxService(source.id, source.spec) { it.verify(identity) }
                }
                openTab(spec)
                selectConnectionTab(ConnectionTab.Terminal)
                _drawerServerSessions.value = _drawerServerSessions.value.copy(opening = null)
                onOpened()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                _drawerServerSessions.value =
                    _drawerServerSessions.value.copy(
                        opening = null,
                        error = err.message ?: app.getString(R.string.terminal_error_list_sessions),
                    )
            }
        }
    }

    fun retryPendingMultiplexerOpen() {
        val action = pendingMultiplexerAction ?: return
        beginMultiplexerAction(action)
    }

    fun connectPendingWithoutMultiplexer(): Boolean {
        val action = pendingMultiplexerAction ?: return false
        val plainSpec = action.spec.copy(
            multiplexer = null,
            multiplexerSessionName = null,
            tmuxSessionIdentity = null,
            multiplexerCreateIfMissing = true,
        )
        _multiplexerState.value = MultiplexerUiState()
        pendingMultiplexerAction = null
        multiplexerActionGeneration += 1
        return when (action) {
            is PendingMultiplexerAction.Open -> {
                openTab(plainSpec)
                true
            }
            is PendingMultiplexerAction.Reconnect -> reconnectTabWithSpec(action.tabId, plainSpec)
        }
    }

    fun dismissMultiplexerRecovery(onBack: () -> Unit) {
        val shouldNavigateBack = pendingMultiplexerAction is PendingMultiplexerAction.Open
        _multiplexerState.value = MultiplexerUiState()
        pendingMultiplexerAction = null
        multiplexerActionGeneration += 1
        if (shouldNavigateBack) onBack()
    }

    fun selectTab(id: String) {
        sessionRepository.selectTab(id)
    }

    fun closeTab(id: String) {
        _connectionTabByTab.value = _connectionTabByTab.value - id
        _fileBrowserStateByTab.value = _fileBrowserStateByTab.value - id
        fileHomeByTab.remove(id)
        fileBrowserResolverJobs.remove(id)?.cancel()
        fileBrowserRefreshJobs.remove(id)?.cancel()
        sessionRepository.closeTab(id)
    }

    /** Non-null when [url] is the active server's localhost and needs an SSH forward. */
    fun forwardableLink(url: String): ForwardableLink? = sessionRepository.forwardableLink(url)

    /** Starts or reuses the forward and returns the URL for the phone browser. */
    suspend fun openForward(link: ForwardableLink): String = sessionRepository.openForward(link)

    fun reconnect() {
        refreshTailscaleStatus()
        val tab = sessionRepository.activeTab.value ?: return
        if (tab.spec.usesRuntimeMultiplexer) {
            initiateMultiplexerReconnect(tab)
        } else {
            sessionRepository.reconnectActive()
        }
    }

    fun selectConnectionTab(tab: ConnectionTab) {
        val id = activeTabId.value ?: return
        _connectionTabByTab.value = _connectionTabByTab.value + (id to tab)
        if (tab == ConnectionTab.Files) {
            val state = _fileBrowserStateByTab.value[id]
            if (state == null || state.entries.isEmpty()) {
                resolveInitialFilePathAndRefresh(id)
            }
        }
    }

    private fun updateFileBrowserState(
        id: String,
        transform: (FileBrowserUiState) -> FileBrowserUiState,
    ) {
        _fileBrowserStateByTab.update { current ->
            val previous = current[id] ?: FileBrowserUiState()
            current + (id to transform(previous))
        }
    }

    private fun tabExists(tabId: String): Boolean = sessionRepository.tabs.value.any { it.id == tabId }

    private fun currentSessionPwd(tabId: String): String? =
        sessionRepository.tabs.value
            .firstOrNull { it.id == tabId }
            ?.sessionState
            ?.value
            ?.pwd
            ?.takeIf { it.isNotBlank() }

    private suspend fun resolveRealpath(tabId: String, path: String): String? =
        try {
            sessionRepository.sftpRealpath(tabId, path).takeIf { it.isNotBlank() }
        } catch (err: CancellationException) {
            throw err
        } catch (_: Exception) {
            null
        }

    private fun resolveInitialFilePathAndRefresh(tabId: String) {
        if (!tabExists(tabId)) return
        val pwd = currentSessionPwd(tabId)
        if (pwd != null) {
            updateFileBrowserState(tabId) { it.copy(currentPath = pwd, resolvedHomePath = pwd) }
            refreshFileBrowser(tabId)
            return
        }
        val cachedHome = fileHomeByTab[tabId]
        if (cachedHome != null) {
            updateFileBrowserState(tabId) { it.copy(currentPath = cachedHome) }
            refreshFileBrowser(tabId)
            return
        }
        fileBrowserResolverJobs.remove(tabId)?.cancel()
        val resolverJob =
            viewModelScope.launch(Dispatchers.IO) {
                val tabState = sessionRepository.tabs.value.firstOrNull { it.id == tabId }
                val fallback = tabState?.engine?.state?.value?.pwd?.takeIf { it.isNotBlank() } ?: "/"
                val resolved = resolveRealpath(tabId, ".") ?: resolveRealpath(tabId, "~")
                if (!isActive || !tabExists(tabId)) return@launch
                val home = resolved ?: fallback
                val initial = currentSessionPwd(tabId) ?: home
                fileHomeByTab[tabId] = home
                updateFileBrowserState(tabId) {
                    it.copy(currentPath = initial, resolvedHomePath = initial)
                }
                refreshFileBrowser(tabId)
            }
        fileBrowserResolverJobs[tabId] = resolverJob
        resolverJob.invokeOnCompletion { fileBrowserResolverJobs.remove(tabId, resolverJob) }
    }

    fun refreshFileBrowser() {
        val tabId = activeTabId.value ?: return
        refreshFileBrowser(tabId)
    }

    private fun refreshFileBrowser(tabId: String) {
        if (!tabExists(tabId)) return
        val pwd =
            sessionRepository.tabs.value
                .firstOrNull { it.id == tabId }
                ?.sessionState
                ?.value
                ?.pwd
                ?.takeIf { it.isNotBlank() } ?: "/"
        val targetPath = (_fileBrowserStateByTab.value[tabId]?.currentPath?.ifBlank { pwd }) ?: pwd
        fileBrowserRefreshJobs.remove(tabId)?.cancel()
        updateFileBrowserState(tabId) {
            it.copy(currentPath = targetPath, isLoading = true, error = null)
        }
        val refreshJob =
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val rows = sessionRepository.sftpListDirectory(tabId, targetPath)
                    if (!isActive) return@launch
                    val entries = rows.map { row -> parseListingRow(targetPath, row) }
                    val current = _fileBrowserStateByTab.value[tabId] ?: FileBrowserUiState()
                    val sortedEntries =
                        when (current.sort) {
                            FileSort.Name -> entries.sortedBy { it.name.lowercase() }
                            FileSort.Size -> entries.sortedByDescending { it.sizeBytes ?: -1L }
                            FileSort.Modified ->
                                entries.sortedByDescending { it.modifiedAtText ?: "" }
                        }
                    if (isActive && current.currentPath == targetPath) {
                        updateFileBrowserState(tabId) {
                            it.copy(entries = sortedEntries, isLoading = false, error = null)
                        }
                    }
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    val current = _fileBrowserStateByTab.value[tabId]
                    if (isActive && current?.currentPath == targetPath) {
                        updateFileBrowserState(tabId) {
                            it.copy(
                                isLoading = false,
                                error =
                                    err.message
                                        ?: app.getString(R.string.files_error_list_directory),
                            )
                        }
                    }
                }
            }
        fileBrowserRefreshJobs[tabId] = refreshJob
        refreshJob.invokeOnCompletion { fileBrowserRefreshJobs.remove(tabId, refreshJob) }
    }

    /** One `name\tkind\tsize\tmtime` row from the native SFTP listing of [base]. */
    private fun parseListingRow(base: String, row: String): FileBrowserEntry {
        val parts = row.split('\t')
        val name = parts.getOrNull(0).orEmpty()
        val size = parts.getOrNull(2)?.toLongOrNull()
        val mtime = parts.getOrNull(3)?.toLongOrNull()
        val normalizedBase = base.trimEnd('/').ifEmpty { "/" }
        val type =
            when (parts.getOrNull(1).orEmpty()) {
                "dir" -> FileEntryType.Directory
                "file" -> FileEntryType.File
                "link" -> FileEntryType.Symlink
                else -> FileEntryType.Other
            }
        return FileBrowserEntry(
            name = name,
            path = if (normalizedBase == "/") "/$name" else "$normalizedBase/$name",
            type = type,
            sizeBytes = if (size == null || size <= 0L) null else size,
            modifiedAtText = mtime?.takeIf { it > 0L }?.let { formatMtime(it) },
        )
    }

    /** Whether paths printed in the active tab can be looked up and opened over SFTP. */
    fun terminalPathsSupported(): Boolean = activeTab.value?.spec?.transport?.supportsSftp == true

    /**
     * Finds what a path printed in the terminal refers to on the host. Relative paths resolve
     * against the shell's directory: tmux's active pane when the tab runs tmux (shells inside
     * tmux do not report it), otherwise the directory the shell reported, otherwise home.
     */
    suspend fun lookUpTerminalPath(printed: String): TerminalPathLookup =
        withContext(Dispatchers.IO) {
            val tab = sessionRepository.activeTab.value
                ?: return@withContext TerminalPathLookup.Failed(app.getString(R.string.terminal_path_no_session))
            val spellings = listOf(printed) + pathFallbacks(printed)
            try {
                val home =
                    fileHomeByTab[tab.id]
                        ?: resolveRealpath(tab.id, ".")?.also { fileHomeByTab[tab.id] = it }
                        ?: "/"
                val needsCwd = spellings.any { !it.startsWith("/") && !it.startsWith("~") }
                val cwd = if (needsCwd) terminalCwd(tab, home) else home
                val tried = spellings.map { resolveRemotePath(it, cwd, home) }.distinct()
                for (path in tried) {
                    statRemotePath(tab.id, path)?.let { return@withContext TerminalPathLookup.Found(it) }
                }
                TerminalPathLookup.Missing(tried.first())
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                TerminalPathLookup.Failed(err.message ?: err.javaClass.simpleName)
            }
        }

    private suspend fun terminalCwd(tab: TabSession, home: String): String {
        val spec = tab.spec
        val session = spec.multiplexerSessionName
        if (spec.multiplexer == MultiplexerType.Tmux && spec.usesRuntimeMultiplexer && session != null) {
            try {
                sessionRepository
                    .withTmuxService(tab.id, spec) { it.currentPath(spec.tmuxSessionIdentity, session) }
                    ?.let { return it }
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                // Fall back to what the shell reported.
            }
        }
        return currentSessionPwd(tab.id) ?: home
    }

    /** SFTP has no stat call in the bridge, so the parent is listed and the entry picked out. */
    private suspend fun statRemotePath(tabId: String, path: String, followLink: Boolean = true): FileBrowserEntry? {
        if (path == "/") return FileBrowserEntry(name = "/", path = "/", type = FileEntryType.Directory)
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        val name = path.substringAfterLast('/')
        val rows =
            try {
                sessionRepository.sftpListDirectory(tabId, parent)
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                return null
            }
        val entry = rows.firstOrNull { it.substringBefore('\t') == name }?.let { parseListingRow(parent, it) }
            ?: return null
        if (entry.type != FileEntryType.Symlink || !followLink) return entry
        // Show and open what the link points at, keeping the printed name.
        val target = resolveRealpath(tabId, path)?.takeIf { it != path } ?: return entry
        return statRemotePath(tabId, target, followLink = false)?.copy(name = entry.name) ?: entry
    }

    /** Opens the file browser on [directory], replacing whatever it was showing. */
    fun showInFiles(directory: String) {
        val tabId = activeTabId.value ?: return
        // A pending initial-directory lookup would otherwise move the browser back to the shell's directory.
        fileBrowserResolverJobs.remove(tabId)?.cancel()
        _connectionTabByTab.value = _connectionTabByTab.value + (tabId to ConnectionTab.Files)
        updateFileBrowserState(tabId) { it.copy(currentPath = directory) }
        refreshFileBrowser(tabId)
    }

    suspend fun beginUpload(fileName: String) {
        val tabId = activeTabId.value ?: return
        val current = _fileBrowserStateByTab.value[tabId] ?: return
        val targetPath = current.currentPath.trimEnd('/') + "/" + fileName
        sessionRepository.sftpOpenWrite(tabId, targetPath)
    }

    suspend fun writeUploadChunk(data: ByteArray) {
        val tabId = activeTabId.value ?: return
        sessionRepository.sftpWriteChunk(tabId, data)
    }

    suspend fun finishUpload() {
        val tabId = activeTabId.value ?: return
        sessionRepository.sftpCloseWrite(tabId)
        refreshFileBrowser()
    }

    fun setUploadProgress(progress: UploadProgress?) {
        val tabId = activeTabId.value ?: return
        updateFileBrowserState(tabId) { it.copy(uploadProgress = progress) }
    }

    fun goUpDirectory() {
        val tabId = activeTabId.value ?: return
        val current = _fileBrowserStateByTab.value[tabId]?.currentPath ?: return
        val parent = current.substringBeforeLast('/', "").ifBlank { "/" }
        openPath(parent)
    }

    fun openPath(path: String) {
        val tabId = activeTabId.value ?: return
        updateFileBrowserState(tabId) { it.copy(currentPath = path) }
        refreshFileBrowser()
    }

    fun selectFileSort(sort: FileSort) {
        val tabId = activeTabId.value ?: return
        updateFileBrowserState(tabId) { it.copy(sort = sort) }
        refreshFileBrowser()
    }

    suspend fun deleteFile(tabId: String, entry: FileBrowserEntry) {
        sessionRepository.sftpDelete(tabId, entry.path, entry.type == FileEntryType.Directory)
        withContext(Dispatchers.Main) { refreshFileBrowser() }
    }

    /**
     * Streams [entry] into [output] with no size limit, publishing progress to
     * the tab's file browser state until it finishes, fails or is cancelled.
     */
    suspend fun downloadFile(
        tabId: String,
        entry: FileBrowserEntry,
        output: java.io.OutputStream,
    ): Long {
        val total = entry.sizeBytes ?: 0L
        fun report(done: Long) =
            updateFileBrowserState(tabId) {
                it.copy(
                    downloadProgress =
                        UploadProgress(
                            fileName = entry.name,
                            bytesWritten = done,
                            totalBytes = total,
                            fileIndex = 0,
                            totalFiles = 1,
                            isDownload = true,
                        )
                )
            }
        report(0)
        return try {
            sessionRepository.sftpDownload(tabId, entry.path, output, ::report)
        } finally {
            updateFileBrowserState(tabId) { it.copy(downloadProgress = null) }
        }
    }

    private fun formatMtime(epochSeconds: Long): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        return formatter.format(Date(epochSeconds * 1000L))
    }

    fun refreshTailscaleStatus() {
        _tailscaleActive.value = tailscaleStatusChecker.isActive()
    }

    fun onCanvasSizeChanged(
        cols: Int,
        rows: Int,
        cellWidth: Int,
        cellHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        sessionRepository.resize(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight)
    }

    /** A tap on the terminal: lets a shared transport hand the terminal back to this device. */
    fun onTerminalTap() {
        sessionRepository.onUserInteraction()
    }

    fun onScroll(delta: Int, x: Float, y: Float) {
        sessionRepository.scroll(delta, x, y)
    }

    fun onPrimaryMouseClick(x: Float, y: Float) {
        sendPrimaryMouseEvent(TerminalMouseAction.Press, x, y, anyButtonPressed = false, trackLastCell = false)
        sendPrimaryMouseEvent(TerminalMouseAction.Release, x, y, anyButtonPressed = false, trackLastCell = false)
    }

    fun onAppSelectionDrag(action: Int, x: Float, y: Float) {
        sendPrimaryMouseEvent(
            action = action,
            x = x,
            y = y,
            anyButtonPressed = action != TerminalMouseAction.Release,
            trackLastCell = true,
        )
    }

    private fun sendPrimaryMouseEvent(
        action: Int,
        x: Float,
        y: Float,
        anyButtonPressed: Boolean,
        trackLastCell: Boolean,
    ) {
        sessionRepository.sendMouseEvent(
            action = action,
            button = TerminalMouseButton.Left,
            mods = 0,
            x = x,
            y = y,
            anyButtonPressed = anyButtonPressed,
            trackLastCell = trackLastCell,
        )
    }

    fun onHardwareKey(key: Int, codepoint: Int, mods: Int, action: Int, charCode: Int = 0) {
        val isRelease = action == GhosttyKeyAction.Release
        if (!isRelease) {
            sessionRepository.scrollToActive()
        }
        val event = HardwareKeyEvent.from(key, codepoint, mods, action, charCode)
        sessionRepository.writeKey(
            event.key, event.codepoint, event.mods, event.action, event.utf8, event.consumedMods,
        )
    }

    fun onTextInput(text: String) {
        sessionRepository.scrollToActive()
        sessionRepository.writeText(text)
    }

    fun onSpecialKeyInput(key: TerminalSpecialKey, mods: Int) {
        sessionRepository.scrollToActive()
        sessionRepository.writeKey(key.engineKey, 0, mods, GhosttyKeyAction.Press)
        sessionRepository.writeKey(key.engineKey, 0, mods, GhosttyKeyAction.Release)
    }

    fun onPasteText(text: String) {
        if (text.isEmpty()) return
        sessionRepository.scrollToActive()
        sessionRepository.writePaste(text)
    }

    fun onFocusChanged(focused: Boolean) {
        sessionRepository.sendFocusEvent(focused)
    }

    fun onColorSchemeChanged(isDark: Boolean) {
        sessionRepository.setColorScheme(isDark)
    }

    fun onDefaultColorsChanged(
        fg: IntArray?,
        bg: IntArray?,
        cursor: IntArray?,
        palette: ByteArray?,
    ) {
        sessionRepository.setDefaultColors(fg, bg, cursor, palette)
    }

    fun onHostKeyDecision(accepted: Boolean) {
        sessionRepository.respondToHostKey(accepted)
    }

    override fun onCleared() {
        tmuxManager.dismiss()
        onScreenHidden()
    }

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(TerminalViewModel::class.java)) {
                        @Suppress("UNCHECKED_CAST")
                        return TerminalViewModel(application) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}

/** A multiplexer session on the host, as listed in the session drawer. */
data class DrawerServerSession(
    val name: String,
    /** Some client (this phone or another machine) is attached. */
    val attached: Boolean,
    val windowCount: Int? = null,
    val workingDirectory: String? = null,
    val tmuxIdentity: TmuxSessionIdentity? = null,
)

data class DrawerServerSessionsState(
    /** Tab whose host the list was read from; null when the active tab has no multiplexer. */
    val tabId: String? = null,
    val sessions: List<DrawerServerSession> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    /** Name being opened, so repeated taps do not open several tabs. */
    val opening: String? = null,
)

data class MultiplexerUiState(
    val preflightError: String? = null,
    val preflightLoading: Boolean = false,
    val preflightHostLabel: String? = null,
    val duplicateLoading: Boolean = false,
    val sessions: List<RemoteMultiplexerSession> = emptyList(),
    val sessionsLoading: Boolean = false,
    val sessionsError: String? = null,
    val sessionsSourceTabId: String? = null,
    val sessionsSourceHostId: Long? = null,
    val reconnectRecovery: Boolean = false,
)
