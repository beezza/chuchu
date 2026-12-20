package com.jossephus.chuchu.service.terminal

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import com.jossephus.chuchu.data.db.AppDatabase
import com.jossephus.chuchu.data.repository.HostRepository
import com.jossephus.chuchu.data.repository.SettingsRepository
import com.jossephus.chuchu.model.AuthMethod
import com.jossephus.chuchu.model.LocalEnvironment
import com.jossephus.chuchu.model.MultiplexerType
import com.jossephus.chuchu.model.Transport
import com.jossephus.chuchu.plugin.PluginManager
import com.jossephus.chuchu.plugin.api.BrowserGroup
import com.jossephus.chuchu.plugin.api.HostBrowserState
import com.jossephus.chuchu.plugin.api.ProgramState
import com.jossephus.chuchu.plugin.api.ProgramStatus
import com.jossephus.chuchu.plugin.api.RemoteMultiplexerSession
import com.jossephus.chuchu.service.multiplexer.TmuxSessionIdentity
import com.jossephus.chuchu.service.multiplexer.TmuxSessionInfo
import com.jossephus.chuchu.service.multiplexer.TmuxSessionService
import kotlinx.coroutines.withTimeout
import com.jossephus.chuchu.service.forward.LinkForwardManager
import com.jossephus.chuchu.service.forward.LocalLinkTarget
import com.jossephus.chuchu.service.forward.SshForwardTransport
import com.jossephus.chuchu.service.linux.LinuxEnvironment
import com.jossephus.chuchu.service.ssh.HostKeyCheck
import com.jossephus.chuchu.service.ssh.HostKeyStore
import com.jossephus.chuchu.service.ssh.NativeSshService
import kotlinx.coroutines.withContext
import com.jossephus.chuchu.service.ssh.TailscaleStatusChecker
import com.jossephus.chuchu.service.tailnet.TailnetManager
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** A tapped loopback link that must be reached through the tab's SSH server. */
class ForwardableLink(val target: LocalLinkTarget, internal val spec: TabSpec) {
    val hostLabel: String
        get() = spec.tabLabel
}

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionRepository private constructor(application: Application) {
    private sealed interface PreflightAttempt<out T> {
        data class Completed<T>(val value: T) : PreflightAttempt<T>

        data class HostKeyVerificationRequired(
            val verification: PreflightHostKeyVerification,
        ) : PreflightAttempt<Nothing>
    }

    private data class PreflightHostKeyVerification(
        val prompt: HostKeyPrompt,
        val keyBytes: ByteArray,
    )

    private val appContext = application.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val hostKeyStore =
        HostKeyStore(appContext.getSharedPreferences(HostKeyStore.PREFS_NAME, Application.MODE_PRIVATE))
    private val tailscaleStatusChecker = TailscaleStatusChecker(appContext)
    private val clipboard = appContext.getSystemService(ClipboardManager::class.java)
    private val settingsRepository = SettingsRepository.getInstance(appContext)
    private val tailnet = TailnetManager.getInstance(appContext)
    private val plugins = PluginManager.getInstance(appContext)
    private val hostRepository = HostRepository(AppDatabase.getInstance(appContext).hostProfileDao())
    private val portForwards =
        PortForwardManager(
            scope = scope,
            hostKeyStore = hostKeyStore,
            loadForwards = { hostId -> hostRepository.getById(hostId)?.portForwards.orEmpty() },
            newService = { NativeSshService(hostKeyPolicy = it, dialer = tailnet.network) },
        )
    val portForwardStatus: StateFlow<Map<Long, PortForwardStatus>> = portForwards.status
    /** On-demand tunnels for tapped localhost links; separate from the saved per-server forwards. */
    private val linkForwards = LinkForwardManager()

    private fun publishTerminalClipboard(tabId: String, text: String) {
        if (!canPublishTerminalClipboard(tabId)) return
        clipboard?.setPrimaryClip(ClipData.newPlainText("terminal clipboard", text))
    }

    private fun canPublishTerminalClipboard(tabId: String): Boolean {
        if (!settingsRepository.remoteClipboardWriteEnabled.value) return false
        return attachedClients > 0 && _activeTabId.value == tabId
    }

    private val _tabs = MutableStateFlow<List<TabSession>>(emptyList())
    val tabs: StateFlow<List<TabSession>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    /**
     * The progress the session notification shows: the active tab's report, else the first
     * other tab that has one.
     */
    val notificationProgress: StateFlow<TabProgress?> =
        combine(_tabs, _activeTabId) { tabs, id -> tabs.sortedByDescending { it.id == id } }
            .flatMapLatest { tabs ->
                if (tabs.isEmpty()) {
                    flowOf(null)
                } else {
                    combine(
                        tabs.map { tab ->
                            tab.sessionState
                                .map { it.progress }
                                .distinctUntilChanged()
                                .map { progress -> progress?.let { TabProgress(tab.notificationTitle(), it) } }
                        },
                    ) { reports -> reports.firstNotNullOfOrNull { it } }
                }
            }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, null)

    private val _tabToShow = MutableStateFlow<TabSession?>(null)
    val tabToShow: StateFlow<TabSession?> = _tabToShow.asStateFlow()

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
    @Volatile private var preflightHostKeyDecision: CompletableDeferred<Boolean>? = null
    @Volatile private var preflightGeneration = 0L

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
                    combine(tabs.map { tab -> tab.statusUpdates().map { status -> tab to status } }) {
                        it.toList()
                    }
                }
            }
            .map { pairs ->
                pairs
                    .asSequence()
                    .filter { (_, status) -> status.isAlive() }
                    .mapNotNull { (tab, _) -> tab.spec.hostId }
                    .toSet()
            }
            .stateIn(scope, SharingStarted.Eagerly, emptySet())

    // Read from the session dispatcher while attach/detach happen on the main thread; volatile keeps
    // a detached count from looking attached and building snapshots nobody asked for.
    @Volatile private var attachedClients = 0
    private var foregroundServiceRunning = false
    private var foregroundNotificationLabel: String? = null
    private var browserWatch: Pair<Long, Job>? = null
    private var mirroredGroup: MirrorKey? = null
    private val programStatusNotifier = ProgramStatusNotifier(appContext)
    private val alertNotifier = TerminalAlertNotifier(appContext)
    private val screenWaker = ScreenWaker(appContext)
    private val alertPacing = mutableMapOf<String, AlertPacing>()
    /**
     * The last notification each tab sent while hidden. Showing the tab clears the system
     * notification (for example when it woke the screen with the app still in front), so the
     * terminal screen shows this instead.
     */
    private val unseenAlerts = mutableMapOf<String, TerminalAlert.Notification>()
    private val programStates = mutableMapOf<String, Pair<String, ProgramState>?>()
    private var visible = false

    private val forwardingSpecs: Flow<Map<Long, TabSpec>> =
        _tabs
            .flatMapLatest { tabs ->
                if (tabs.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(tabs.map { tab -> tab.statusUpdates().map { status -> tab to status } }) {
                        it.toList()
                    }
                }
            }
            .map(::forwardingSpecsFor)

    init {
        scope.launch { activeTab.collect(::followBrowserGroup) }
        scope.launch { _activeTabId.collect { id -> id?.let(::cancelTabNotifications) } }
        scope.launch {
            _tabs
                .flatMapLatest { tabs ->
                    val open = tabs.map { it.id }.toSet()
                    (alertPacing.keys - open).forEach { id ->
                        alertPacing.remove(id)
                        alertNotifier.cancel(id)
                    }
                    unseenAlerts.keys.retainAll(open)
                    tabs.map { tab -> tab.engine.alerts.map { alert -> tab to alert } }.merge()
                }
                .collect { (tab, alert) -> notifyAlert(tab, alert) }
        }
        scope.launch {
            // A local shell that exits cleanly closes its tab, as in Termux.
            _tabs
                .flatMapLatest { tabs -> tabs.map { tab -> tab.engine.closeRequests.map { tab.id } }.merge() }
                .collect(::closeTab)
        }
        scope.launch {
            _tabs
                .flatMapLatest { tabs ->
                    if (tabs.isEmpty()) {
                        flowOf(emptyList())
                    } else {
                        combine(tabs.map { tab -> tab.programStatusUpdates().map { status -> tab to status } }) {
                            it.toList()
                        }
                    }
                }
                .collect(::notifyProgramStatus)
        }
        scope.launch {
            forwardingSpecs
                .distinctUntilChanged { old, new -> old.keys == new.keys }
                .collect { portForwards.sync(it) }
        }
        scope.launch {
        combine(_tabs, _activeTabId) { tabs, _ -> tabs }
            .flatMapLatest { tabs ->
                if (tabs.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(tabs.map { tab -> tab.statusUpdates() }) { it.toList() }
                }
            }
            .collect { statuses ->
                val anyAlive = statuses.any { it.isAlive() }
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
        _activeTabId.value?.let(::cancelTabNotifications)
        // Frames are dropped while nothing watches, so the screen needs one now.
        activeTab.value?.engine?.repaintNow()
    }

    fun setVisible(isVisible: Boolean) {
        visible = isVisible
        if (isVisible && attachedClients > 0) _activeTabId.value?.let(::cancelTabNotifications)
    }

    fun showTab(id: String) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        selectTab(id)
        _tabToShow.value = tab
    }

    fun tabShown() {
        _tabToShow.value = null
    }

    fun detachClient() {
        attachedClients = (attachedClients - 1).coerceAtLeast(0)
    }

    // Session state changes on every frame of terminal output; these watchers only
    // care whether a tab is alive, so follow its status alone.
    private fun TabSession.statusUpdates(): Flow<SessionStatus> = sessionState.map { it.status }.distinctUntilChanged()

    private fun TabSession.programStatusUpdates(): Flow<ProgramStatus?> =
        programStatus.distinctUntilChanged { old, new -> old?.identity() == new?.identity() }

    private fun ProgramStatus.identity(): Pair<String, ProgramState> = id to state

    private fun notifyProgramStatus(tabs: List<Pair<TabSession, ProgramStatus?>>) {
        val open = tabs.map { it.first.id }.toSet()
        (programStates.keys - open).forEach { id ->
            programStates.remove(id)
            programStatusNotifier.cancel(id)
        }
        for ((tab, status) in tabs) {
            val previous = programStates.put(tab.id, status?.identity())
            if (status?.identity() == previous) continue
            if (status == null || status.state == ProgramState.Working || status.state == ProgramState.Idle) {
                programStatusNotifier.cancel(tab.id)
                continue
            }
            if (visible && attachedClients > 0 && _activeTabId.value == tab.id) continue
            programStatusNotifier.notify(tab.id, tab.notificationTitle(), status)
            wakeScreenForNotification()
        }
    }

    /** Hands the terminal screen the notification [tabId] sent while it was not on screen. */
    fun takeUnseenAlert(tabId: String): TerminalAlert.Notification? = unseenAlerts.remove(tabId)

    private fun wakeScreenForNotification() {
        if (settingsRepository.wakeScreenForAlerts.value) screenWaker.wakeIfOff()
    }

    private fun cancelTabNotifications(tabId: String) {
        programStatusNotifier.cancel(tabId)
        alertNotifier.cancel(tabId)
    }

    /** The tab on screen shows its own alerts; only the others reach the notification shade. */
    private fun notifyAlert(tab: TabSession, alert: TerminalAlert) {
        if (!settingsRepository.terminalAlertNotifications.value) return
        if (visible && attachedClients > 0 && _activeTabId.value == tab.id) return
        val pacing = alertPacing.getOrPut(tab.id, ::AlertPacing)
        if (!pacing.allow(alert, SystemClock.elapsedRealtime())) return
        alertNotifier.notify(tab.id, tab.notificationTitle(), alert)
        if (alert is TerminalAlert.Notification) unseenAlerts[tab.id] = alert
        wakeScreenForNotification()
    }

    private fun TabSession.notificationTitle(): String {
        val host = spec.tabLabel
        val pane = titleOverride.value?.takeIf { it.isNotBlank() && it != host } ?: return host
        return "$pane · $host"
    }

    private fun SessionStatus.isAlive(): Boolean =
        this == SessionStatus.Connecting || this == SessionStatus.Connected || this == SessionStatus.Reconnecting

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
                multiplexer = spec.multiplexer ?: MultiplexerType.Default,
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

    fun recordTmuxSessions(spec: TabSpec, sessions: List<TmuxSessionInfo>) {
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
        session: TmuxSessionInfo,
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

    private suspend fun <T> withPreflightEngine(block: suspend (TerminalSessionEngine) -> T): T {
        val generation = preflightGeneration
        return preflightMutex.withLock { runPreflightWithHostKeyRetries(generation, block) }
    }

    private suspend fun <T> runPreflightWithHostKeyRetries(
        generation: Long,
        block: suspend (TerminalSessionEngine) -> T,
    ): T {
        while (true) {
            when (val attempt = runPreflightAttempt(block)) {
                is PreflightAttempt.Completed -> return attempt.value
                is PreflightAttempt.HostKeyVerificationRequired -> {
                    if (!awaitPreflightHostKeyDecision(generation, attempt.verification)) {
                        throw IllegalStateException("Host key rejected")
                    }
                    ensurePreflightCurrent(generation)
                    val prompt = attempt.verification.prompt
                    hostKeyStore.saveKey(
                        prompt.host,
                        prompt.port,
                        prompt.algorithm,
                        attempt.verification.keyBytes,
                    )
                }
            }
        }
    }

    private fun ensurePreflightCurrent(generation: Long) {
        check(preflightGeneration == generation) { "Disconnected while preparing the connection" }
    }

    private suspend fun <T> runPreflightAttempt(
        block: suspend (TerminalSessionEngine) -> T,
    ): PreflightAttempt<T> {
        var verification: PreflightHostKeyVerification? = null
        val engine =
            TerminalSessionEngine(
                {},
                scope,
                newLocalShellService(),
                hostKeyStore,
                tailscaleStatusChecker,
                plugins.multiplexers,
                plugins.transports,
                tailnet.network,
                ensureRemoteTerminfo = { settingsRepository.installTerminfoOnServers.value },
                onHostKeyVerificationRequired = { prompt, keyBytes ->
                    verification = PreflightHostKeyVerification(prompt, keyBytes)
                },
                // Nothing renders a probe: listing sessions only needs the command output.
                hasAttachedClient = { false },
            )
        preflightEngine = engine
        return try {
            PreflightAttempt.Completed(block(engine))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            verification?.let { PreflightAttempt.HostKeyVerificationRequired(it) } ?: throw error
        } finally {
            // A preflight key check must not retain a live libssh2 session while the
            // user is deciding whether to trust the key.
            if (preflightEngine === engine) {
                preflightEngine = null
            }
            engine.dispose()
        }
    }

    private suspend fun awaitPreflightHostKeyDecision(
        generation: Long,
        verification: PreflightHostKeyVerification,
    ): Boolean {
        val decision = CompletableDeferred<Boolean>()
        preflightHostKeyDecision = decision
        return try {
            ensurePreflightCurrent(generation)
            _preflightHostKeyPrompt.value = verification.prompt
            decision.await()
        } finally {
            if (preflightHostKeyDecision === decision) {
                preflightHostKeyDecision = null
            }
            _preflightHostKeyPrompt.value = null
        }
    }

    fun openTab(spec: TabSpec, select: Boolean = true, connect: Boolean = true): TabSession {
        val id = UUID.randomUUID().toString()
        val engine =
            TerminalSessionEngine(
                { text -> publishTerminalClipboard(id, text) },
                scope,
                newLocalShellService(spec.localEnvironment),
                hostKeyStore,
                tailscaleStatusChecker,
                plugins.multiplexers,
                plugins.transports,
                tailnet.network,
                hasAttachedClient = { attachedClients > 0 },
                ensureRemoteTerminfo = { settingsRepository.installTerminfoOnServers.value },
            )
        val tab = TabSession(id, spec, engine)
        _tabs.value = _tabs.value + tab
        if (select) {
            activate(_activeTabId.value, next = tab)
            _activeTabId.value = id
        }
        if (connect) reconnectTab(tab)
        return tab
    }

    fun selectTab(id: String) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        if (_activeTabId.value == id) return
        activate(_activeTabId.value, next = tab)
        _activeTabId.value = id
        tab.engine.repaintNow()
        reconnectIfReleased(tab)
    }

    private fun reconnectIfReleased(tab: TabSession) {
        if (tab.connectsOnlyWhileActive() && tab.sessionState.value.status == SessionStatus.Disconnected) {
            reconnectTab(tab)
        }
    }

    fun leaveHost(hostId: Long) {
        val tabs = tabsForHost(hostId)
        if (tabs.none { it.followsBrowserGroup() }) return
        closeTabs(tabs.mapTo(HashSet()) { it.id })
    }

    fun duplicateSpec(tab: TabSession): TabSpec {
        val provider = plugins.transports[tab.spec.transportId] ?: return tab.spec
        val target = provider.duplicateTarget(tab.engine.attachedTarget.value)
        return tab.spec.copy(transportTarget = target?.let { TransportTarget(it, creates = true) })
    }

    private fun arrangeHostTabs(hostId: Long, orderedIds: List<String>) {
        val current = _tabs.value
        val rank = orderedIds.withIndex().associate { it.value to it.index }
        val hostTabs = current.filter { it.spec.hostId == hostId }.sortedBy { rank[it.id] ?: Int.MAX_VALUE }
        if (hostTabs.map { it.id } == current.filter { it.spec.hostId == hostId }.map { it.id }) return
        val queue = ArrayDeque(hostTabs)
        _tabs.value = current.map { if (it.spec.hostId == hostId) queue.removeFirst() else it }
    }

    /**
     * Makes [next] the tab on screen. For transports that connect only while active,
     * the tabs on either side of it stay connected too, like the official Rex client,
     * so swiping to a neighbour shows it at once; tabs further away are released.
     * Only the active tab claims its terminal (see TransportConnection.setActive).
     */
    private fun activate(previousId: String?, next: TabSession) {
        _tabs.value.firstOrNull { it.id == previousId && it !== next }?.engine?.setActive(false)
        next.fitCanvas()
        next.engine.setActive(true)
        warmNeighbours(next)
    }

    private fun warmNeighbours(next: TabSession) {
        if (!next.connectsOnlyWhileActive()) return
        val hostTabs = tabsForHost(next.spec.hostId).filter { it.connectsOnlyWhileActive() }
        val index = hostTabs.indexOf(next)
        val warm = hostTabs.subList(maxOf(0, index - WARM_NEIGHBOURS), minOf(hostTabs.size, index + WARM_NEIGHBOURS + 1)).toSet()
        for (tab in hostTabs) {
            when {
                tab === next -> Unit
                tab in warm ->
                    if (tab.sessionState.value.status == SessionStatus.Disconnected) {
                        tab.fitCanvas()
                        reconnectIfReleased(tab)
                    }
                // A tab without a target would reopen a different pane, so it is never released.
                tab.target != null && tab.sessionState.value.status != SessionStatus.Disconnected -> tab.engine.disconnect()
            }
        }
    }

    private fun TabSession.connectsOnlyWhileActive(): Boolean =
        plugins.transports[spec.transportId]?.behavior?.activeTabOnly == true

    private fun TabSession.followsBrowserGroup(): Boolean =
        plugins.transports[spec.transportId]?.behavior?.tabsFollowBrowserGroup == true

    private fun followBrowserGroup(tab: TabSession?) {
        val hostId = tab?.spec?.hostId ?: return
        if (!tab.followsBrowserGroup()) return
        val factory = plugins.transports[tab.spec.transportId]?.hostBrowser ?: return
        if (browserWatch?.first == hostId && browserWatch?.second?.isActive == true) return
        browserWatch?.second?.cancel()
        val job =
            scope.launch {
                val browser = runCatching { factory.open(tab.spec.host) }.getOrNull() ?: return@launch
                try {
                    launch { runCatching { browser.start() } }
                    val watcher = coroutineContext[Job]
                    launch {
                        _tabs.first { tabs -> tabs.none { it.spec.hostId == hostId } }
                        watcher?.cancel()
                    }
                    val activeTarget =
                        activeTab.flatMapLatest { active ->
                            if (active?.spec?.hostId == hostId) active.engine.attachedTarget else flowOf(null)
                        }
                    combine(browser.state, activeTarget) { state, target -> state to target }
                        .collect { (state, target) ->
                            if (state !is HostBrowserState.Ready || target == null) return@collect
                            state.groups.firstOrNull { group -> group.items.any { it.target == target } }
                                ?.let { mirrorBrowserGroup(hostId, it) }
                        }
                } finally {
                    browser.close()
                }
            }
        browserWatch = hostId to job
    }

    private fun mirrorBrowserGroup(hostId: Long, group: BrowserGroup) {
        val hostTabs = tabsForHost(hostId)
        if (mirroredGroup == mirrorKey(hostId, group, hostTabs)) {
            val byTarget = hostTabs.associateBy { it.target }
            for (item in group.items) {
                val tab = byTarget[item.target] ?: continue
                tab.titleOverride.value = item.title
                tab.showHostStatus(item.status)
            }
            return
        }
        val template = hostTabs.firstOrNull()?.spec ?: return
        val activeId = _activeTabId.value
        val itemTargets = group.items.mapTo(HashSet()) { it.target }
        closeTabs(
            hostTabs
                .filter { tab -> tab.id != activeId && tab.target.let { it != null && it !in itemTargets } }
                .mapTo(HashSet()) { it.id },
        )
        val opening =
            hostTabs.any { tab ->
                tab.target == null &&
                    tab.sessionState.value.status.let { it == SessionStatus.Connecting || it == SessionStatus.Reconnecting }
            }
        val byTarget = hostTabs.filter { it.target != null }.associateBy { it.target }
        val ordered =
            group.items.mapNotNull { item ->
                val tab =
                    byTarget[item.target]
                        ?: if (opening) {
                            null
                        } else {
                            openTab(template.copy(transportTarget = TransportTarget(item.target)), select = false, connect = false)
                        }
                tab?.titleOverride?.value = item.title
                tab?.showHostStatus(item.status)
                tab
            }
        arrangeHostTabs(hostId, ordered.map { it.id })
        // The mirrored tabs appear after the opened one, so its neighbours exist only now.
        activeTab.value?.takeIf { it.spec.hostId == hostId }?.let(::warmNeighbours)
        mirroredGroup = mirrorKey(hostId, group, tabsForHost(hostId))
    }

    private fun mirrorKey(hostId: Long, group: BrowserGroup, hostTabs: List<TabSession>): MirrorKey =
        MirrorKey(hostId, group.items.map { it.target }, hostTabs.map { it.target })

    private data class MirrorKey(val hostId: Long, val itemTargets: List<String>, val tabTargets: List<String?>)

    fun closeTab(id: String) = closeTabs(setOf(id))

    private fun closeTabs(ids: Set<String>) {
        val closing = _tabs.value.filter { it.id in ids }
        if (closing.isEmpty()) return
        val remaining = _tabs.value.filterNot { it.id in ids }
        _tabs.value = remaining
        val active = closing.firstOrNull { it.id == _activeTabId.value }
        if (active != null) {
            val next = remaining.firstOrNull { it.spec.hostId == active.spec.hostId } ?: remaining.firstOrNull()
            next?.let { activate(previousId = null, next = it) }
            _activeTabId.value = next?.id
            next?.let(::reconnectIfReleased)
        }
        closing.forEach { it.engine.dispose() }
        // Link tunnels ride their own SSH connection; drop it once no tab uses that endpoint.
        closing.map { it.spec.forwardEndpoint() }.toSet()
            .filter { endpoint -> remaining.none { it.spec.forwardEndpoint() == endpoint } }
            .forEach(linkForwards::stopEndpoint)
    }

    /**
     * Returns how to reach [url] when it points at the remote machine's own
     * loopback (a dev server's `http://localhost:3000`), or null when the URL
     * should open as-is. Local shell tabs run on the phone, so their loopback
     * links already work.
     */
    fun forwardableLink(url: String): ForwardableLink? {
        val tab = activeTab.value ?: return null
        // Local shell links already reach the phone's loopback; plugin transports have no SSH to tunnel through.
        if (!tab.spec.transport.supportsSftp) return null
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
                    linkForwards.ensure(spec.forwardEndpoint(), link.target) {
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
                dialer = tailnet.network,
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
                jumpHost = spec.jumpHost,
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
        val type = tab.spec.multiplexer ?: MultiplexerType.Default
        plugins.multiplexers[type.id] ?: return false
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
            jumpHost = spec.jumpHost,
            transportId = spec.transportId,
            transportTarget = spec.transportTarget?.value,
            tmuxSessionIdentity = spec.tmuxSessionIdentity,
        )
    }

    fun disconnect() {
        preflightGeneration += 1
        preflightHostKeyDecision?.cancel()
        preflightHostKeyDecision = null
        preflightEngine?.dispose()
        preflightEngine = null
        _preflightHostKeyPrompt.value = null
        val tabs = _tabs.value
        _tabs.value = emptyList()
        _activeTabId.value = null
        tabs.forEach { it.engine.dispose() }
        linkForwards.stopAll()
    }

    private fun activeEngine(): TerminalSessionEngine? = activeTab.value?.engine

    private fun sessionKeyFor(tab: TabSession): String =
        if (tab.spec.transport == Transport.LocalShell) {
            "local-shell:${tab.id}"
        } else {
            tab.spec.sessionKey
        }

    private fun newLocalShellService(
        environment: LocalEnvironment = LocalEnvironment.Android,
    ): NativeLocalShellService =
        when (environment) {
            LocalEnvironment.Android -> NativeLocalShellService(appContext.filesDir, appContext.cacheDir)
            LocalEnvironment.Linux ->
                NativeLocalShellService(launch = LinuxEnvironment.getInstance(appContext)::shellLaunch)
        }

    private fun activeSftpEngine(): TerminalSessionEngine? =
        activeTab.value?.takeIf { it.spec.transport.supportsSftp }?.engine

    private fun sftpTab(tabId: String): TabSession? =
        _tabs.value.firstOrNull { it.id == tabId && it.spec.transport.supportsSftp }

    private fun sftpEngineForTab(tabId: String): TerminalSessionEngine? = sftpTab(tabId)?.engine

    private suspend fun <T> withSftpSession(
        tabId: String,
        operation: suspend (TerminalSessionEngine) -> T,
    ): T? {
        val tab = sftpTab(tabId) ?: return null
        awaitSessionReady(tab)
        return try {
            operation(tab.engine)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (!awaitReconnectAfterFailure(tab)) throw err
            operation(tab.engine)
        }
    }

    private suspend fun awaitSessionReady(tab: TabSession) {
        val settled =
            withTimeoutOrNull(SFTP_RECONNECT_TIMEOUT_MS) {
                tab.sessionState.first {
                    it.status != SessionStatus.Connecting && it.status != SessionStatus.Reconnecting
                }
            } ?: throw IllegalStateException("Timed out waiting for the session to reconnect")
        if (settled.status != SessionStatus.Connected) {
            throw IllegalStateException(
                settled.error?.let { "Session is not connected: $it" } ?: "Session is not connected"
            )
        }
    }

    private suspend fun awaitReconnectAfterFailure(tab: TabSession): Boolean {
        withTimeoutOrNull(SFTP_DROP_DETECTION_MS) {
            tab.sessionState.first { it.status != SessionStatus.Connected }
        } ?: return false
        awaitSessionReady(tab)
        return true
    }

    fun resize(
        cols: Int,
        rows: Int,
        cellWidth: Int,
        cellHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        canvasSize = CanvasSize(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight)
        activeEngine()?.resize(cols, rows, cellWidth, cellHeight, screenWidth, screenHeight)
    }

    private data class CanvasSize(
        val cols: Int,
        val rows: Int,
        val cellWidth: Int,
        val cellHeight: Int,
        val screenWidth: Int,
        val screenHeight: Int,
    )

    // The canvas is shared by all tabs and only reports a change, so a tab that was
    // never on screen (a preloaded neighbour) gets the size from here.
    @Volatile private var canvasSize: CanvasSize? = null

    private fun TabSession.fitCanvas() {
        val size = canvasSize ?: return
        engine.resize(size.cols, size.rows, size.cellWidth, size.cellHeight, size.screenWidth, size.screenHeight)
    }

    fun scroll(delta: Int, x: Float, y: Float) {
        activeEngine()?.scroll(delta, x, y)
    }

    fun onUserInteraction() {
        activeEngine()?.onUserInteraction()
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
        preflightHostKeyDecision?.let { decision ->
            decision.complete(accepted)
            return
        }
        activeEngine()?.respondToHostKey(accepted)
    }

    suspend fun sftpListDirectory(path: String): List<String> =
        activeSftpEngine()?.sftpListDirectory(path) ?: emptyList()

    suspend fun sftpListDirectory(tabId: String, path: String): List<String> =
        withSftpSession(tabId) { it.sftpListDirectory(path) } ?: emptyList()

    suspend fun sftpRealpath(path: String): String = activeSftpEngine()?.sftpRealpath(path) ?: "/"

    suspend fun sftpRealpath(tabId: String, path: String): String =
        withSftpSession(tabId) { it.sftpRealpath(path) } ?: "/"

    suspend fun sftpOpenWrite(path: String) {
        activeSftpEngine()?.sftpOpenWrite(path)
    }

    suspend fun sftpOpenWrite(tabId: String, path: String) {
        withSftpSession(tabId) { it.sftpOpenWrite(path) }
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
        // Opening waits out a reconnect and retries once after a drop, like other SFTP calls.
        // A drop mid-stream fails the download; the caller discards the partial file.
        val engine =
            withSftpSession(tabId) { engine -> engine.also { it.sftpOpenRead(path) } }
                ?: throw IllegalStateException("Connection closed")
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
        withSftpSession(tabId) { it.sftpReadFile(path, maxBytes) } ?: ByteArray(0)

    suspend fun sftpDelete(tabId: String, path: String, isDirectory: Boolean) {
        withSftpSession(tabId) { it.sftpDelete(path, isDirectory) }
    }

    companion object {
        private const val SFTP_RECONNECT_TIMEOUT_MS = 20_000L
        // Tabs kept connected on each side of the active one for active-only transports.
        private const val WARM_NEIGHBOURS = 1
        private const val SFTP_DROP_DETECTION_MS = 1_000L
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

internal fun forwardingSpecsFor(tabs: List<Pair<TabSession, SessionStatus>>): Map<Long, TabSpec> =
    tabs
        .asSequence()
        .filter { (tab, status) ->
            tab.spec.transport != Transport.LocalShell &&
                (status == SessionStatus.Connected || status == SessionStatus.Reconnecting)
        }
        .mapNotNull { (tab, _) -> tab.spec.hostId?.let { it to tab.spec } }
        .toMap()
