package top.mirv.chimeport

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import top.mirv.chimeport.data.*
import java.io.IOException

class ChimeViewModel(application: Application) : AndroidViewModel(application) {
    private val cache = Cache(application)
    private val eventStream = EventStream()
    private val liveJobs = mutableMapOf<String, Job>()
    private var foreground = false
    private val mutable = MutableStateFlow(AppState(theme = cache.theme(), backgroundLive = BackgroundLiveService.enabled(application)))
    val state: StateFlow<AppState> = mutable

    init {
        reload()
        viewModelScope.launch {
            ChangeBus.changed.collect { reload() }
        }
        if (mutable.value.servers.isNotEmpty()) refresh()
    }

    private fun reload() {
        val servers = cache.servers()
        mutable.update {
            it.copy(servers = servers, channels = cache.channels(), messages = cache.messages(),
                selectedServer = it.selectedServer?.takeIf { id -> servers.any { s -> s.id == id } },
                selectedChannel = it.selectedChannel?.takeIf { key ->
                    cache.channels().any { c -> c.serverId + "::" + c.slug == key }
                })
        }
    }

    /** Screen-visible SSE when background service is disabled; user-enabled service owns streams otherwise. */
    fun startRealtime() {
        foreground = true
        if (BackgroundLiveService.enabled(getApplication())) {
            stopOwnStreams()
            if (!BackgroundLiveService.running) {
                runCatching { BackgroundLiveService.enable(getApplication()) }.onFailure { error ->
                    mutable.update { it.copy(message = "Не удалось запустить фоновую доставку: " + describe(error)) }
                }
            }
            return
        }
        reconcileRealtime()
    }

    private fun stopOwnStreams() {
        liveJobs.values.forEach { it.cancel() }
        liveJobs.clear()
        eventStream.disconnectAll()
        mutable.update { it.copy(liveStatuses = emptyMap()) }
    }

    fun stopRealtime() {
        foreground = false
        stopOwnStreams()
    }

    fun reconnectBackground() {
        if (!BackgroundLiveService.enabled(getApplication())) {
            mutable.update { it.copy(message = "Включите фоновую доставку.") }
            return
        }
        runCatching { BackgroundLiveService.reconnect(getApplication()) }
            .onFailure { error ->
                mutable.update { it.copy(message =
                    "Не удалось переподключиться: " + describe(error)) }
            }
    }

    fun setBackgroundLive(enabled: Boolean) {
        if (enabled) {
            try {
                BackgroundLiveService.enable(getApplication())
                stopOwnStreams()
                mutable.update { it.copy(backgroundLive = true, message = null) }
            } catch (error: Exception) {
                BackgroundLiveService.disable(getApplication())
                mutable.update { it.copy(backgroundLive = false,
                    message = "Не удалось включить фоновую доставку: " + describe(error)) }
                if (foreground) reconcileRealtime()
            }
        } else {
            BackgroundLiveService.disable(getApplication())
            mutable.update { it.copy(backgroundLive = false) }
            if (foreground) reconcileRealtime()
        }
    }

    private fun setLiveStatus(id: String, status: LiveStatus) {
        if (!foreground) return
        mutable.update { state ->
            state.copy(liveStatuses = state.liveStatuses + (id to status))
        }
    }

    private fun reconcileRealtime() {
        if (!foreground) return
        if (BackgroundLiveService.enabled(getApplication())) {
            stopOwnStreams()
            if (!BackgroundLiveService.running) {
                runCatching { BackgroundLiveService.enable(getApplication()) }
            }
            return
        }
        val accounts = cache.servers()
        val ids = accounts.map { it.id }.toSet()
        liveJobs.keys.toList().filter { it !in ids }.forEach { id ->
            liveJobs.remove(id)?.cancel()
            eventStream.disconnect(id)
        }
        mutable.update { state -> state.copy(liveStatuses = state.liveStatuses.filterKeys { it in ids }) }
        accounts.forEach { account ->
            if (liveJobs[account.id]?.isActive != true) {
                liveJobs[account.id] = viewModelScope.launch { watchServer(account.id) }
            }
        }
    }

