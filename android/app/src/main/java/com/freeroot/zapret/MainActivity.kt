package com.freeroot.zapret

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.freeroot.zapret.data.local.NetworkProfiles
import com.freeroot.zapret.data.local.ProfileNetwork
import com.freeroot.zapret.data.model.ConnectionStatus
import com.freeroot.zapret.engine.vpn.WarpGenerationState
import com.freeroot.zapret.engine.dpi.StrategyAutoSelectorState
import com.freeroot.zapret.service.ZapretVpnService
import com.freeroot.zapret.ui.navigation.MainNavigation
import com.freeroot.zapret.ui.navigation.NetworkProfileControl
import com.freeroot.zapret.ui.theme.GoyDPITheme
import com.freeroot.zapret.ui.viewmodel.DashboardViewModel
import com.freeroot.zapret.ui.viewmodel.RoutesAndListsViewModel
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import com.freeroot.zapret.ui.viewmodel.StrategiesViewModel
import com.freeroot.zapret.ui.viewmodel.TestsViewModel
import com.freeroot.zapret.ui.viewmodel.TgMtprotoProxiesViewModel
import com.freeroot.zapret.ui.viewmodel.ViewModelFactory
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission status handled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())

        checkNotificationPermission()

        setContent {
            val profiles = remember { NetworkProfiles(this) }
            var allProfiles by remember { mutableStateOf(profiles.all()) }
            var activeId by remember { mutableStateOf(profiles.activeId) }
            var automatic by remember { mutableStateOf(profiles.automatic) }
            var assignmentRevision by remember { mutableStateOf(0) }
            var transport by remember { mutableStateOf<ProfileNetwork?>(null) }
            var ssid by remember { mutableStateOf<String?>(null) }
            var manualNetwork by remember { mutableStateOf<String?>(null) }
            var wifiHint by remember { mutableStateOf<String?>(null) }
            val manager = remember { getSystemService(ConnectivityManager::class.java) }
            val location = remember { getSystemService(LocationManager::class.java) }

            fun refreshNetwork() {
                val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
                val next = when {
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> ProfileNetwork.WIFI
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> ProfileNetwork.MOBILE
                    else -> null
                }
                val name = if (next == ProfileNetwork.WIFI && location.isLocationEnabled) currentWifiName() else null
                if (next != transport || name != ssid) manualNetwork = null
                transport = next
                ssid = name
                if (name != null || next != ProfileNetwork.WIFI) wifiHint = null
            }

            fun readWifi() {
                refreshNetwork()
                if (ssid != null) return
                if (!location.isLocationEnabled) {
                    wifiHint = "Включите геолокацию, чтобы определить имя Wi-Fi."
                    try {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    } catch (_: ActivityNotFoundException) {
                        // The hint also covers devices without this settings screen.
                    }
                } else {
                    wifiHint = "Имя Wi-Fi недоступно. Проверьте подключение и разрешение на точное местоположение."
                }
            }

            val wifiPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                if (hasFineLocation()) readWifi()
                else wifiHint = "Разрешите приложению доступ к точному местоположению."
            }
            DisposableEffect(Unit) {
                val listener = object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                        runOnUiThread { refreshNetwork() }
                    }
                    override fun onLost(network: Network) { runOnUiThread { refreshNetwork() } }
                }
                val locationListener = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) { refreshNetwork() }
                }
                val resumeListener = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) refreshNetwork()
                }
                manager.registerDefaultNetworkCallback(listener)
                ContextCompat.registerReceiver(this@MainActivity, locationListener,
                    IntentFilter(LocationManager.MODE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
                lifecycle.addObserver(resumeListener)
                refreshNetwork()
                onDispose {
                    lifecycle.removeObserver(resumeListener)
                    unregisterReceiver(locationListener)
                    manager.unregisterNetworkCallback(listener)
                }
            }
            key(activeId) {
                val views = remember { ViewModelProvider(this, ViewModelFactory(this, activeId)) }
                val dashboard = views[DashboardViewModel::class.java]
                val settings = views[SettingsViewModel::class.java]
                val themeMode by settings.themeMode.collectAsState()
                val state by dashboard.connectionState.collectAsState()
                val autoSetupRunning by settings.autoSetupRunning.collectAsState()
                val warpState by settings.warpState.collectAsState()
                val strategies = views[StrategiesViewModel::class.java]
                val strategyState by strategies.autoSelectorState.collectAsState()
                val vpnPermission = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    if (result.resultCode == RESULT_OK) dashboard.startVpn(this)
                }

                fun disconnected(status: ConnectionStatus) =
                    status == ConnectionStatus.DISCONNECTED || status == ConnectionStatus.ERROR

                fun activate(id: String) {
                    if (activeId == id || !disconnected(dashboard.connectionState.value.status) ||
                        ZapretVpnService.instance != null || settings.autoSetupRunning.value ||
                        settings.warpState.value is WarpGenerationState.Generating ||
                        strategies.autoSelectorState.value is StrategyAutoSelectorState.Testing) return
                    profiles.activate(id)
                    viewModelStore.clear()
                    activeId = id
                }

                val canSwitch = disconnected(state.status) && !autoSetupRunning &&
                    warpState !is WarpGenerationState.Generating &&
                    strategyState !is StrategyAutoSelectorState.Testing
                val networkKey = transport?.let { "${it.name}:${ssid.orEmpty()}" }
                val suggestedId = ssid?.let(profiles::assignedWifi) ?: transport?.let(profiles::assigned)
                LaunchedEffect(networkKey, automatic, assignmentRevision, manualNetwork, canSwitch) {
                    if (automatic && canSwitch && networkKey != manualNetwork && suggestedId != null) {
                        delay(900)
                        activate(suggestedId)
                    }
                }

                GoyDPITheme(themeMode = themeMode) {
                    MainNavigation(
                        dashboardViewModel = dashboard,
                        strategiesViewModel = strategies,
                        routesAndListsViewModel = views[RoutesAndListsViewModel::class.java],
                        tgMtprotoProxiesViewModel = views[TgMtprotoProxiesViewModel::class.java],
                        testsViewModel = views[TestsViewModel::class.java],
                        settingsViewModel = settings,
                        onRequireVpnPermission = { vpnPermission.launch(it) },
                        networkProfile = {
                            NetworkProfileControl(
                                profiles = allProfiles,
                                activeId = activeId,
                                canSwitch = canSwitch,
                                automatic = automatic,
                                network = transport,
                                wifiName = ssid,
                                wifiHint = wifiHint,
                                wifiProfile = ssid?.let(profiles::assignedWifi),
                                suggestedId = suggestedId,
                                assignments = ProfileNetwork.entries.associateWith(profiles::assigned),
                                onAutomatic = { enabled ->
                                    profiles.automatic = enabled
                                    manualNetwork = null
                                    automatic = enabled
                                },
                                onAssign = { network, id ->
                                    profiles.assign(network, id)
                                    manualNetwork = null
                                    assignmentRevision++
                                },
                                onReadWifi = {
                                    if (hasFineLocation()) readWifi()
                                    else wifiPermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION))
                                },
                                onAssignWifi = { id ->
                                    ssid?.let { profiles.assignWifi(it, id) }
                                    manualNetwork = null
                                    assignmentRevision++
                                },
                                onSelect = { id ->
                                    manualNetwork = networkKey
                                    activate(id)
                                },
                                onCreate = { name ->
                                    val id = profiles.create(name)
                                    allProfiles = profiles.all()
                                    manualNetwork = networkKey
                                    activate(id)
                                },
                                onRename = { name ->
                                    profiles.rename(activeId, name)
                                    allProfiles = profiles.all()
                                }
                            )
                        }
                    )
                }
            }
        }
    }

    private fun hasFineLocation() = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun currentWifiName(): String? {
        if (!hasFineLocation()) return null
        val manager = applicationContext.getSystemService(WifiManager::class.java) ?: return null
        return runCatching { manager.connectionInfo?.ssid }.getOrNull()
            ?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
