package app.pricewatch.ui.home

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.tooling.preview.Preview
import app.pricewatch.data.model.Asset
import app.pricewatch.ui.balance.BalanceRoute
import app.pricewatch.ui.balance.BalanceScreen
import app.pricewatch.ui.lock.PortfolioGate
import app.pricewatch.ui.preview.PreviewData
import app.pricewatch.ui.theme.PriceWatchTheme
import app.pricewatch.ui.watchlist.WatchlistScreen
import app.pricewatch.ui.watchlist.WatchlistRoute

/** The app's two equal tabs. */
enum class HomeTab(val label: String, val icon: ImageVector) {
  WATCHLIST("Watchlist", Icons.AutoMirrored.Filled.List),
  PORTFOLIO("Portfolio", Icons.Default.AccountBox),
}

/**
 * The app's home: the watchlist and the portfolio as tabs along the bottom. Each tab keeps its own
 * scroll position and state while the other one is shown.
 */
@Composable
fun HomeRoute(onAdd: () -> Unit, onOpen: (Asset) -> Unit, onSettings: () -> Unit) {
  var tab by rememberSaveable { mutableStateOf(HomeTab.WATCHLIST) }
  // Edit mode needs the whole screen for its arrows and buttons.
  var editing by remember { mutableStateOf(false) }
  val tabStates = rememberSaveableStateHolder()
  HomeScaffold(tab = tab, showTabs = !editing, onSelect = { tab = it }) { insets ->
    tabStates.SaveableStateProvider(tab.name) {
      when (tab) {
        HomeTab.WATCHLIST ->
          WatchlistRoute(
            onAdd = onAdd,
            onOpen = onOpen,
            onSettings = onSettings,
            onEditingChange = { editing = it },
            contentWindowInsets = insets,
          )
        HomeTab.PORTFOLIO -> PortfolioGate(insets) { BalanceRoute(onSettings = onSettings, contentWindowInsets = insets) }
      }
    }
  }
}

/**
 * The tab bar along the bottom, around [content]. [content] gets the window insets its own screen
 * should still apply: with the tabs shown, the bottom one is theirs.
 */
@Composable
fun HomeScaffold(tab: HomeTab, showTabs: Boolean, onSelect: (HomeTab) -> Unit, content: @Composable (WindowInsets) -> Unit) {
  Scaffold(
    // The tabs and the screens inside handle the system bars themselves.
    contentWindowInsets = WindowInsets(0),
    bottomBar = {
      if (showTabs) {
        NavigationBar {
          HomeTab.entries.forEach { item ->
            NavigationBarItem(
              selected = item == tab,
              onClick = { onSelect(item) },
              icon = { Icon(item.icon, contentDescription = null) },
              label = { Text(item.label) },
            )
          }
        }
      }
    },
  ) { padding ->
    val insets =
      if (showTabs) ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
      else ScaffoldDefaults.contentWindowInsets
    Box(Modifier.padding(padding)) { content(insets) }
  }
}

@Preview(showBackground = true, heightDp = 760)
@Composable
private fun HomeWatchlistPreview() {
  PriceWatchTheme {
    HomeScaffold(HomeTab.WATCHLIST, showTabs = true, onSelect = {}) { insets ->
      WatchlistScreen(PreviewData.watchlist, {}, {}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _, _ -> }, {}, contentWindowInsets = insets)
    }
  }
}

@Preview(showBackground = true, heightDp = 760)
@Composable
private fun HomePortfolioDarkPreview() {
  PriceWatchTheme(darkTheme = true) {
    HomeScaffold(HomeTab.PORTFOLIO, showTabs = true, onSelect = {}) { insets ->
      BalanceScreen(PreviewData.balance, {}, { _, _ -> true }, {}, {}, insets)
    }
  }
}
