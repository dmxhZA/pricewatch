package app.pricewatch.ui.about

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import app.pricewatch.ui.common.appContainer
import app.pricewatch.ui.common.openInBrowser
import app.pricewatch.ui.format.Formatters
import app.pricewatch.ui.theme.PriceWatchTheme

/** What the About screen shows. */
data class AboutInfo(
  val versionName: String?,
  val versionCode: Long?,
  /** When the newest price on the watchlist was downloaded. */
  val pricesUpdatedAtMillis: Long?,
  /** When the portfolio's history was last recorded. */
  val historyUpdatedAtMillis: Long?,
  val historyUpdateHours: Int,
  val newsSource: String,
  val balanceCurrency: String,
)

@Composable
fun AboutRoute(onBack: () -> Unit) {
  val context = LocalContext.current
  val container = appContainer()
  val quotes by container.repository.quotes.collectAsState()
  val watchlist by container.watchlistStore.assets.collectAsState()
  val settings by container.settingsStore.settings.collectAsState()
  val historyUpdatedAt by container.settingsStore.balanceUpdatedAt.collectAsState(container.settingsStore.balanceUpdatedAtMillis)
  val packageInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
  val info =
    AboutInfo(
      versionName = packageInfo?.versionName,
      versionCode = packageInfo?.let { PackageInfoCompat.getLongVersionCode(it) },
      // Only what is on the watchlist: quotes of removed assets stay cached until the next start.
      pricesUpdatedAtMillis = watchlist.mapNotNull { quotes[it.id]?.fetchedAtMillis }.maxOrNull(),
      historyUpdatedAtMillis = historyUpdatedAt,
      historyUpdateHours = settings.balanceUpdateHours,
      newsSource = settings.newsSource.label,
      balanceCurrency = settings.balanceCurrency,
    )
  AboutScreen(info, onOpenLink = context::openInBrowser, onBack = onBack)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(info: AboutInfo, onOpenLink: (String) -> Unit, onBack: () -> Unit) {
  Scaffold(
    topBar = {
      TopAppBar(
        navigationIcon = {
          IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
        },
        title = { Text("About") },
      )
    }
  ) { innerPadding ->
    Column(Modifier.padding(innerPadding).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("PriceWatch", style = MaterialTheme.typography.headlineSmall)
        Text(
          listOfNotNull(info.versionName?.let { "Version $it" }, info.versionCode?.let { "build $it" }).joinToString(", ")
            .ifEmpty { "Version unknown" },
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Section("Last updates")
      Fact("Prices", info.pricesUpdatedAtMillis?.let { Formatters.moment(it) } ?: "Not downloaded yet")
      Fact("Portfolio history", info.historyUpdatedAtMillis?.let { Formatters.moment(it) } ?: "Not recorded yet")
      Fact(
        "Background updates",
        if (info.historyUpdateHours == 24) "Once a day, while online" else "Every ${info.historyUpdateHours} hours, while online",
      )

      Section("Data sources")
      Source("Crypto prices", "Coinbase Exchange public market data", "https://exchange.coinbase.com", onOpenLink)
      Source("Stocks, ETFs and forex", "Twelve Data, with your free API key", "https://twelvedata.com", onOpenLink)
      Source("News headlines", info.newsSource, null, onOpenLink)
      Source(
        "Exchange rates (into ${info.balanceCurrency})",
        "European Central Bank reference rates, via Frankfurter",
        "https://frankfurter.dev",
        onOpenLink,
      )

      Section("Privacy")
      Paragraph(
        "Your watchlist, holdings, settings and API key are stored only on this phone; the API key is encrypted. " +
          "The app sends only asset names or symbols and currency codes to the sources above, never your amounts."
      )

      Section("Disclaimer")
      Paragraph("Prices can be delayed and are for information only, not for trading decisions.")

      HorizontalDivider(Modifier.padding(top = 16.dp))
      TextButton(onClick = { onOpenLink(SOURCE_CODE) }, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
        Text("Source code on GitHub")
      }
    }
  }
}

@Composable
private fun Section(title: String) {
  Text(
    title,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
  )
}

@Composable
private fun Fact(label: String, value: String) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
    Text(value, style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
private fun Source(what: String, who: String, link: String?, onOpenLink: (String) -> Unit) {
  Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
    Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(who, style = MaterialTheme.typography.bodyLarge)
    if (link != null) {
      TextButton(onClick = { onOpenLink(link) }, contentPadding = PaddingValues(0.dp)) { Text(link.removePrefix("https://")) }
    }
  }
}

@Composable
private fun Paragraph(text: String) {
  Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
}

private const val SOURCE_CODE = "https://github.com/dmxhZA/pricewatch"

@Preview(showBackground = true, heightDp = 1100)
@Composable
private fun AboutPreview() {
  PriceWatchTheme {
    AboutScreen(
      AboutInfo("1.5", 6, 1_794_603_540_000L, 1_794_600_000_000L, 24, "Yahoo Finance", "USD"),
      onOpenLink = {},
      onBack = {},
    )
  }
}
