package app.pricewatch.ui.balance

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChartRange
import app.pricewatch.ui.common.ChangeLabel
import app.pricewatch.ui.common.appContainer
import app.pricewatch.ui.common.tabular
import app.pricewatch.ui.detail.PriceChart
import app.pricewatch.ui.format.Formatters
import app.pricewatch.ui.preview.PreviewData
import app.pricewatch.ui.theme.PriceWatchTheme
import java.time.ZoneOffset

@Composable
fun BalanceRoute(onSettings: () -> Unit, contentWindowInsets: WindowInsets = ScaffoldDefaults.contentWindowInsets) {
  val container = appContainer()
  val viewModel = viewModel {
    BalanceViewModel(
      container.watchlistStore,
      container.repository,
      container.balance,
      container.balanceUpdater,
      container.exchangeRates,
      container.settingsStore,
    )
  }
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  BalanceScreen(state, viewModel::selectRange, viewModel::setAmount, viewModel::updateNow, onSettings, contentWindowInsets)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BalanceScreen(
  state: BalanceUiState,
  onSelectRange: (BalanceRange) -> Unit,
  onAmountChange: (app.pricewatch.data.model.Asset, String) -> Boolean,
  onUpdateNow: () -> Unit,
  onSettings: () -> Unit,
  contentWindowInsets: WindowInsets = ScaffoldDefaults.contentWindowInsets,
) {
  Scaffold(
    contentWindowInsets = contentWindowInsets,
    topBar = {
      TopAppBar(
        title = { Text("Portfolio") },
        actions = { IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, contentDescription = "Settings") } },
      )
    },
  ) { innerPadding ->
    Column(Modifier.padding(innerPadding).fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
      Total(state)
      if (state.recordedDays >= 2) {
        Chart(state, onSelectRange)
      } else if (state.hasHoldings) {
        Note("The chart starts once the balance has been recorded on two days. It is updated in the background; Update now records today.")
      }
      UpdateStatus(state, onUpdateNow)
      HorizontalDivider(Modifier.padding(top = 8.dp))
      Text(
        "What you own",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
      )
      if (state.rows.isEmpty()) Note("Add assets to your watchlist first, then enter how much of each you own here.")
      // Grouped and ordered as on the watchlist.
      // Keyed by section and asset: when the order changes, a half-typed amount stays with its asset.
      state.sections.forEach { section ->
        key(section.group) {
          SectionLabel(section.group.label)
          section.rows.forEach { row -> key(row.asset.id) { AmountRow(row, state.currency, onAmountChange) } }
        }
      }
    }
  }
}

/** A watchlist section's name, under "What you own". */
@Composable
private fun SectionLabel(text: String) {
  Text(
    text,
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 2.dp).semantics { heading() },
  )
}

@Composable
private fun Total(state: BalanceUiState) {
  Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
    if (state.total == null) {
      if (state.hasHoldings) {
        // Amounts are saved, but nothing can be valued yet.
        Text("Your balance can't be worked out yet.", style = MaterialTheme.typography.bodyLarge)
        Note("No price or exchange rate yet for ${state.unpriced.joinToString { it.symbol }}. Try Update now when you're online.", padded = false)
      } else {
        Text("Enter how much you own of each asset below to see your balance.", style = MaterialTheme.typography.bodyLarge)
      }
      return
    }
    Row(verticalAlignment = Alignment.Bottom) {
      Text(Formatters.price(state.total), style = MaterialTheme.typography.displaySmall.tabular, fontWeight = FontWeight.SemiBold)
      Text(
        " ${state.currency}",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 6.dp),
      )
    }
    val first = state.history.firstOrNull()?.total
    // A change is only meaningful when the history is in the same currency as today's total.
    if (first != null && first > 0 && state.history.size >= 2 && state.historyCurrency == state.currency) {
      val change = state.total - first
      ChangeLabel(change, change / first * 100, state.total, type = null, suffix = rangeDescription(state.range))
    }
    if (state.unpriced.isNotEmpty()) {
      Note("Not counted yet, no price or exchange rate: ${state.unpriced.joinToString { it.symbol }}.", padded = false)
    }
  }
}