    private fun restartRealtime() {
        if (!foreground) return
        stopOwnStreams()
        startRealtime()
    }

    private suspend fun watchServer(id: String) {
        var failures = 0
        while (foreground && currentCoroutineContext().isActive) {
            val account = withContext(Dispatchers.IO) {
                cache.servers().firstOrNull { it.id == id }
            } ?: break
            if (account.token.isBlank()) {
                setLiveStatus(id, LiveStatus.LOGIN_REQUIRED)
                break
            }
            setLiveStatus(id, if (failures == 0) LiveStatus.CONNECTING else LiveStatus.RECONNECTING)
            try {
                val ready = withContext(Dispatchers.IO) { Api.ensureFresh(cache,account) }
                eventStream.listen(
                    ready,
                    onConnected = {
                        failures = 0
                        // Run one silent sync before interpreting a live event.
                        ServerSync.refresh(cache, id)
                        reload()
                        setLiveStatus(id, LiveStatus.CONNECTED)
                    },
                    onMessage = { lastId ->
                        // Await REST+SQLite before publishing the new UI state; no worker can
                        // be cancelled between showing a notification and rendering the feed.
                        val added = ServerSync.refresh(cache, id)
                        reload()
                        mutable.update { it.copy(syncError = null) }
                        added.filter { it.readAt == null }.take(12).forEach { notice ->
                            LiveNotifications.show(getApplication(), notice)
                        }
                    }
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: ApiError) {
                if (error.code == 401 || error.code == 403) {
                    setLiveStatus(id, LiveStatus.LOGIN_REQUIRED)
                    break
                }
                setLiveStatus(id, LiveStatus.RECONNECTING)
            } catch (error: Exception) {
                setLiveStatus(id, LiveStatus.RECONNECTING)
                mutable.update { it.copy(syncError = account.label + ": " + describe(error)) }
            }
            failures++
            delay((1000L shl failures.coerceAtMost(5)).coerceAtMost(30000L))
        }
    }

    fun openTab(tab: Tab) { mutable.update { it.copy(tab = tab) } }

    /** System notification clicks contain only a local connection ID and message ID. */
    fun openNotification(serverId: String, messageId: String) {
        if (cache.servers().none { it.id == serverId }) {
            mutable.update { it.copy(message = "Подключение для этого уведомления уже удалено.") }
            return
        }
        val key = serverId + ":" + messageId
        val alreadyCached = mutable.value.messages.any { it.key == key }
        mutable.update {
            it.copy(
                openNotificationKey = key, tab = Tab.INBOX,
                inboxMode = InboxMode.ALL, selectedServer = serverId, selectedChannel = null
            )
        }
        if (!alreadyCached) refresh()
    }

    fun closeNotification() {
        mutable.update { it.copy(openNotificationKey = null) }
    }

    fun configureAlert(channel: ChannelInfo, profile: AlertProfile) {
        try {
            AlertProfiles.save(getApplication(), channel.serverId, channel.slug, profile)
            mutable.update { it.copy(alertSettingsRevision = it.alertSettingsRevision + 1) }
        } catch (error: Exception) {
            mutable.update { it.copy(message = "Не удалось сохранить оповещения: " + describe(error)) }
        }
    }

    fun configureQuiet(target: QuietTarget, rule: QuietRule) {
        try {
            when (target.scope) {
                QuietScope.GLOBAL -> QuietSchedules.setGlobal(getApplication(), rule)
                QuietScope.SERVER -> QuietSchedules.setServer(getApplication(), target.serverId, rule)
                QuietScope.CHANNEL -> QuietSchedules.setChannel(
                    getApplication(), target.serverId, target.channelSlug, rule
                )
            }
            mutable.update { it.copy(quietSettingsRevision = it.quietSettingsRevision + 1) }
        } catch (error: Exception) {
            mutable.update {
                it.copy(message = "Не удалось сохранить тихие часы: " + describe(error))
            }
        }
    }
    fun selectInbox(mode: InboxMode) {
        mutable.update { it.copy(
            tab = Tab.INBOX, inboxMode = mode,
            selectedChannel = null, selectedServer = null
        ) }
    }
    fun filterServer(id: String?) {
        mutable.update { it.copy(
            selectedServer = id, selectedChannel = null,
            inboxMode = InboxMode.ALL, tab = Tab.INBOX
        ) }
    }
    fun filterChannel(channel: ChannelInfo?) {
        mutable.update {
            it.copy(
                selectedChannel = channel?.let { c -> c.serverId + "::" + c.slug },
                selectedServer = channel?.serverId,
                inboxMode = if (channel == null) InboxMode.ALL else InboxMode.CHANNEL,
                tab = Tab.INBOX
            )
        }
    }
    fun search(text: String) { mutable.update { it.copy(search = text) } }
    fun searchServer(id: String?) { mutable.update {
        it.copy(searchServer = id, searchChannel = null)
    } }
    fun searchChannel(id: String?) { mutable.update { it.copy(searchChannel = id) } }
    fun searchRead(filter: ReadFilter) { mutable.update { it.copy(searchRead = filter) } }
    fun searchPriority(value: String?) { mutable.update { it.copy(searchPriority = value) } }
    fun resetSearch() { mutable.update { it.copy(
        search = "", searchServer = null, searchChannel = null,
        searchRead = ReadFilter.ALL, searchPriority = null
    ) } }
    fun dismissMessage() { mutable.update { it.copy(message = null) } }
    fun openAdd() {
        mutable.update { it.copy(addingServer = true, probed = null, probedOrigin = "", probedKind = "chimeport", probedDelivery = "", loginError = null) }
    }
    fun cancelAdd() { mutable.update { it.copy(addingServer = false, probed = null, probedKind = "chimeport", probedDelivery = "", loginError = null) } }
    fun clearProbe() { mutable.update { it.copy(probed = null, probedKind = "chimeport", probedDelivery = "", loginError = null) } }

    fun theme(choice: ThemeChoice) {
        cache.setTheme(choice)
        mutable.update { it.copy(theme = choice) }
    }

    fun verifyServer(raw: String) {
        mutable.update { it.copy(checking = true, probed = null, probedKind = "chimeport", probedDelivery = "", loginError = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val origin = Api.normalizeOrigin(raw)
                    try {
                        val found = Api.probe(origin)
                        Triple(origin, found, Api.TrustedDiscovery("", ""))
                    } catch (_: Exception) {
                        val discovered = Api.discoverTms(origin)
                        val found = Api.probe(discovered.delivery)
                        Triple(origin, found, discovered)
                    }
                }
            }
            mutable.update { s ->
                result.fold(
                    onSuccess = { (origin, instance, discovery) -> s.copy(
                        checking = false, probed = instance, probedOrigin = origin,
                        probedKind = if (discovery.issuer.isNotEmpty()) "tms" else "chimeport",
                        probedDelivery = discovery.delivery
                    ) },
                    onFailure = { e -> s.copy(checking = false, loginError = describe(e)) }
                )
            }
        }
    }

