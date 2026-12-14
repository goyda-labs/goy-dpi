package com.freeroot.zapret.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.freeroot.zapret.ui.dashboard.OverviewScreen
import com.freeroot.zapret.ui.routes.RoutesAndListsScreen
import com.freeroot.zapret.ui.settings.SettingsScreen
import com.freeroot.zapret.ui.strategies.StrategiesScreen
import com.freeroot.zapret.ui.tests.TestsScreen
import com.freeroot.zapret.ui.tgproxy.TgMtprotoProxiesScreen
import com.freeroot.zapret.ui.viewmodel.DashboardViewModel
import com.freeroot.zapret.ui.viewmodel.RoutesAndListsViewModel
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import com.freeroot.zapret.ui.viewmodel.StrategiesViewModel
import com.freeroot.zapret.ui.viewmodel.TestsViewModel
import com.freeroot.zapret.ui.viewmodel.TgMtprotoProxiesViewModel

data class NavDestinationItem(
    val route: String,
    val title: String,
    val icon: ImageVector
)

@Composable
fun MainNavigation(
    dashboardViewModel: DashboardViewModel,
    strategiesViewModel: StrategiesViewModel,
    routesAndListsViewModel: RoutesAndListsViewModel,
    tgMtprotoProxiesViewModel: TgMtprotoProxiesViewModel,
    testsViewModel: TestsViewModel,
    settingsViewModel: SettingsViewModel,
    onRequireVpnPermission: (android.content.Intent) -> Unit,
    modifier: Modifier = Modifier,
    networkProfile: @Composable () -> Unit = {}
) {
    val configuration = LocalConfiguration.current
    val isWideScreen = configuration.screenWidthDp >= 600

    var selectedIndex by remember { mutableIntStateOf(0) }

    val destinations = listOf(
        NavDestinationItem("overview", "Обзор", Icons.Rounded.Shield),
        NavDestinationItem("strategies", "Стратегии", Icons.Rounded.Tune),
        NavDestinationItem("routes", "Маршруты", Icons.AutoMirrored.Rounded.AltRoute),
        NavDestinationItem("tg_proxies", "Telegram", Icons.AutoMirrored.Rounded.Send),
        NavDestinationItem("tests", "Тесты", Icons.Rounded.Speed),
        NavDestinationItem("settings", "Настройки", Icons.Rounded.Settings)
    )

    if (isWideScreen) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = modifier.fillMaxSize()
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) {
                    Spacer(modifier = Modifier.height(16.dp))
                    destinations.forEachIndexed { index, dest ->
                        val isSelected = selectedIndex == index
                        NavigationRailItem(
                            selected = isSelected,
                            onClick = { selectedIndex = index },
                            icon = { Icon(imageVector = dest.icon, contentDescription = dest.title) },
                            label = { Text(dest.title, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    when (selectedIndex) {
                        0 -> OverviewScreen(
                            viewModel = dashboardViewModel,
                            testsViewModel = testsViewModel,
                            onRequireVpnPermission = onRequireVpnPermission,
                            autoSetup = {
                                networkProfile()
                                AutoSetupControl(settingsViewModel, strategiesViewModel, routesAndListsViewModel)
                            }
                        )
                        1 -> StrategiesScreen(viewModel = strategiesViewModel)
                        2 -> RoutesAndListsScreen(viewModel = routesAndListsViewModel)
                        3 -> TgMtprotoProxiesScreen(viewModel = tgMtprotoProxiesViewModel)
                        4 -> TestsScreen(viewModel = testsViewModel)
                        5 -> SettingsScreen(viewModel = settingsViewModel)
                    }
                }
            }
        }
    } else {
        Scaffold(
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().navigationBarsPadding().selectableGroup()) {
                        destinations.forEachIndexed { index, dest ->
                            val isSelected = selectedIndex == index
                            val color = if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(64.dp)
                                    .selectable(isSelected, role = Role.Tab) { selectedIndex = index },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
                            ) {
                                Icon(dest.icon, contentDescription = null, tint = color, modifier = Modifier.size(24.dp))
                                Text(dest.title, color = color, fontSize = 8.sp, letterSpacing = 0.sp, maxLines = 1)
                            }
                        }
                    }
                }
            },
            modifier = modifier
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                when (selectedIndex) {
                    0 -> OverviewScreen(
                        viewModel = dashboardViewModel,
                        testsViewModel = testsViewModel,
                        onRequireVpnPermission = onRequireVpnPermission,
                        autoSetup = {
                            networkProfile()
                            AutoSetupControl(settingsViewModel, strategiesViewModel, routesAndListsViewModel)
                        }
                    )
                    1 -> StrategiesScreen(viewModel = strategiesViewModel)
                    2 -> RoutesAndListsScreen(viewModel = routesAndListsViewModel)
                    3 -> TgMtprotoProxiesScreen(viewModel = tgMtprotoProxiesViewModel)
                    4 -> TestsScreen(viewModel = testsViewModel)
                    5 -> SettingsScreen(viewModel = settingsViewModel)
                }
            }
        }
    }
}