@Composable
private fun Chart(state: BalanceUiState, onSelectRange: (BalanceRange) -> Unit) {
  Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    BalanceRange.entries.forEach { range ->
      FilterChip(selected = range == state.range, onClick = { onSelectRange(range) }, label = { Text(range.label) })
    }
  }
  if (state.historyCurrency != state.currency) {
    Note("History is shown in ${state.historyCurrency} until it can be converted to ${state.currency}; that needs a connection.")
  }
  if (state.history.size < 2) {
    Note("Too few days recorded in this range to draw a chart; choose a longer one.")
    return
  }
  var selected by rememberSaveable { mutableStateOf<Int?>(null) }
  val candles =
    state.history.map {
      val millis = it.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
      Candle(millis, it.total, it.total, it.total, it.total)
    }
  val selectedPoint = selected?.let { state.history.getOrNull(it) }
  Box(Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
    if (selectedPoint != null) {
      Text(
        "${Formatters.price(selectedPoint.total)} ${state.historyCurrency} · ${selectedPoint.date}",
        style = MaterialTheme.typography.bodyMedium.tabular,
      )
    }
  }
  Box(Modifier.fillMaxWidth().height(220.dp).padding(horizontal = 16.dp)) {
    PriceChart(
      candles = candles,
      // Days, not times: these ranges label the axis with dates.
      range = if (state.range == BalanceRange.MONTH || state.range == BalanceRange.QUARTER) ChartRange.QUARTER else ChartRange.YEAR,
      type = null,
      selectedIndex = selected,
      onSelect = { selected = it },
      surface = MaterialTheme.colorScheme.background,
      modifier = Modifier.fillMaxSize(),
      title = "Balance chart, ${state.range.label}, in ${state.historyCurrency}",
    )
  }
}

@Composable
private fun UpdateStatus(state: BalanceUiState, onUpdateNow: () -> Unit) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(
      if (state.updating) "Updating…" else "",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.weight(1f),
    )
    // Also when nothing can be valued yet: the update is what fetches missing prices and rates.
    OutlinedButton(onClick = onUpdateNow, enabled = !state.updating && (state.hasHoldings || state.recordedDays > 0)) {
      Text("Update now")
    }
  }
  val update = state.lastUpdate
  when {
    state.updateError -> Note("The update could not finish. It is tried again on schedule.")
    update != null && update.failed.isNotEmpty() ->
      Note("Prices for ${update.failed.joinToString { it.symbol }} could not be fetched; the next update tries again.")
    update != null && update.missingRates.isNotEmpty() ->
      Note("No exchange rate for ${update.missingRates.joinToString()}, so those holdings are left out of the history.")
  }
}

@Composable
private fun AmountRow(row: BalanceRow, currency: String, onAmountChange: (app.pricewatch.data.model.Asset, String) -> Boolean) {
  // The field owns its text so typing "0." or "0,2" is never rewritten.
  var text by rememberSaveable(row.asset.id) { mutableStateOf(row.quantity?.let(::plain).orEmpty()) }
  var invalid by rememberSaveable(row.asset.id) { mutableStateOf(false) }
  // The amount this field last saved. When the holding changes some other way (the asset was
  // removed meanwhile, say), the field shows the new amount instead of old text.
  var saved by rememberSaveable(row.asset.id) { mutableStateOf(row.quantity) }
  LaunchedEffect(row.quantity) {
    if (row.quantity != saved) {
      text = row.quantity?.let(::plain).orEmpty()
      invalid = false
      saved = row.quantity
    }
  }
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
      Text(row.asset.symbol, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
      Text(
        row.value?.let { "${Formatters.price(it)} $currency" } ?: row.asset.displayName,
        style = MaterialTheme.typography.bodySmall.tabular,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    OutlinedTextField(
      value = text,
      onValueChange = {
        text = it
        invalid = !onAmountChange(row.asset, it)
        if (!invalid) saved = BalanceViewModel.parseAmount(it)?.takeIf { amount -> amount > 0 }
      },
      placeholder = { Text("0") },
      label = { Text("Amount") },
      isError = invalid,
      supportingText = if (invalid) ({ Text("Not a number") }) else null,
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
      textStyle = MaterialTheme.typography.bodyLarge.tabular,
      modifier = Modifier.width(150.dp),
    )
  }
}

@Composable
private fun Note(text: String, padded: Boolean = true) {
  Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = if (padded) Modifier.padding(horizontal = 16.dp, vertical = 6.dp) else Modifier.padding(top = 4.dp),
  )
}

private fun rangeDescription(range: BalanceRange) =
  when (range) {
    BalanceRange.MONTH -> "past month"
    BalanceRange.QUARTER -> "past 3 months"
    BalanceRange.YEAR -> "past year"
    BalanceRange.ALL -> "since you started"
  }

/** An amount without trailing zeros or exponent: 0.25, 12, 0.00001. */
private fun plain(value: Double): String = java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

@Preview(showBackground = true, heightDp = 900)
@Composable
private fun BalancePreview() {
  PriceWatchTheme { BalanceScreen(PreviewData.balance, {}, { _, _ -> true }, {}, {}) }
}

@Preview(showBackground = true, heightDp = 600)
@Composable
private fun BalanceEmptyDarkPreview() {
  PriceWatchTheme(darkTheme = true) {
    BalanceScreen(PreviewData.balance.copy(
        rows = PreviewData.balance.rows.map { it.copy(quantity = null, value = null) },
        total = null,
        history = emptyList(),
        recordedDays = 0,
        hasHoldings = false,
      ), {}, { _, _ -> true }, {}, {})
  }
}