    fun connect(username: String, password: String, label: String) {
        val current = mutable.value
        val instance = current.probed ?: return
        val origin = current.probedOrigin
        if (username.isBlank() || password.isBlank()) {
            mutable.update { it.copy(loginError = "Введите логин и пароль.") }
            return
        }
        mutable.update { it.copy(busy = true, loginError = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    // Always verify again before handing credentials to this origin.
                    val trusted = current.probedKind == "tms"
                    val delivery = if (trusted) current.probedDelivery else origin
                    if (trusted) {
                        val discovery = Api.discoverTms(origin)
                        if (discovery.delivery != delivery) throw IOException("TMS изменил адрес ChimePort.")
                    }
                    val fresh = Api.probe(delivery)
                    if (fresh.id != instance.id) throw IOException("Сервер изменил идентификатор. Проверьте адрес.")
                    val login = if (trusted) Api.loginViaTms(origin, delivery, username, password)
                                else Api.login(origin, username, password)
                    val scoped = if (trusted) InstanceInfo(Api.scopedInstanceId(fresh.id, origin), fresh.name)
                                 else fresh
                    val account = cache.upsertAccount(delivery, scoped, login,
                        label.ifBlank { origin.removePrefix("https://") }, if (trusted) origin else "")
                    ServerSync.refresh(cache, account.id)
                }
            }
            result.onSuccess {
                reload()
                mutable.update { it.copy(busy = false, addingServer = false, probed = null,
                    loginError = null, tab = Tab.INBOX, syncError = null) }
                reconcileRealtime()
            }.onFailure { e ->
                // Bad credentials must keep the login form open. A successful login with a
                // later sync error keeps the account and its local history instead.
                reload()
                val saved = cache.servers().any {
                    val expectedId = if (current.probedKind == "tms")
                        Api.scopedInstanceId(instance.id, origin) else instance.id
                    it.origin == (if (current.probedKind == "tms") current.probedDelivery else origin) &&
                        it.instanceId == expectedId && it.username == username.trim()
                }
                mutable.update {
                    it.copy(
                        busy = false,
                        addingServer = !saved,
                        loginError = if (saved) null else describe(e),
                        message = if (saved) "Сервер подключён, но синхронизация не завершилась: " + describe(e) else null,
                        tab = if (saved) Tab.SERVERS else it.tab
                    )
                }
            }
        }
    }

    fun refresh() {
        if (mutable.value.busy) return
        val accounts = cache.servers()
        if (accounts.isEmpty()) { reload(); return }
        mutable.update { it.copy(busy = true, syncError = null) }
        viewModelScope.launch {
            val errors = withContext(Dispatchers.IO) {
                accounts.mapNotNull { account ->
                    runCatching { ServerSync.refresh(cache, account.id) }.exceptionOrNull()
                        ?.let { account.label + ": " + describe(it) }
                }
            }
            reload()
            mutable.update { it.copy(busy = false, syncError = errors.takeIf { e -> e.isNotEmpty() }?.joinToString("\n")) }
        }
    }

    private val changingRead = mutableSetOf<String>()

    fun markRead(notice: Notice) = setReadState(notice, true)
    fun markUnread(notice: Notice) = setReadState(notice, false)

    fun bulkReadSnapshot(): List<ReadTarget> {
        val s = mutable.value
        return cache.unreadTargets().filter {
            when (s.inboxMode) {
                InboxMode.UNREAD -> true
                InboxMode.ALL -> s.selectedServer == null || it.serverId == s.selectedServer
                InboxMode.CHANNEL -> it.serverId + "::" + it.channel == s.selectedChannel
            }
        }
    }

    fun markAllRead(snapshot: List<ReadTarget>) {
        if (snapshot.isEmpty() || mutable.value.bulkReading) return
        if (changingRead.isNotEmpty()) {
            mutable.update { it.copy(message = "Дождитесь завершения отметки отдельных уведомлений и повторите.") }
            return
        }
        mutable.update { it.copy(bulkReading = true, bulkReadDone = 0, bulkReadTotal = snapshot.size, message = null) }
        viewModelScope.launch {
            var completed = 0
            val errors = mutableListOf<String>()
            try {
                for ((serverId, targets) in snapshot.groupBy { it.serverId }) {
                    val label = targets.first().serverLabel
                    try {
                        val account = cache.servers().firstOrNull { it.id == serverId }
                            ?: throw IOException("Подключение удалено.")
                        withContext(Dispatchers.IO) {
                            if (Api.actualInstanceId(account) != account.instanceId)
                                throw IOException("Идентификатор сервера изменился.")
                        }
                        var batchSupported = true
                        for (chunk in targets.chunked(200)) {
                            val ids = chunk.map { it.id }
                            val acknowledged = mutableListOf<String>()
                            try {
                                withContext(Dispatchers.IO) {
                                    val server = Api.ensureFresh(cache, account)
                                    if (batchSupported) batchSupported = Api.readBatch(server, ids)
                                    if (batchSupported) acknowledged.addAll(ids)
                                    else for (id in ids) {
                                        currentCoroutineContext().ensureActive()
                                        try { Api.read(Api.ensureFresh(cache, account), id) }
                                        catch (e: ApiError) {
                                            if (e.code != 404 || e.serverCode != "not_found") throw e
                                        }
                                        acknowledged.add(id)
                                    }
                                }
                            } finally {
                                // Preserve acknowledged progress even if a legacy server fails mid-batch.
                                if (acknowledged.isNotEmpty()) {
                                    cache.markReadBatch(serverId, acknowledged)
                                    completed += acknowledged.size
                                    runCatching { LiveNotifications.dismissBatch(getApplication(), serverId, label, acknowledged) }
                                    reload()
                                    mutable.update { it.copy(bulkReadDone = completed) }
                                    ChangeBus.emit()
                                }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { errors.add("$label: " + describe(e)) }
                }
            } finally {
                mutable.update { it.copy(bulkReading = false, message =
                    if (errors.isEmpty()) "Отмечено прочитанными: $completed."
                    else "Отмечено $completed из ${snapshot.size}. Не удалось завершить: " + errors.joinToString("; ")) }
            }
        }
    }

    fun setReadState(notice: Notice, shouldRead: Boolean) {
        if (mutable.value.bulkReading) return
        val account = cache.servers().firstOrNull { it.id == notice.serverId } ?: return
        if (!changingRead.add(notice.key)) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (shouldRead) {
                        Api.read(Api.ensureFresh(cache,account), notice.id)
                        cache.markRead(notice.serverId, notice.id)
                    } else {
                        Api.unread(Api.ensureFresh(cache,account), notice.id)
                        cache.markUnread(notice.serverId, notice.id)
                    }
                }
                reload()
                if (shouldRead) LiveNotifications.dismiss(getApplication(), notice)
                ChangeBus.emit()
            } catch (error: Exception) {
                mutable.update { it.copy(message =
                    "Не удалось изменить статус уведомления: " + describe(error)) }
            } finally {
                changingRead.remove(notice.key)
            }
        }
    }

    fun renameServer(id: String, label: String) {
        cache.renameAccount(id, label)
        reload()
    }

    fun removeServer(id: String) {
        val account = cache.servers().firstOrNull { it.id == id }
        // Local removal always works offline; remote logout is a best-effort cleanup.
        val slugs = cache.channels().filter { it.serverId == id }.map { it.slug }
        cache.deleteAccount(id)
        AlertProfiles.forgetServer(getApplication(), id, slugs)
        QuietSchedules.forgetServer(getApplication(), id, slugs)
        ConnectionDiagnostics.forget(getApplication(), id)
        LiveNotifications.forgetServer(getApplication(), id)
        reload()
        ChangeBus.emit()
        reconcileRealtime()
        mutable.update { it.copy(message = "Подключение удалено с этого устройства.") }
        if (account != null) viewModelScope.launch(Dispatchers.IO) {
            runCatching { Api.logout(account) }
        }
    }

    fun relogin(id: String, password: String) {
        val account = cache.servers().firstOrNull { it.id == id } ?: return
        mutable.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (Api.actualInstanceId(account) != account.instanceId) {
                        throw IOException("Это другой сервер. Удалите подключение и добавьте новый адрес.")
                    }
                    if (account.providerOrigin.isNotEmpty() && Api.discoverTms(account.providerOrigin).delivery != account.origin)
                        throw IOException("Сервер TMS изменил адрес ChimePort.")
                    val session = if (account.providerOrigin.isNotEmpty())
                        Api.loginViaTms(account.providerOrigin, account.origin, account.username, password)
                        else Api.login(account.origin, account.username, password)
                    if (session.userId != account.userId) throw IOException("Это другая учётная запись.")
                    val updated = cache.upsertAccount(account.origin, InstanceInfo(account.instanceId, "ChimePort"),
                        session, account.label, account.providerOrigin)
                    ServerSync.refresh(cache, updated.id)
                }
            }
            reload()
            if (result.isSuccess) restartRealtime()
            mutable.update {
                it.copy(busy = false, message = result.fold(
                    { "Подключение «" + account.label + "» восстановлено." },
                    { e -> "Повторный вход не удался: " + describe(e) }
                ))
            }
        }
    }

    companion object {
        private fun describe(e: Throwable): String =
            e.message?.takeIf { it.isNotBlank() } ?: "Не удалось выполнить запрос."
    }
}
