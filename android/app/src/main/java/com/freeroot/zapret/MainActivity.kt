package com.freeroot.zapret

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.freeroot.zapret.ui.navigation.MainNavigation
import com.freeroot.zapret.ui.theme.GoyDPITheme
import com.freeroot.zapret.ui.viewmodel.DashboardViewModel
import com.freeroot.zapret.ui.viewmodel.RoutesAndListsViewModel
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import com.freeroot.zapret.ui.viewmodel.StrategiesViewModel
import com.freeroot.zapret.ui.viewmodel.TestsViewModel
import com.freeroot.zapret.ui.viewmodel.TgMtprotoProxiesViewModel
import com.freeroot.zapret.ui.viewmodel.ViewModelFactory

class MainActivity : ComponentActivity() {

    private val dashboardViewModel: DashboardViewModel by viewModels { ViewModelFactory(this) }
    private val strategiesViewModel: StrategiesViewModel by viewModels { ViewModelFactory(this) }
    private val routesAndListsViewModel: RoutesAndListsViewModel by viewModels { ViewModelFactory(this) }
    private val testsViewModel: TestsViewModel by viewModels { ViewModelFactory(this) }
    private val settingsViewModel: SettingsViewModel by viewModels { ViewModelFactory(this) }
    private val tgMtprotoProxiesViewModel: TgMtprotoProxiesViewModel by viewModels { ViewModelFactory(this) }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            dashboardViewModel.startVpn(this)
        }
    }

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
            val themeMode by settingsViewModel.themeMode.collectAsState()

            GoyDPITheme(themeMode = themeMode) {
                MainNavigation(
                    dashboardViewModel = dashboardViewModel,
                    strategiesViewModel = strategiesViewModel,
                    routesAndListsViewModel = routesAndListsViewModel,
                    tgMtprotoProxiesViewModel = tgMtprotoProxiesViewModel,
                    testsViewModel = testsViewModel,
                    settingsViewModel = settingsViewModel,
                    onRequireVpnPermission = { prepareIntent ->
                        vpnPermissionLauncher.launch(prepareIntent)
                    }
                )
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
