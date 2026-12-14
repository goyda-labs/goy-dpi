package com.freeroot.zapret.ui.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.repository.AmneziaWgRepository
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.AppThemeMode
import com.freeroot.zapret.data.parser.AmneziaWgConfigParser
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.update.AppUpdates
import com.freeroot.zapret.data.update.AppUpdateState
import com.freeroot.zapret.data.update.ReleaseApk
import com.freeroot.zapret.data.update.UpdateException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import com.freeroot.zapret.engine.dpi.SmartDnsTester
import com.freeroot.zapret.engine.dpi.DnsResolverTestResult
import com.freeroot.zapret.engine.dpi.DpiStrategy
import com.freeroot.zapret.engine.dpi.NativeByeDpi
import com.freeroot.zapret.engine.dpi.StrategyAutoSelectorState
import kotlinx.coroutines.withContext
import com.freeroot.zapret.engine.tg.TgRelayAutoSelector
import com.freeroot.zapret.engine.tg.TgRelayInfo
import com.freeroot.zapret.engine.vpn.WarpGenerationState
import com.freeroot.zapret.engine.vpn.WarpGenerator
import com.freeroot.zapret.engine.vpn.WarpBackend
import com.freeroot.zapret.engine.vpn.WarpGenerationResult
import com.freeroot.zapret.service.ZapretVpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class SettingsViewModel(
    private val appConfigRepository: AppConfigRepository,
    private val amneziaWgRepository: AmneziaWgRepository
) : ViewModel() {

    private val warpGenerator = WarpGenerator()
    private var autoSetupJob: Job? = null
    private val _autoSetupStatus = MutableStateFlow("")
    val autoSetupStatus = _autoSetupStatus.asStateFlow()
    private val _autoSetupRunning = MutableStateFlow(false)
    val autoSetupRunning = _autoSetupRunning.asStateFlow()
    internal val autoSetupStages = listOf("Списки", "ByeDPI", "WARP", "DNS", "Реле Telegram")
    private val _autoSetupResults = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val autoSetupResults = _autoSetupResults.asStateFlow()
    private val _autoSetupStage = MutableStateFlow<String?>(null)
    internal val autoSetupStage = _autoSetupStage.asStateFlow()

    fun cancelAutoSetup() { autoSetupJob?.cancel() }

    fun startAutoSetup(context: Context, strategies: StrategiesViewModel, lists: RoutesAndListsViewModel,
        onlyStage: String? = null) {
        if (_autoSetupRunning.value || _warpState.value is WarpGenerationState.Generating) return
        if (onlyStage != null && onlyStage !in autoSetupStages) return
        val app = context.applicationContext
        if (ZapretVpnService.instance != null || WarpGenerator.hasActiveVpn(app) || VpnService.prepare(app) != null) {
            _autoSetupStatus.value = "Отключите активный VPN и разрешите создание нового."
            return
        }
        _autoSetupResults.value = if (onlyStage == null) emptyMap() else _autoSetupResults.value - onlyStage
        _autoSetupRunning.value = true
        autoSetupJob = viewModelScope.launch {
            suspend fun step(name: String, reason: String, run: suspend () -> Boolean) {
                if (onlyStage != null && onlyStage != name) return
                _autoSetupStage.value = name
                _autoSetupStatus.value = "Проверяю $name…"
                val result = try {
                    if (run()) "Готово" else reason
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.message ?: reason
                }
                _autoSetupResults.value = _autoSetupResults.value + (name to result)
            }
            suspend fun <T> withWarp(profile: AmneziaWgProfile, run: suspend () -> T): T = withContext(Dispatchers.IO) {
                val tunnel = WarpBackend(app)
                try {
                    tunnel.start(profile)
                    run()
                } finally {
                    tunnel.stop()
                }
            }
            suspend fun relayOverWarp(): String? {
                val manager = app.getSystemService(ConnectivityManager::class.java)
                val network = manager.activeNetwork ?: return null
                if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return null
                _autoSetupStatus.value = "Проверяю реле Telegram через WARP…"
                return TgRelayAutoSelector.selectBestRelay(TgRelayAutoSelector.benchmarkRelays(network = network))
            }
            try {
                step("Списки", "рекомендуемый набор недоступен") { lists.enableRecommendedList() }
                var selectedDpi: DpiStrategy? = if (onlyStage == "Реле Telegram") strategies.savedStrategy() else null
                step("ByeDPI", "тестовые сервисы не ответили") {
                    selectedDpi = strategies.chooseStrategy()?.strategy
                    if (selectedDpi == null) {
                        val result = strategies.autoSelectorState.value as? StrategyAutoSelectorState.Completed
                        result?.message?.let { error(it) }
                    }
                    selectedDpi != null
                }
                var selectedWarp: AmneziaWgProfile? =
                    if (onlyStage == "DNS" || onlyStage == "Реле Telegram")
                        amneziaWgRepository.getProfileByIdOneShot(WarpGenerator.AUTO_PROFILE_ID) else null
                step("WARP", "рабочий туннель не найден") {
                    val result = findWarpProfile(app, null, false) { state ->
                        if (state is WarpGenerationState.Generating) _autoSetupStatus.value = state.stepMessage
                    }
                    _warpState.value = WarpGenerationState.Success(result)
                    selectedWarp = result.profile
                    true
                }
                var relayViaWarp: String? = null
                step("DNS", if (selectedWarp == null) "нет проверенного WARP" else "нет стабильного DNS через WARP") {
                    val profile = selectedWarp ?: return@step false
                    val dns = withWarp(profile) {
                            val testedDns = SmartDnsTester().testAllResolvers(app) { tested, total ->
                                _autoSetupStatus.value = "Проверяю DNS · $tested/$total"
                            }
                                .filter { it.canApply }
                                .minWithOrNull(compareByDescending<DnsResolverTestResult> { it.smartRouteVerified }
                                    .thenBy { it.medianLatencyMs })
                            if (onlyStage == null) relayViaWarp = relayOverWarp()
                            testedDns
                    }
                    if (dns != null) appConfigRepository.setDnsServers(dns.address, "")
                    dns != null
                }
                var relayRoute: String? = null
                step("Реле Telegram", "ни одно WSS-реле не ответило") {
                    val directRelay = TgRelayAutoSelector.selectBestRelay(TgRelayAutoSelector.benchmarkRelays())
                    val dpiRelay = if (directRelay == null) selectedDpi?.let { strategy ->
                        _autoSetupStatus.value = "Проверяю реле Telegram через ByeDPI…"
                        withContext(Dispatchers.IO) {
                            val proxy = NativeByeDpi(app)
                            val port = 10809
                            try {
                                if (proxy.start(strategy, port))
                                    TgRelayAutoSelector.selectBestRelay(TgRelayAutoSelector.benchmarkRelays(socksPort = port))
                                else null
                            } finally {
                                proxy.stop()
                            }
                        }
                    } else null
                    if (directRelay == null && dpiRelay == null && onlyStage != null) {
                        relayViaWarp = selectedWarp?.let { profile -> withWarp(profile) { relayOverWarp() } }
                    }
                    val relay = directRelay ?: dpiRelay ?: relayViaWarp
                    relayRoute = when {
                        directRelay != null -> "напрямую"
                        dpiRelay != null -> "через ByeDPI"
                        relayViaWarp != null -> "через WARP"
                        else -> null
                    }
                    if (relay != null)
                        appConfigRepository.setTgWsProxyFullSettings(tgWsPort.value, tgWsMtprotoPort.value,
                            tgListenIp.value, true, relay, tgWsSecret.value, tgWsHostHeader.value)
                    relay != null
                }
                relayRoute?.let { _autoSetupResults.value = _autoSetupResults.value + ("Реле Telegram" to "Готово $it") }
                _autoSetupStatus.value = if (onlyStage == null) {
                    val completed = _autoSetupResults.value.values.count { it.startsWith("Готово") }
                    "Выполнено $completed из ${autoSetupStages.size} этапов."
                } else "$onlyStage · ${_autoSetupResults.value[onlyStage].orEmpty()}"
            } catch (_: CancellationException) {
                _autoSetupStatus.value = "Настройка остановлена."
            } finally {
                _autoSetupStage.value = null
                _autoSetupRunning.value = false
            }
        }
    }

    private val appUpdates = AppUpdates()
    private val _appUpdateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    internal val appUpdateState = _appUpdateState.asStateFlow()

    internal fun checkAppUpdate(currentVersion: String) {
        if (_appUpdateState.value is AppUpdateState.Checking ||
            _appUpdateState.value is AppUpdateState.Downloading) return
        _appUpdateState.value = AppUpdateState.Checking
        viewModelScope.launch {
            try {
                val release = appUpdates.check(currentVersion)
                _appUpdateState.value = if (release != null) AppUpdateState.Available(release)
                else AppUpdateState.UpToDate
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _appUpdateState.value = AppUpdateState.Error(
                    (e as? UpdateException)?.message ?: "Не удалось связаться с GitHub. Проверьте подключение."
                )
            }
        }
    }

    internal fun downloadAppUpdate(context: Context, release: ReleaseApk) {
        if (_appUpdateState.value is AppUpdateState.Checking ||
            _appUpdateState.value is AppUpdateState.Downloading) return
        val appContext = context.applicationContext
        _appUpdateState.value = AppUpdateState.Downloading(0)
        viewModelScope.launch {
            try {
                val file = appUpdates.download(appContext, release) {
                    _appUpdateState.value = AppUpdateState.Downloading(it)
                }
                _appUpdateState.value = AppUpdateState.Ready(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _appUpdateState.value = AppUpdateState.Error(
                    (e as? UpdateException)?.message ?: "Не удалось скачать APK. Проверьте сеть и свободное место.",
                    release
                )
            }
        }
    }


    private val _warpState = MutableStateFlow<WarpGenerationState>(WarpGenerationState.Idle)
    val warpState: StateFlow<WarpGenerationState> = _warpState.asStateFlow()

    val themeMode: StateFlow<AppThemeMode> = appConfigRepository.themeMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppThemeMode.SYSTEM)

    val autoConnectOnBoot: StateFlow<Boolean> = appConfigRepository.autoConnectOnBoot
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val backgroundServiceEnabled: StateFlow<Boolean> = appConfigRepository.backgroundServiceEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tgWsPort: StateFlow<Int> = appConfigRepository.tgWsPort
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1080)

    val tgWsMtprotoPort: StateFlow<Int> = appConfigRepository.tgWsMtprotoPort
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1088)

    val tgListenIp: StateFlow<String> = appConfigRepository.tgWsListenIp
        .stateIn(viewModelScope, SharingStarted.Eagerly, "127.0.0.1")

    val tgWsAutoSelect: StateFlow<Boolean> = appConfigRepository.tgWsAutoSelect
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tgWsSelectedRelay: StateFlow<String> = appConfigRepository.tgWsSelectedRelay
        .stateIn(viewModelScope, SharingStarted.Eagerly, "virkgj.co.uk")

    val tgWsSecret: StateFlow<String> = appConfigRepository.tgWsSecret
        .stateIn(viewModelScope, SharingStarted.Eagerly, "dd00000000000000000000000000000000")

    val tgWsTargetServer: StateFlow<String> = appConfigRepository.tgWsTargetServer
        .stateIn(viewModelScope, SharingStarted.Eagerly, "wss://virkgj.co.uk/ws")

    val tgWsHostHeader: StateFlow<String> = appConfigRepository.tgWsHostHeader
        .stateIn(viewModelScope, SharingStarted.Eagerly, "discord.com")

    val connectTimeoutMs: StateFlow<Int> = appConfigRepository.connectTimeoutMs
        .stateIn(viewModelScope, SharingStarted.Eagerly, 5000)

    val readTimeoutMs: StateFlow<Int> = appConfigRepository.readTimeoutMs
        .stateIn(viewModelScope, SharingStarted.Eagerly, 10000)

    val keepAliveSeconds: StateFlow<Int> = appConfigRepository.keepAliveSeconds
        .stateIn(viewModelScope, SharingStarted.Eagerly, 15)

    val autoReconnectOnNetworkSwitch: StateFlow<Boolean> = appConfigRepository.autoReconnectOnNetworkSwitch
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val primaryDns: StateFlow<String> = appConfigRepository.primaryDns
        .stateIn(viewModelScope, SharingStarted.Eagerly, "9.9.9.9")

    private val _isBenchmarkingRelays = MutableStateFlow(false)
    val isBenchmarkingRelays: StateFlow<Boolean> = _isBenchmarkingRelays.asStateFlow()

    private val _benchmarkProgress = MutableStateFlow(0f)
    val benchmarkProgress: StateFlow<Float> = _benchmarkProgress.asStateFlow()

    private val _benchmarkResults = MutableStateFlow<List<TgRelayInfo>>(emptyList())
    val benchmarkResults: StateFlow<List<TgRelayInfo>> = _benchmarkResults.asStateFlow()

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            appConfigRepository.setThemeMode(mode)
        }
    }

    fun setAutoConnectOnBoot(enabled: Boolean) {
        viewModelScope.launch {
            appConfigRepository.setAutoConnectOnBoot(enabled)
        }
    }

    fun setBackgroundServiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            appConfigRepository.setBackgroundServiceEnabled(enabled)
        }
    }

    fun setTgListenIp(ip: String) {
        viewModelScope.launch {
            appConfigRepository.setTgWsProxyFullSettings(
                port = tgWsPort.value,
                mtprotoPort = tgWsMtprotoPort.value,
                listenIp = ip,
                isAutoSelect = tgWsAutoSelect.value,
                selectedRelay = tgWsSelectedRelay.value,
                secret = tgWsSecret.value,
                hostHeader = tgWsHostHeader.value
            )
        }
    }

    fun setTgWsAutoSelect(enabled: Boolean) {
        viewModelScope.launch {
            appConfigRepository.setTgWsProxyFullSettings(
                port = tgWsPort.value,
                mtprotoPort = tgWsMtprotoPort.value,
                listenIp = tgListenIp.value,
                isAutoSelect = enabled,
                selectedRelay = tgWsSelectedRelay.value,
                secret = tgWsSecret.value,
                hostHeader = tgWsHostHeader.value
            )
        }
    }

    fun setSelectedRelay(relay: String) {
        viewModelScope.launch {
            appConfigRepository.setTgWsProxyFullSettings(
                port = tgWsPort.value,
                mtprotoPort = tgWsMtprotoPort.value,
                listenIp = tgListenIp.value,
                isAutoSelect = tgWsAutoSelect.value,
                selectedRelay = relay,
                secret = tgWsSecret.value,
                hostHeader = tgWsHostHeader.value
            )
        }
    }

    fun runRelayBenchmark() {
        if (_isBenchmarkingRelays.value) return
        viewModelScope.launch {
            _isBenchmarkingRelays.value = true
            _benchmarkProgress.value = 0f
            _benchmarkResults.value = emptyList()

            val results = TgRelayAutoSelector.benchmarkRelays(
                onProgress = { testedCount, totalCount, _ ->
                    _benchmarkProgress.value = testedCount.toFloat() / totalCount.toFloat()
                },
                socketProtector = { socket -> ZapretVpnService.protectSocket(socket) }
            )

            _benchmarkResults.value = results
            _isBenchmarkingRelays.value = false

            // В режиме автоподбора автоматически выставляем лучшее доступное реле
            val bestRelay = TgRelayAutoSelector.selectBestRelay(results)
            if (bestRelay != null && tgWsAutoSelect.value) {
                setSelectedRelay(bestRelay)
            }
        }
    }

    fun importWarpProfile(context: Context, uri: Uri) {
        if (_autoSetupRunning.value || _warpState.value is WarpGenerationState.Generating) return
        _warpState.value = WarpGenerationState.Generating("Импорт профиля WARP…", 0f)
        viewModelScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) {
                    val config = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        val buffer = ByteArray(65537)
                        var size = 0
                        while (size < buffer.size) {
                            val count = input.read(buffer, size, buffer.size - size)
                            if (count == -1) break
                            size += count
                        }
                        require(size < buffer.size) { "Файл WARP слишком большой" }
                        String(buffer, 0, size, Charsets.UTF_8)
                    }
                    AmneziaWgConfigParser.parseConfig(config, "WARP из файла")
                }
                require(WarpGenerator.canReuse(profile)) { "Нужен профиль WARP с маршрутом всего IPv4" }
                amneziaWgRepository.saveProfile(profile.copy(id = WarpGenerator.REGISTERED_PROFILE_ID))
                _warpState.value = WarpGenerationState.Idle
                generateWarpProfile(context, importedProfile = profile)
            } catch (e: kotlinx.coroutines.CancellationException) {
                _warpState.value = WarpGenerationState.Idle
                throw e
            } catch (e: Exception) {
                _warpState.value = WarpGenerationState.Error(e.message ?: "Не удалось импортировать профиль WARP")
            }
        }
    }

    fun generateWarpProfile(
        context: Context,
        importedProfile: AmneziaWgProfile? = null,
        registerNew: Boolean = false
    ) {
        if (_autoSetupRunning.value || _warpState.value is WarpGenerationState.Generating) return
        _warpState.value = WarpGenerationState.Generating("Подготовка WARP…", 0f)
        viewModelScope.launch {
            try {
                val genResult = findWarpProfile(context.applicationContext, importedProfile, registerNew) {
                    _warpState.value = it
                }
                _warpState.value = WarpGenerationState.Success(genResult)
                Toast.makeText(context, "WARP Профиль успешно сгенерирован (${genResult.selectedEndpoint})", Toast.LENGTH_LONG).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                _warpState.value = WarpGenerationState.Idle
                throw e
            } catch (e: Exception) {
                _warpState.value = WarpGenerationState.Error(e.message ?: "Ошибка генерации WARP")
                Toast.makeText(context, "Ошибка: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun findWarpProfile(context: Context, importedProfile: AmneziaWgProfile?, registerNew: Boolean,
        onProgress: (WarpGenerationState) -> Unit): WarpGenerationResult {
        val previous = if (registerNew) null else importedProfile
            ?: amneziaWgRepository.getProfileByIdOneShot(WarpGenerator.AUTO_PROFILE_ID)
            ?: amneziaWgRepository.getProfileByIdOneShot(WarpGenerator.REGISTERED_PROFILE_ID)
            ?: amneziaWgRepository.getAllProfiles().first().firstOrNull {
                !it.id.startsWith("warp_profile_") && WarpGenerator.canReuse(it)
            }
        val result = warpGenerator.generateWarpProfile(context, previous, amneziaWgRepository::saveProfile, onProgress)
        amneziaWgRepository.saveProfile(result.profile)
        return result
    }

    fun saveTgWsSettings(port: Int, targetServer: String, hostHeader: String) {
        viewModelScope.launch {
            appConfigRepository.setTgWsProxySettings(port, targetServer, hostHeader)
        }
    }

    fun saveTgWsProxyFullSettings(
        port: Int,
        mtprotoPort: Int,
        listenIp: String,
        isAutoSelect: Boolean,
        selectedRelay: String,
        secret: String,
        hostHeader: String = "discord.com"
    ) {
        viewModelScope.launch {
            appConfigRepository.setTgWsProxyFullSettings(
                port = port,
                mtprotoPort = mtprotoPort,
                listenIp = listenIp,
                isAutoSelect = isAutoSelect,
                selectedRelay = selectedRelay,
                secret = secret,
                hostHeader = hostHeader
            )
        }
    }

    fun saveNetworkSettings(connectTimeout: Int, readTimeout: Int, keepAlive: Int, autoReconnect: Boolean) {
        viewModelScope.launch {
            appConfigRepository.setNetworkTimeouts(connectTimeout, readTimeout, keepAlive, autoReconnect)
        }
    }

    /**
     * Экспортирует настройки приложения в формат JSON БЕЗ приватных ключей и секретов.
     */
    fun exportSettingsToClipboard(context: Context) {
        viewModelScope.launch {
            try {
                val json = exportSettings()

                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("GoyDPI Settings", json.toString(2))
                clipboard.setPrimaryClip(clip)
                Toast.makeText(context, "Настройки экспортированы в буфер обмена (без приватных ключей)", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Ошибка экспорта: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun importSettingsFromText(context: Context, jsonStr: String) {
        viewModelScope.launch {
            try {
                applyImportedSettings(jsonStr)
                Toast.makeText(context, "Настройки успешно импортированы", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Ошибка импорта JSON: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    internal suspend fun exportSettings(): JSONObject = JSONObject().apply {
        put("version", "1.0")
        put("themeMode", appConfigRepository.themeMode.first().name)
        put("autoConnectOnBoot", appConfigRepository.autoConnectOnBoot.first())
        put("backgroundServiceEnabled", appConfigRepository.backgroundServiceEnabled.first())
        put("tgWsPort", appConfigRepository.tgWsPort.first())
        put("tgWsMtprotoPort", appConfigRepository.tgWsMtprotoPort.first())
        put("tgWsListenIp", appConfigRepository.tgWsListenIp.first())
        put("tgWsAutoSelect", appConfigRepository.tgWsAutoSelect.first())
        put("tgWsSelectedRelay", appConfigRepository.tgWsSelectedRelay.first())
        put("tgWsTargetServer", appConfigRepository.tgWsTargetServer.first())
        put("tgWsHostHeader", appConfigRepository.tgWsHostHeader.first())
        put("connectTimeoutMs", appConfigRepository.connectTimeoutMs.first())
        put("readTimeoutMs", appConfigRepository.readTimeoutMs.first())
        put("keepAliveSeconds", appConfigRepository.keepAliveSeconds.first())
        put("autoReconnectOnNetworkSwitch", appConfigRepository.autoReconnectOnNetworkSwitch.first())
        put("splitTunnelMode", appConfigRepository.splitTunnelMode.first().name)
        put("selectedPackages", JSONArray(appConfigRepository.selectedPackages.first().sorted()))
        put("dnsOverride", JSONArray(appConfigRepository.dnsOverride.first()))
    }

    internal suspend fun applyImportedSettings(jsonStr: String) {
        val json = JSONObject(jsonStr)
        val importedSplitMode = if (json.has("splitTunnelMode")) {
            SplitTunnelMode.valueOf(json.getString("splitTunnelMode"))
        } else null
        val importedPackages = json.optJSONArray("selectedPackages")?.let { packages ->
            List(packages.length()) { packages.getString(it) }.filter { it.isNotBlank() }.toSet()
        }
        val importedDns = json.optJSONArray("dnsOverride")?.let { servers ->
            require(servers.length() <= 2) { "Ожидалось до двух DNS-адресов" }
            List(servers.length()) { servers.getString(it) }.also { addresses ->
                require(addresses.all { com.freeroot.zapret.engine.dpi.DnsWire.ipv4Literal(it) != null }) {
                    "Некорректный IPv4-адрес DNS"
                }
            }
        }
        if (json.has("themeMode")) {
            appConfigRepository.setThemeMode(AppThemeMode.valueOf(json.getString("themeMode")))
        }
        if (json.has("autoConnectOnBoot")) {
            appConfigRepository.setAutoConnectOnBoot(json.getBoolean("autoConnectOnBoot"))
        }
        if (json.has("backgroundServiceEnabled")) {
            appConfigRepository.setBackgroundServiceEnabled(json.getBoolean("backgroundServiceEnabled"))
        }
        if (json.has("tgWsPort")) {
            appConfigRepository.setTgWsProxyFullSettings(
                port = json.getInt("tgWsPort"),
                mtprotoPort = json.optInt("tgWsMtprotoPort", 1088),
                listenIp = json.optString("tgWsListenIp", "127.0.0.1"),
                isAutoSelect = json.optBoolean("tgWsAutoSelect", true),
                selectedRelay = json.optString("tgWsSelectedRelay", "virkgj.co.uk"),
                secret = json.optString("tgWsSecret", appConfigRepository.tgWsSecret.first()),
                hostHeader = json.optString("tgWsHostHeader", "discord.com")
            )
        }
        if (json.has("connectTimeoutMs")) {
            appConfigRepository.setNetworkTimeouts(
                json.getInt("connectTimeoutMs"),
                json.optInt("readTimeoutMs", 10000),
                json.optInt("keepAliveSeconds", 15),
                json.optBoolean("autoReconnectOnNetworkSwitch", true)
            )
        }
        importedPackages?.let { appConfigRepository.setSelectedPackages(it) }
        importedSplitMode?.let { appConfigRepository.setSplitTunnelMode(it) }
        importedDns?.let { servers ->
            appConfigRepository.setDnsServers(servers.getOrElse(0) { "" }, servers.getOrElse(1) { "" })
        }
        if (json.has("tgWsPort") && json.has("tgWsTargetServer")) {
            appConfigRepository.setTgWsProxySettings(
                json.getInt("tgWsPort"),
                json.getString("tgWsTargetServer"),
                json.optString("tgWsHostHeader", "discord.com")
            )
        }
    }
}
