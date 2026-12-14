package app.paper15.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.paper15.R
import app.paper15.ui.components.Hairline
import app.paper15.ui.screens.AutoScreen
import app.paper15.ui.screens.BacktestScreen
import app.paper15.ui.screens.BacktestViewModel
import app.paper15.ui.screens.MarketScreen
import app.paper15.ui.screens.SettingsScreen
import app.paper15.ui.screens.StatsScreen
import app.paper15.ui.theme.P

enum class Tab(val label: String, val icon: Int) {
    MARKET("Market", R.drawable.nav_market),
    AUTO("Auto", R.drawable.nav_auto),
    STATS("Stats", R.drawable.nav_stats),
    SETTINGS("Settings", R.drawable.nav_settings),
}

@Composable
fun AppRoot(vm: MainViewModel, requestNotifications: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.MARKET) }
    var backtest by rememberSaveable { mutableStateOf(false) }
    val snack = remember { SnackbarHostState() }
    val btVm: BacktestViewModel = viewModel()

    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }
    BackHandler(enabled = backtest) { backtest = false }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (!backtest) {
                Column {
                    Hairline()
                    NavigationBar(containerColor = MaterialTheme.colorScheme.background, tonalElevation = 0.dp) {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = { Icon(painterResource(t.icon), null, Modifier.size(22.dp)) },
                                label = { Text(t.label, style = MaterialTheme.typography.labelMedium) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.onSurface,
                                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                    unselectedIconColor = P.palette.muted,
                                    unselectedTextColor = P.palette.muted,
                                    indicatorColor = Color.Transparent,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            if (backtest) {
                BacktestScreen(btVm, vm, onBack = { backtest = false })
            } else {
                when (tab) {
                    Tab.MARKET -> MarketScreen(vm)
                    Tab.AUTO -> AutoScreen(vm, requestNotifications, openBacktest = { backtest = true })
                    Tab.STATS -> StatsScreen(vm, openBacktest = { backtest = true })
                    Tab.SETTINGS -> SettingsScreen(vm, requestNotifications)
                }
            }
        }
    }
}
