package com.freeroot.zapret

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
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
import com.freeroot.zapret.data.local.NetworkProfiles
import com.freeroot.zapret.data.model.ConnectionStatus
import com.freeroot.zapret.engine.vpn.WarpGenerationState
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
            key(activeId) {
                val views = remember { ViewModelProvider(this, ViewModelFactory(this, activeId)) }
                val dashboard = views[DashboardViewModel::class.java]
                val settings = views[SettingsViewModel::class.java]
                val themeMode by settings.themeMode.collectAsState()
                val state by dashboard.connectionState.collectAsState()
                val autoSetupRunning by settings.autoSetupRunning.collectAsState()
                val warpState by settings.warpState.collectAsState()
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
                        settings.warpState.value is WarpGenerationState.Generating) return
                    profiles.activate(id)
                    viewModelStore.clear()
                    activeId = id
                }

                GoyDPITheme(themeMode = themeMode) {
                    MainNavigation(
                        dashboardViewModel = dashboard,
                        strategiesViewModel = views[StrategiesViewModel::class.java],
                        routesAndListsViewModel = views[RoutesAndListsViewModel::class.java],
                        tgMtprotoProxiesViewModel = views[TgMtprotoProxiesViewModel::class.java],
                        testsViewModel = views[TestsViewModel::class.java],
                        settingsViewModel = settings,
                        onRequireVpnPermission = { vpnPermission.launch(it) },
                        networkProfile = {
                            NetworkProfileControl(
                                profiles = allProfiles,
                                activeId = activeId,
                                canSwitch = disconnected(state.status) && !autoSetupRunning &&
                                    warpState !is WarpGenerationState.Generating,
                                onSelect = ::activate,
                                onCreate = { name ->
                                    val id = profiles.create(name)
                                    allProfiles = profiles.all()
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

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
