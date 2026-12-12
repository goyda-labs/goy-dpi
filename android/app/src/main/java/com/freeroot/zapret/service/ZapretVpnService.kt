package com.freeroot.zapret.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.freeroot.zapret.data.local.GoyDPIDatabase
import com.freeroot.zapret.data.local.NetworkProfiles
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.RuleTarget
import com.freeroot.zapret.data.model.RuleType
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.data.repository.AmneziaWgRepositoryImpl
import com.freeroot.zapret.data.repository.AppConfigRepositoryImpl
import com.freeroot.zapret.data.repository.ConnectionProfileRepositoryImpl
import com.freeroot.zapret.data.repository.ConnectionStateRepository
import com.freeroot.zapret.data.repository.ConnectionStateRepositoryImpl
import com.freeroot.zapret.data.repository.RoutingRuleRepositoryImpl
import com.freeroot.zapret.data.repository.TachyonRepositoryImpl
import com.freeroot.zapret.data.repository.TgWsProxyRepositoryImpl
import com.freeroot.zapret.data.repository.ZapretRepositoryImpl
import com.freeroot.zapret.engine.dpi.DpiEngineManager
import com.freeroot.zapret.engine.dpi.CiadpiProcess
import com.freeroot.zapret.engine.dpi.DnsWire
import com.freeroot.zapret.engine.dpi.DpiStrategy
import com.freeroot.zapret.engine.dpi.DpiStrategyParser
import com.freeroot.zapret.engine.tg.TgWsProxyManager
import com.freeroot.zapret.engine.vpn.AmneziaWgManager
import com.freeroot.zapret.engine.vpn.WarpBackend
import com.freeroot.zapret.engine.vpn.WarpGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import org.amnezia.awg.hevtunnel.TProxyService
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * Android VpnService, объединяющий жизненный цикл AmneziaWG, Zapret / Bye-DPI движка и службы TG-WS-Proxy,
 * с динамической загрузкой маршрутов (RoutingRule), списков Tachyon и поддержкой всех режимов подключения (ConnectionMode).
 */
class ZapretVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunnelJob: Job? = null
    private var connectionJob: Job? = null
    private var stopping = false
    private val warpBackend by lazy { WarpBackend(this) }

    private val dpiEngineManager by lazy { DpiEngineManager(useNative = true, context = this) }
    private val tgWsProxyManager = TgWsProxyManager { socket -> protectSocket(socket) }
    private val amneziaWgManager = AmneziaWgManager()
    private var byeDpiTunnelConfig: File? = null
    @Volatile private var byeDpiDns: List<InetAddress> = emptyList()

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: android.net.Network? = null

    @Volatile
    private var activeProfileName: String = "GoyDPI"

    @Volatile
    private var activeConnectionMode: ConnectionMode = ConnectionMode.VPN_WITH_ZAPRET

    @Volatile
    private var linkedZapretProfileId: String? = null
    private var activeZapretProfile: ZapretProfile? = null

    @Volatile
    private var activeAmneziaProfile: AmneziaWgProfile? = null

    @Volatile
    private var activeTgProxyProfile: TgWsProxyProfile? = null

    @Volatile
    private var activeByedpiDomains: Set<String> = emptySet()

    @Volatile
    private var activeByedpiIps: Set<String> = emptySet()

    @Volatile
    private var activeWarpDomains: Set<String> = emptySet()

    @Volatile
    private var activeWarpIps: Set<String> = emptySet()

    @Volatile
    private var activeDirectDomains: Set<String> = emptySet()

    @Volatile
    private var activeDirectIps: Set<String> = emptySet()

    @Volatile
    private var bytesReceived: Long = 0L

    @Volatile
    private var bytesSent: Long = 0L

    override fun onCreate() {
        super.onCreate()
        networkProfileId = NetworkProfiles(this).activeId
        instance = this
        Log.d(TAG, "ZapretVpnService создан. Инициализация уведомлений и регистрация сети...")
        GoyDPIVpnNotificationHelper.createNotificationChannel(this)
        registerNetworkCallback()
    }

    private lateinit var networkProfileId: String

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        when (action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_MODE -> {
                val modeName = intent?.getStringExtra(EXTRA_CONNECTION_MODE)
                val newMode = modeName?.let { try { ConnectionMode.valueOf(it) } catch (_: Exception) { null } }
                if (newMode != null) {
                    updateModeDynamically(newMode)
                }
                return START_STICKY
            }
            "com.freeroot.zapret.ACTION_UPDATE_CONFIG" -> {
                reloadActiveConfig()
                return START_STICKY
            }
            else -> {
                val profileId = intent?.getStringExtra(EXTRA_PROFILE_ID)
                val modeName = intent?.getStringExtra(EXTRA_CONNECTION_MODE)
                startVpn(profileId, modeName)
                return START_STICKY
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "Сеть изменилась / доступна: $network")
                    activeNetwork = network
                    setUnderlyingNetworks(arrayOf(network))
                    
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val isWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val isCellular = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    Log.d(TAG, "Смена характеристик сети (Wi-Fi: $isWifi, Mobile: $isCellular)")
                }

                override fun onLost(network: Network) {
                    Log.w(TAG, "Сеть потеряна: $network. Восстановление подключения...")
                    if (activeNetwork == network) {
                        activeNetwork = null
                    }
                }
            }
            connectivityManager?.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось зарегистрировать NetworkCallback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
            networkCallback = null
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка при снятии NetworkCallback", e)
        }
    }

    private suspend fun resolveZapretProfile(repository: ZapretRepositoryImpl): ZapretProfile? =
        linkedZapretProfileId?.let { repository.getProfileByIdOneShot(it) }
            ?: repository.getProfileByIdOneShot(
                com.freeroot.zapret.engine.dpi.StrategyAutoSelector.SELECTED_PROFILE_ID
            )
            ?: repository.getAllProfiles().first().firstOrNull()

    private fun reloadActiveConfig() {
        serviceScope.launch {
            try {
                Log.d(TAG, "Hot reloading configuration...")
                
                val db = GoyDPIDatabase.getInstance(applicationContext, networkProfileId)
                val connStateRepo = ConnectionStateRepositoryImpl.getInstance()
                val zapretRepo = ZapretRepositoryImpl(db.zapretDao(), applicationContext, connStateRepo)
                val amneziaRepo = AmneziaWgRepositoryImpl(db.amneziaWgDao(), applicationContext, connStateRepo)
                val appConfigRepo = AppConfigRepositoryImpl(applicationContext, connStateRepo, networkProfileId)
                val tgProxyRepo = TgWsProxyRepositoryImpl(db.tgWsProxyDao())

                val modeFromConfig = appConfigRepo.activeConnectionMode.first()
                val mode = modeFromConfig
                activeConnectionMode = mode

                val isZapretNeeded = mode in listOf(ConnectionMode.ZAPRET_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL, ConnectionMode.TG_WS_PROXY_ONLY)
                val isTgProxyNeeded = mode in listOf(ConnectionMode.TG_WS_PROXY_ONLY, ConnectionMode.COMBINED_ALL)
                val isVpnNeeded = mode in listOf(ConnectionMode.VPN_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL)

                // 1. Hot Reload DpiEngine
                if (isZapretNeeded) {
                    val zProfile = resolveZapretProfile(zapretRepo)
                    activeZapretProfile = zProfile
                    val baseStrategy = if (zProfile != null) DpiStrategyParser.parse(zProfile) else DpiStrategy()
                    val effectiveStrategy = baseStrategy.copy(
                        hostList = baseStrategy.hostList + activeByedpiDomains + telegramRelayDomains(mode),
                        disorder = mode == ConnectionMode.TG_WS_PROXY_ONLY || baseStrategy.disorder,
                        ipSet = baseStrategy.ipSet + activeByedpiIps,
                        directHostList = baseStrategy.directHostList + activeDirectDomains,
                        directIpSet = baseStrategy.directIpSet + activeDirectIps,
                        warpHostList = activeWarpDomains,
                        warpIpSet = activeWarpIps
                    )
                    
                    dpiEngineManager.start(effectiveStrategy)
                } else if (!isZapretNeeded && dpiEngineManager.isEngineRunning()) {
                    dpiEngineManager.stop()
                }

                // 2. Hot Reload AmneziaWG Routes
                if (isVpnNeeded) {
                    val wgProfile = activeAmneziaProfile ?: amneziaRepo.getAllProfiles().first().firstOrNull()
                    wgProfile?.let { amneziaWgManager.configureProfile(it) }
                    amneziaWgManager.updateRoutingRules(
                        warpDomains = activeWarpDomains,
                        warpIps = activeWarpIps,
                        byedpiDomains = activeByedpiDomains,
                        byedpiIps = activeByedpiIps,
                        directDomains = activeDirectDomains,
                        directIps = activeDirectIps
                    )
                }

                // 3. Hot Reload Telegram Proxy
                if (isTgProxyNeeded) {
                    val tgProfile = activeTgProxyProfile ?: tgProxyRepo.getAllProfiles().first().firstOrNull()

                    val configPort = appConfigRepo.tgWsPort.first()
                    val configMtprotoPort = appConfigRepo.tgWsMtprotoPort.first()
                    val configListenIp = appConfigRepo.tgWsListenIp.first()
                    val configAutoSelect = appConfigRepo.tgWsAutoSelect.first()
                    val configSelectedRelay = appConfigRepo.tgWsSelectedRelay.first()
                    val configSecret = appConfigRepo.tgWsSecret.first()

                    val effectiveTgProfile = tgProfile ?: TgWsProxyProfile(
                        id = "default_tg_ws",
                        name = "Telegram Proxy по умолчанию",
                        listenPort = configPort,
                        mtprotoPort = configMtprotoPort,
                        listenIp = configListenIp,
                        isAutoSelect = configAutoSelect,
                        selectedRelay = configSelectedRelay,
                        secret = configSecret
                    )
                    
                    val finalTgProfile = effectiveTgProfile.copy(
                        listenPort = configPort,
                        mtprotoPort = configMtprotoPort,
                        listenIp = configListenIp,
                        isAutoSelect = configAutoSelect,
                        selectedRelay = configSelectedRelay,
                        secret = configSecret
                    )

                    activeTgProxyProfile = finalTgProfile
                    tgWsProxyManager.start(finalTgProfile)
                } else {
                    tgWsProxyManager.stop()
                }
                
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext, "Настройки обновлены на лету!", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка горячего обновления", e)
            }
        }
    }

    @Synchronized
    private fun startVpn(profileId: String?, modeName: String?) {
        if (stopping || connectionJob?.isActive == true || tunnelJob?.isActive == true) return
        connectionJob = serviceScope.launch {
            try {
                updateConnectionState(ConnectionState.Connecting(activeProfileName, 0.1f))
                startForeground(
                    GoyDPIVpnNotificationHelper.NOTIFICATION_ID,
                    GoyDPIVpnNotificationHelper.buildNotification(this@ZapretVpnService, "Подключение...", activeProfileName)
                )

                val db = GoyDPIDatabase.getInstance(applicationContext, networkProfileId)
                val connStateRepo = ConnectionStateRepositoryImpl.getInstance()
                val profileRepo = ConnectionProfileRepositoryImpl(db.connectionProfileDao())
                val zapretRepo = ZapretRepositoryImpl(db.zapretDao(), applicationContext, connStateRepo)
                val amneziaRepo = AmneziaWgRepositoryImpl(db.amneziaWgDao(), applicationContext, connStateRepo)
                val tgProxyRepo = TgWsProxyRepositoryImpl(db.tgWsProxyDao())
                val routingRepo = RoutingRuleRepositoryImpl(db.routingRuleDao())
                val tachyonRepo = TachyonRepositoryImpl(db.tachyonListDao())
                val appConfigRepo = AppConfigRepositoryImpl(applicationContext, connStateRepo, networkProfileId)

                val connectionProfile: ConnectionProfile? = if (profileId != null) {
                    profileRepo.getProfileByIdOneShot(profileId)
                } else {
                    profileRepo.getAllProfiles().first().firstOrNull { it.isDefault } ?: profileRepo.getAllProfiles().first().firstOrNull()
                }

                linkedZapretProfileId = connectionProfile?.zapretProfileId
                val modeFromIntent = modeName?.let { try { ConnectionMode.valueOf(it) } catch (_: Exception) { null } }
                val activeModeFromConfig = appConfigRepo.activeConnectionMode.first()
                val mode = modeFromIntent ?: connectionProfile?.mode ?: activeModeFromConfig
                activeConnectionMode = mode
                activeProfileName = connectionProfile?.name ?: "Профиль Zapret"

                Log.d(TAG, "Запуск VpnService для профиля '$activeProfileName' в режиме '$mode'")

                // --- 1. Считывание активных маршрутов (RoutingRules) и списков Tachyon ---
                val activeRules = routingRepo.getAllRules().first().filter { it.isEnabled }
                val activeTachyonLists = tachyonRepo.getAllLists().first().filter { it.isEnabled }

                val byedpiDomains = mutableSetOf<String>()
                val byedpiIps = mutableSetOf<String>()

                val warpDomains = mutableSetOf<String>()
                val warpIps = mutableSetOf<String>()

                val directDomains = mutableSetOf<String>()
                val directIps = mutableSetOf<String>()

                // Категоризация из RoutingRule
                for (rule in activeRules) {
                    val pattern = rule.pattern.trim()
                    if (pattern.isBlank()) continue
                    when (rule.target) {
                        RuleTarget.BYEDPI -> {
                            if (rule.type == RuleType.DOMAIN) byedpiDomains.add(pattern.lowercase())
                            else byedpiIps.add(pattern)
                        }
                        RuleTarget.WARP -> {
                            if (rule.type == RuleType.DOMAIN) warpDomains.add(pattern.lowercase())
                            else warpIps.add(pattern)
                        }
                        RuleTarget.DIRECT -> {
                            if (rule.type == RuleType.DOMAIN) directDomains.add(pattern.lowercase())
                            else directIps.add(pattern)
                        }
                    }
                }

                // Категоризация из списков Tachyon
                for (tList in activeTachyonLists) {
                    val catLower = tList.category.lowercase()
                    val idLower = tList.id.lowercase()
                    val isDirectList = catLower.contains("direct") || catLower.contains("прямой") || idLower.contains("direct") || idLower.contains("whitelist")
                    val isWarpList = catLower.contains("warp") || catLower.contains("vpn") || idLower.contains("geoblock") || idLower.contains("warp") || idLower.contains("antifilter")

                    val targetDomains = when {
                        isDirectList -> directDomains
                        isWarpList -> warpDomains
                        else -> byedpiDomains
                    }

                    val targetIps = when {
                        isDirectList -> directIps
                        isWarpList -> warpIps
                        else -> byedpiIps
                    }

                    for (domain in tList.domains) {
                        if (domain.isNotBlank()) targetDomains.add(domain.trim().lowercase())
                    }
                    for (ip in tList.ips) {
                        if (ip.isNotBlank()) targetIps.add(ip.trim())
                    }
                }

                // Гарантируем перехват подсетей Telegram
                byedpiIps.add("149.154.0.0/16")
                byedpiIps.add("91.108.0.0/16")
                byedpiIps.add("149.154.0.0")
                byedpiIps.add("91.108.0.0")

                activeWarpDomains = warpDomains
                activeWarpIps = warpIps
                activeByedpiDomains = byedpiDomains
                activeByedpiIps = byedpiIps
                activeDirectDomains = directDomains
                activeDirectIps = directIps

                amneziaWgManager.updateRoutingRules(
                    warpDomains = warpDomains,
                    warpIps = warpIps,
                    byedpiDomains = byedpiDomains,
                    byedpiIps = byedpiIps,
                    directDomains = directDomains,
                    directIps = directIps
                )

                // --- 2. Запуск/Отключение движков в зависимости от ConnectionMode ---
                val isVpnNeeded = mode in listOf(ConnectionMode.VPN_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL)
                val isZapretNeeded = mode in listOf(ConnectionMode.ZAPRET_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL, ConnectionMode.TG_WS_PROXY_ONLY)
                val isTgProxyNeeded = mode in listOf(ConnectionMode.TG_WS_PROXY_ONLY, ConnectionMode.COMBINED_ALL)

                val dnsOverride = appConfigRepo.dnsOverride.first().mapNotNull(DnsWire::ipv4Literal)
                check(!isVpnNeeded || mode == ConnectionMode.VPN_ONLY) {
                    "Для AmneziaWG выберите режим «Только WARP»"
                }

                val splitMode = appConfigRepo.splitTunnelMode.first()
                val selectedApps = if (splitMode == SplitTunnelMode.ALL_APPS) emptySet()
                else appConfigRepo.selectedPackages.first().filterTo(mutableSetOf()) { app ->
                    app != packageName && try {
                        packageManager.getApplicationInfo(app, 0).enabled
                    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                        false
                    }
                }
                if (splitMode == SplitTunnelMode.ONLY_SELECTED && mode != ConnectionMode.TG_WS_PROXY_ONLY) {
                    check(selectedApps.isNotEmpty()) { "Выберите хотя бы одно установленное приложение для туннеля" }
                }
                val includedApps = if (splitMode == SplitTunnelMode.ONLY_SELECTED) selectedApps else emptySet()
                val excludedApps = if (splitMode == SplitTunnelMode.EXCLUDE_SELECTED) selectedApps else emptySet()

                // Инициализация AmneziaWG
                if (isVpnNeeded) {
                    var wgProfile: AmneziaWgProfile? = null
                    if (connectionProfile?.amneziaWgProfileId != null) {
                        wgProfile = amneziaRepo.getProfileByIdOneShot(connectionProfile.amneziaWgProfileId)
                    }
                    if (wgProfile == null) {
                        wgProfile = amneziaRepo.getProfileByIdOneShot(
                            WarpGenerator.AUTO_PROFILE_ID
                        ) ?: amneziaRepo.getAllProfiles().first().firstOrNull {
                            !it.id.startsWith("warp_profile_") &&
                                it.id != WarpGenerator.REGISTERED_PROFILE_ID
                        }
                    }
                    val stored = checkNotNull(wgProfile) { "Сначала импортируйте профиль AmneziaWG (.conf)" }
                    val profile = if (dnsOverride.isEmpty()) stored else stored.copy(
                        dnsServers = dnsOverride.map { requireNotNull(it.hostAddress) }
                    )
                    activeAmneziaProfile = profile
                    if (profile.id == WarpGenerator.AUTO_PROFILE_ID) {
                        startVerifiedWarp(profile, includedApps, excludedApps)
                    } else {
                        startImportedWarp(profile, includedApps, excludedApps)
                    }
                }

                // Инициализация Zapret / Bye-DPI
                if (isZapretNeeded) {
                    val zProfile = resolveZapretProfile(zapretRepo)
                    activeZapretProfile = zProfile
                    val baseStrategy = if (zProfile != null) DpiStrategyParser.parse(zProfile) else DpiStrategy()
                    val effectiveStrategy = baseStrategy.copy(
                        hostList = baseStrategy.hostList + byedpiDomains + telegramRelayDomains(mode),
                        disorder = mode == ConnectionMode.TG_WS_PROXY_ONLY || baseStrategy.disorder,
                        ipSet = baseStrategy.ipSet + byedpiIps,
                        directHostList = baseStrategy.directHostList + directDomains,
                        directIpSet = baseStrategy.directIpSet + directIps,
                        warpHostList = warpDomains,
                        warpIpSet = warpIps
                    )
                    dpiEngineManager.start(effectiveStrategy)
                    check(dpiEngineManager.isEngineRunning()) { "Не удалось запустить SOCKS5 ByeDPI на порту 10808" }
                    Log.d(TAG, "ByeDPI активирован (доменов обхода: ${effectiveStrategy.hostList.size}, прямого доступа: ${effectiveStrategy.directHostList.size})")
                } else {
                    dpiEngineManager.stop()
                    Log.d(TAG, "ByeDPI отключен")
                }

                // Инициализация TG-WS-Proxy
                if (isTgProxyNeeded) {
                    var tgProfile: TgWsProxyProfile? = null
                    if (connectionProfile?.tgWsProxyProfileId != null) {
                        tgProfile = tgProxyRepo.getProfileByIdOneShot(connectionProfile.tgWsProxyProfileId)
                    }
                    if (tgProfile == null) {
                        tgProfile = tgProxyRepo.getAllProfiles().first().firstOrNull()
                    }

                    val configPort = appConfigRepo.tgWsPort.first()
                    val configMtprotoPort = appConfigRepo.tgWsMtprotoPort.first()
                    val configListenIp = appConfigRepo.tgWsListenIp.first()
                    val configAutoSelect = appConfigRepo.tgWsAutoSelect.first()
                    val configSelectedRelay = appConfigRepo.tgWsSelectedRelay.first()
                    val configSecret = appConfigRepo.tgWsSecret.first()

                    val effectiveTgProfile = (tgProfile ?: TgWsProxyProfile(
                        id = "default_tg_ws",
                        name = "Telegram Proxy по умолчанию"
                    )).copy(
                        listenPort = configPort,
                        mtprotoPort = configMtprotoPort,
                        listenIp = configListenIp,
                        isAutoSelect = configAutoSelect,
                        selectedRelay = configSelectedRelay,
                        secret = configSecret
                    )

                    activeTgProxyProfile = effectiveTgProfile
                    val tgOk = tgWsProxyManager.start(effectiveTgProfile)
                    check(tgOk) { tgWsProxyManager.lastError.ifBlank { "Не удалось запустить Telegram-прокси" } }
                    Log.d(TAG, "Telegram WS Proxy запущен (SOCKS5 ${effectiveTgProfile.listenIp}:${effectiveTgProfile.listenPort}, MTProto ${effectiveTgProfile.mtprotoPort}, success=$tgOk)")
                } else {
                    tgWsProxyManager.stop()
                    Log.d(TAG, "Telegram WS Proxy отключен")
                }

                // --- 3. Настройка TUN интерфейса (VpnService.Builder) ---
                if (mode == ConnectionMode.ZAPRET_ONLY) startByeDpiTunnel(dnsOverride, includedApps, excludedApps)

                updateConnectionState(
                    ConnectionState.Connected(
                        profileName = activeProfileName,
                        connectedAtMs = System.currentTimeMillis(),
                        bytesReceived = bytesReceived,
                        bytesSent = bytesSent
                    )
                )

                val modeTitle = getModeTitle(mode)
                startForeground(
                    GoyDPIVpnNotificationHelper.NOTIFICATION_ID,
                    GoyDPIVpnNotificationHelper.buildNotification(this@ZapretVpnService, "Подключено ($modeTitle)", activeProfileName)
                )

                // --- 4. Запуск цикла обработки TUN пакетов ---
                when {
                    isVpnNeeded -> monitorWarp()
                    mode == ConnectionMode.ZAPRET_ONLY -> monitorByeDpi()
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка при запуске VpnService", e)
                stopVpn(ConnectionState.Error("Ошибка запуска: ${e.message}", e))
            }
        }
    }

    private fun updateModeDynamically(newMode: ConnectionMode) {
        serviceScope.launch {
            if (activeConnectionMode == newMode) return@launch
            if (activeConnectionMode == ConnectionMode.VPN_ONLY ||
                activeConnectionMode == ConnectionMode.ZAPRET_ONLY || newMode != ConnectionMode.TG_WS_PROXY_ONLY) {
                stopVpn()
                return@launch
            }

            activeConnectionMode = newMode
            Log.d(TAG, "Динамическое переключение режима подключения на: $newMode")

            val isVpnNeeded = newMode in listOf(ConnectionMode.VPN_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL)
            val isZapretNeeded = newMode in listOf(ConnectionMode.ZAPRET_ONLY, ConnectionMode.VPN_WITH_ZAPRET, ConnectionMode.COMBINED_ALL, ConnectionMode.TG_WS_PROXY_ONLY)
            val isTgProxyNeeded = newMode in listOf(ConnectionMode.TG_WS_PROXY_ONLY, ConnectionMode.COMBINED_ALL)

            // ByeDPI
            if (isZapretNeeded && !dpiEngineManager.isEngineRunning()) {
                val baseStrategy = activeZapretProfile?.let { DpiStrategyParser.parse(it) } ?: DpiStrategy()
                val effectiveStrategy = baseStrategy.copy(
                    hostList = baseStrategy.hostList + activeByedpiDomains + telegramRelayDomains(newMode),
                    disorder = newMode == ConnectionMode.TG_WS_PROXY_ONLY || baseStrategy.disorder,
                    ipSet = baseStrategy.ipSet + activeByedpiIps,
                    directHostList = baseStrategy.directHostList + activeDirectDomains,
                    directIpSet = baseStrategy.directIpSet + activeDirectIps,
                    warpHostList = activeWarpDomains,
                    warpIpSet = activeWarpIps
                )
                dpiEngineManager.start(effectiveStrategy)
                if (!dpiEngineManager.isEngineRunning()) {
                    stopVpn(ConnectionState.Error("Не удалось запустить SOCKS5 ByeDPI на порту 10808"))
                    return@launch
                }
            } else if (!isZapretNeeded && dpiEngineManager.isEngineRunning()) {
                dpiEngineManager.stop()
            }

            // TG-WS-Proxy
            if (isTgProxyNeeded) {
                val profile = activeTgProxyProfile
                if (profile == null || !tgWsProxyManager.start(profile)) {
                    stopVpn(ConnectionState.Error(tgWsProxyManager.lastError.ifBlank {
                        "Не удалось запустить Telegram-прокси"
                    }))
                    return@launch
                }
            } else {
                tgWsProxyManager.stop()
            }

            // AmneziaWG
            if (isVpnNeeded) {
                activeAmneziaProfile?.let { amneziaWgManager.configureProfile(it) }
            }

            val modeTitle = getModeTitle(newMode)
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(
                GoyDPIVpnNotificationHelper.NOTIFICATION_ID,
                GoyDPIVpnNotificationHelper.buildNotification(this@ZapretVpnService, "Подключено ($modeTitle)", activeProfileName)
            )
        }
    }

    @Synchronized
    private fun startByeDpiTunnel(
        configuredDns: List<InetAddress>,
        includedApps: Set<String>,
        excludedApps: Set<String>
    ) {
        val config = File.createTempFile("byedpi-", ".yaml", cacheDir)
        byeDpiTunnelConfig = config
        config.writeText(
            """
            tunnel:
              mtu: 1500
              ipv4: 198.18.0.1
            socks5:
              address: 127.0.0.1
              port: 10808
              udp: udp
            misc:
              task-stack-size: 81920
            """.trimIndent()
        )
        val servers = configuredDns.ifEmpty {
            listOfNotNull(DnsWire.ipv4Literal("1.1.1.1"), DnsWire.ipv4Literal("1.0.0.1"))
        }
        val builder = Builder()
            .setSession("Zapret · ByeDPI")
            .setMtu(1500)
            .addAddress("198.18.0.1", 30)
            .addRoute("0.0.0.0", 0)
        if (includedApps.isNotEmpty()) {
            includedApps.forEach { builder.addAllowedApplication(it) }
        } else {
            (excludedApps + packageName).forEach { builder.addDisallowedApplication(it) }
        }
        servers.forEach { builder.addDnsServer(it) }
        val descriptor = builder.establish() ?: error("Android не создал интерфейс ByeDPI")
        vpnInterface = descriptor
        byeDpiDns = servers
        TProxyService.TProxyStartService(config.absolutePath, descriptor.fd)
        Log.i(TAG, "ByeDPI TUN запущен через SOCKS5 127.0.0.1:10808")
    }

    @Synchronized
    private fun stopByeDpiTunnel() {
        val descriptor = vpnInterface
        vpnInterface = null
        byeDpiDns = emptyList()
        if (descriptor != null) {
            runCatching { TProxyService.TProxyStopService() }
                .onFailure { Log.e(TAG, "Не удалось остановить tun2socks", it) }
            runCatching { descriptor.close() }
        }
        byeDpiTunnelConfig?.delete()
        byeDpiTunnelConfig = null
    }

    private fun monitorByeDpi() {
        val connectedAt = System.currentTimeMillis()
        tunnelJob = serviceScope.launch {
            while (isActive) {
                delay(1500)
                if (!dpiEngineManager.isEngineRunning()) {
                    stopVpn(ConnectionState.Error("Прокси ByeDPI остановился"))
                    return@launch
                }
                val stats = TProxyService.TProxyGetStats() ?: continue
                bytesSent = stats.getOrElse(1) { 0L }
                bytesReceived = stats.getOrElse(3) { 0L }
                updateConnectionState(
                    ConnectionState.Connected(activeProfileName, connectedAt, bytesReceived, bytesSent)
                )
            }
        }
    }

    private suspend fun startVerifiedWarp(
        profile: AmneziaWgProfile,
        includedApps: Set<String>,
        excludedApps: Set<String>
    ) {
        val verifier = WarpGenerator()
        val networks = getSystemService(ConnectivityManager::class.java)
        val primary = profile.endpoints.first()
        val alternatives = if (profile.noiseParams.i2 == null) emptyList() else listOf(
            "188.114.96.1:4500", "162.159.192.5:4500", "188.114.97.0:4500"
        )
        val endpoints = (listOf(primary) + alternatives).distinct() + listOf(primary, primary)
        for ((attempt, endpoint) in endpoints.withIndex()) {
            val attemptProfile = profile.copy(endpoints = listOf(endpoint))
            updateConnectionState(ConnectionState.Connecting(
                activeProfileName, 0.35f + attempt * (0.55f / endpoints.size)
            ))
            startWarpBackend(attemptProfile, includedApps, excludedApps)
            val timeout = if (attempt == endpoints.lastIndex) 12_000L else 7_000L
            if (verifier.confirmWarp(networks, warpBackend, timeout)) {
                val traffic = checkNotNull(warpBackend.sample())
                bytesReceived = traffic.received
                bytesSent = traffic.sent
                activeAmneziaProfile = attemptProfile
                Log.i(TAG, "WARP · HTTPS подтверждён · $endpoint · попытка ${attempt + 1}")
                return
            }
            warpBackend.stop()
            if (attempt < endpoints.lastIndex) delay(350)
        }
        error("WARP: HTTPS не подтвердился. Запустите подбор сервера повторно.")
    }

    private fun startWarpBackend(
        profile: AmneziaWgProfile,
        includedApps: Set<String>,
        excludedApps: Set<String>
    ) {
        // Keep the app in the WARP route so it can verify the tunnel it manages.
        warpBackend.start(profile, includedApps.takeIf { it.isNotEmpty() }?.plus(packageName).orEmpty(), excludedApps)
    }

    private suspend fun startImportedWarp(
        profile: AmneziaWgProfile,
        includedApps: Set<String>,
        excludedApps: Set<String>
    ) {
        startWarpBackend(profile, includedApps, excludedApps)
        Log.d(TAG, "Интерфейс AmneziaWG поднят; ожидаю рукопожатие")
        val stamp = android.os.SystemClock.elapsedRealtime() + 16000
        val probe = serviceScope.launch {
            try {
                java.net.URL("https://1.1.1.1/cdn-cgi/trace").openConnection().apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                }.getInputStream().use { it.read() }
            } catch (_: IOException) {
                // The handshake and counters are measured independently of HTTPS.
            }
        }
        try {
            while (true) {
                val traffic = checkNotNull(warpBackend.sample()) { "Туннель AmneziaWG остановился" }
                if (traffic.handshakeAt > 0 && traffic.received > 0) {
                    bytesReceived = traffic.received
                    bytesSent = traffic.sent
                    Log.i(TAG, "WARP · рукопожатие · входящий трафик ${traffic.received} байт")
                    break
                }
                check(android.os.SystemClock.elapsedRealtime() < stamp) {
                    "WARP: за 16 с не подтверждены рукопожатие и входящий трафик"
                }
                delay(400)
            }
        } finally {
            probe.cancel()
        }
    }

    private fun monitorWarp() {
        val connectedAt = System.currentTimeMillis()
        tunnelJob = serviceScope.launch {
            while (isActive) {
                delay(1500)
                val traffic = runCatching { warpBackend.sample() }.getOrNull()
                if (traffic == null) {
                    stopVpn(ConnectionState.Error("Туннель AmneziaWG остановился"))
                    return@launch
                }
                bytesReceived = traffic.received
                bytesSent = traffic.sent
                updateConnectionState(ConnectionState.Connected(activeProfileName, connectedAt, bytesReceived, bytesSent))
            }
        }
    }

    @Synchronized
    private fun stopVpn(error: ConnectionState.Error? = null) {
        if (stopping) return
        stopping = true
        serviceScope.launch {
            Log.d(TAG, "Остановка службы ZapretVpnService...")
            if (error == null) updateConnectionState(ConnectionState.Disconnecting(activeProfileName))

            unregisterNetworkCallback()

            connectionJob?.cancelAndJoin()
            connectionJob = null
            tunnelJob?.cancelAndJoin()
            tunnelJob = null

            stopByeDpiTunnel()
            dpiEngineManager.stop()
            tgWsProxyManager.stop()
            runCatching { warpBackend.stop() }.onFailure { Log.e(TAG, "Не удалось остановить WARP", it) }

            instance = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            updateConnectionState(error ?: ConnectionState.Disconnected)
            Log.d(TAG, "ZapretVpnService успешно остановлена")
            stopSelf()
        }
    }

    private fun telegramRelayDomains(mode: ConnectionMode): List<String> =
        if (mode == ConnectionMode.TG_WS_PROXY_ONLY)
            com.freeroot.zapret.engine.tg.TgDomainCodec.getDecodedDomains()
        else emptyList()

    private fun getModeTitle(mode: ConnectionMode): String {
        return when (mode) {
            ConnectionMode.VPN_ONLY -> "Только WARP"
            ConnectionMode.ZAPRET_ONLY -> "Только ByeDPI"
            ConnectionMode.TG_WS_PROXY_ONLY -> "Telegram Proxy"
            ConnectionMode.VPN_WITH_ZAPRET -> "VPN + ByeDPI"
            ConnectionMode.COMBINED_ALL -> "Всё включено"
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        unregisterNetworkCallback()
        stopByeDpiTunnel()
        dpiEngineManager.stop()
        tgWsProxyManager.stop()
        runCatching { warpBackend.stop() }
        instance = null
        super.onDestroy()
    }

    override fun onRevoke() {
        Log.w(TAG, "VpnService отозван пользователем или системой")
        stopVpn()
        super.onRevoke()
    }

    private fun updateConnectionState(state: ConnectionState) {
        connectionStateRepository.updateState(state)
    }

    companion object {
        private const val TAG = "ZapretVpn"
        const val ACTION_START = "com.freeroot.zapret.action.START"
        const val ACTION_STOP = "com.freeroot.zapret.action.STOP"
        const val ACTION_UPDATE_MODE = "com.freeroot.zapret.action.UPDATE_MODE"
        const val EXTRA_PROFILE_ID = "extra_profile_id"
        const val EXTRA_CONNECTION_MODE = "extra_connection_mode"

        @Volatile
        var instance: ZapretVpnService? = null
            private set

        internal fun useByeDpiForTelegram(): Boolean =
            instance?.let { it.activeConnectionMode == ConnectionMode.TG_WS_PROXY_ONLY &&
                it.dpiEngineManager.isEngineRunning() } == true

        internal fun byeDpiDiagnosticPort(): Int? = instance
            ?.takeIf { it.activeConnectionMode == ConnectionMode.ZAPRET_ONLY && it.dpiEngineManager.isEngineRunning() }
            ?.let { 10808 }

        internal fun byeDpiDiagnosticDns(): List<InetAddress> = instance?.byeDpiDns.orEmpty()

        internal fun requiresResolvedByeDpiTargets(): Boolean =
            instance?.dpiEngineManager?.getActiveStrategy()?.customFlags == CiadpiProcess.PROFILE_FLAGS

        internal fun hasExternalVpnForTelegram(): Boolean {
            val service = instance ?: return false
            if (service.vpnInterface != null) return false
            val manager = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return false
            return manager.getNetworkCapabilities(manager.activeNetwork)
                ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
        }

        fun protectSocket(socket: Socket?): Boolean {
            if (socket == null) return false
            val srv = instance
            return if (srv != null) {
                var ok = false
                for (i in 1..3) {
                    ok = srv.protect(socket)
                    if (ok) break
                    Log.w(TAG, "Не удалось защитить TCP сокет (попытка $i). Повтор через 50мс...")
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                }
                
                try {
                    srv.activeNetwork?.bindSocket(socket)
                } catch (e: Exception) {
                    Log.w(TAG, "Ошибка bindSocket для TCP: ${e.message}")
                }
                
                Log.d(TAG, "Защита TCP сокета (${socket.remoteSocketAddress ?: "новый сокет"}): ok=$ok")
                ok
            } else {
                Log.w(TAG, "Не удалось защитить TCP сокет: ZapretVpnService не запущен")
                false
            }
        }

        fun protectSocket(socket: DatagramSocket?): Boolean {
            if (socket == null) return false
            val srv = instance
            return if (srv != null) {
                var ok = false
                for (i in 1..3) {
                    ok = srv.protect(socket)
                    if (ok) break
                    Log.w(TAG, "Не удалось защитить UDP сокет (попытка $i). Повтор через 50мс...")
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                }
                
                try {
                    srv.activeNetwork?.bindSocket(socket)
                } catch (e: Exception) {
                    Log.w(TAG, "Ошибка bindSocket для UDP: ${e.message}")
                }

                Log.d(TAG, "Защита UDP сокета: ok=$ok")
                ok
            } else {
                Log.w(TAG, "Не удалось защитить UDP сокет: ZapretVpnService не запущен")
                false
            }
        }

        fun protectSocket(fd: Int): Boolean {
            val srv = instance
            return if (srv != null) {
                val ok = srv.protect(fd)
                Log.d(TAG, "Защита дескриптора файла FD ($fd): ok=$ok")
                ok
            } else {
                Log.w(TAG, "Не удалось защитить FD ($fd): ZapretVpnService не запущен")
                false
            }
        }

        val connectionStateRepository: ConnectionStateRepository = ConnectionStateRepositoryImpl.getInstance()

        fun startService(context: Context, profileId: String? = null, mode: ConnectionMode? = null) {
            val intent = Intent(context, ZapretVpnService::class.java).apply {
                action = ACTION_START
                profileId?.let { putExtra(EXTRA_PROFILE_ID, it) }
                mode?.let { putExtra(EXTRA_CONNECTION_MODE, it.name) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun updateConnectionMode(context: Context, mode: ConnectionMode) {
            val intent = Intent(context, ZapretVpnService::class.java).apply {
                action = ACTION_UPDATE_MODE
                putExtra(EXTRA_CONNECTION_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, ZapretVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
