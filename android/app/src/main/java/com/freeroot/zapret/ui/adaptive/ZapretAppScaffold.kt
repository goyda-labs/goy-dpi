package com.freeroot.zapret.ui.adaptive

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.freeroot.zapret.ui.navigation.MainNavigation
import com.freeroot.zapret.ui.viewmodel.DashboardViewModel
import com.freeroot.zapret.ui.viewmodel.RoutesAndListsViewModel
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import com.freeroot.zapret.ui.viewmodel.StrategiesViewModel
import com.freeroot.zapret.ui.viewmodel.TestsViewModel
import com.freeroot.zapret.ui.viewmodel.TgMtprotoProxiesViewModel

@Composable
fun ZapretAppScaffold(
    dashboardViewModel: DashboardViewModel,
    strategiesViewModel: StrategiesViewModel,
    routesAndListsViewModel: RoutesAndListsViewModel,
    tgMtprotoProxiesViewModel: TgMtprotoProxiesViewModel,
    testsViewModel: TestsViewModel,
    settingsViewModel: SettingsViewModel,
    onRequireVpnPermission: (android.content.Intent) -> Unit,
    modifier: Modifier = Modifier
) {
    MainNavigation(
        dashboardViewModel = dashboardViewModel,
        strategiesViewModel = strategiesViewModel,
        routesAndListsViewModel = routesAndListsViewModel,
        tgMtprotoProxiesViewModel = tgMtprotoProxiesViewModel,
        testsViewModel = testsViewModel,
        settingsViewModel = settingsViewModel,
        onRequireVpnPermission = onRequireVpnPermission,
        modifier = modifier
    )
}
