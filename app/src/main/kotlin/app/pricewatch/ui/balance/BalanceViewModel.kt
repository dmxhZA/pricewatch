package app.pricewatch.ui.balance

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pricewatch.data.MarketRepository
import app.pricewatch.data.balance.BalancePoint
import app.pricewatch.data.balance.BalanceRepository
import app.pricewatch.data.balance.BalanceUpdate
import app.pricewatch.data.balance.BalanceUpdater
import app.pricewatch.data.balance.ExchangeRates
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.Quote
import app.pricewatch.data.store.SettingsStore
import app.pricewatch.data.store.WatchlistStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Time spans the balance chart offers. */
enum class BalanceRange(val label: String, val days: Long?) {
  MONTH("1M", 31),
  QUARTER("3M", 92),
  YEAR("1Y", 366),
  ALL("All", null),
}

data class BalanceRow(
  val asset: Asset,
  /** The amount owned; null when none. */
  val quantity: Double?,
  /** What it is worth now in the balance currency; null when the price or exchange rate is unknown. */
  val value: Double?,
)

data class BalanceUiState(
  val currency: String = "USD",
  val rows: List<BalanceRow> = emptyList(),
  /** Today's total from current prices; null when nothing is owned or nothing could be priced. */
  val total: Double? = null,
  /** Owned assets whose value is unknown right now (no price or no exchange rate yet). */
  val unpriced: List<Asset> = emptyList(),
  /** Recorded days within [range], oldest first, in [historyCurrency]. */
  val history: List<BalancePoint> = emptyList(),
  /** How many days are recorded in all, whatever the range; the range choice needs two. */
  val recordedDays: Int = 0,
  /**
   * The currency [history] is in: [currency], except after a change of currency that could not be
   * converted yet.
   */
  val historyCurrency: String = currency,
  /** The user owns something, priced or not. */
  val hasHoldings: Boolean = false,
  val range: BalanceRange = BalanceRange.MONTH,
  val updating: Boolean = false,
  /** The last update run from this screen, to explain what it could not do. */
  val lastUpdate: BalanceUpdate? = null,
  val updateError: Boolean = false,
  /** The watchlist's section order, chosen by the user. */
  val sectionOrder: List<AssetGroup> = AssetGroup.entries,
) {
  /**
   * The rows by watchlist section, in the user's order, each in its watchlist order. Sections with
   * nothing in them are left out, as on the watchlist.
   */
  val sections: List<BalanceSection> =
    rows.groupBy { it.asset.group }.let { byGroup ->
      AssetGroup.completeOrder(sectionOrder).mapNotNull { group -> byGroup[group]?.let { BalanceSection(group, it) } }
    }
}

data class BalanceSection(val group: AssetGroup, val rows: List<BalanceRow>)

class BalanceViewModel(
  private val watchlist: WatchlistStore,
  private val market: MarketRepository,
  private val balance: BalanceRepository,
  private val updater: BalanceUpdater,
  private val exchangeRates: ExchangeRates,
  private val settings: SettingsStore,
) : ViewModel() {

  private val range = MutableStateFlow(BalanceRange.MONTH)
  /** Units of each currency per one balance currency, latest known; for today's values. */
  private val latestRates = MutableStateFlow(Rates("", emptyMap()))

  /** Units of each currency per one [base], latest known. Only used while [base] is the one chosen. */
  private data class Rates(val base: String, val perBase: Map<String, Double>)
  private val status = MutableStateFlow(Status())

  private data class Status(val updating: Boolean = false, val lastUpdate: BalanceUpdate? = null, val error: Boolean = false)

  val uiState: StateFlow<BalanceUiState> =
    combine(
        combine(watchlist.assets, balance.holdings, market.quotes, ::Triple),
        combine(balance.days, range, ::Pair),
        latestRates,
        status,
        settings.settings,
      ) { (assets, holdings, quotes), (days, range), latest, status, settings ->
        val currency = settings.balanceCurrency
        // Rates for another currency (just changed in Settings) would mislabel values; until the
        // new ones arrive, holdings in other currencies show no value.
        val rates = if (latest.base == currency) latest.perBase else emptyMap()
        val rows =
          assets.map { asset ->
            val quantity = holdings[asset.id]
            BalanceRow(asset, quantity, quantity?.let { valueNow(asset, it, quotes[asset.id], currency, rates) })
          }
        val owned = rows.filter { it.quantity != null }
        val history = BalanceRepository.totals(days)
        // Counted back from today, so "past month" means that even when recent days are missing.
        val cutoff = range.days?.let { balance.today().minusDays(it) }
        BalanceUiState(
          currency = currency,
          rows = rows,
          total = owned.mapNotNull { it.value }.takeIf { it.isNotEmpty() }?.sum(),
          unpriced = owned.filter { it.value == null }.map { it.asset },
          history = if (cutoff == null) history else history.filter { it.date.isAfter(cutoff) },
          recordedDays = history.size,
          // The history keeps its currency until a change of currency has been converted.
          historyCurrency = days.firstOrNull()?.valueCurrency ?: currency,
          hasHoldings = holdings.isNotEmpty(),
          range = range,
          updating = status.updating,
          lastUpdate = status.lastUpdate,
          updateError = status.error,
          sectionOrder = settings.sectionOrder,
        )
      }
      .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BalanceUiState())

  init {
    refreshPrices()
    // The portfolio tab stays alive while Settings is open: follow a change of currency.
    viewModelScope.launch {
      settings.settings.map { it.balanceCurrency }.distinctUntilChanged().collectLatest { loadRates(it) }
    }
  }

  fun selectRange(range: BalanceRange) {
    this.range.value = range
  }

  /** Saves what the user typed; returns false when it is not a number. Blank means none. */
  fun setAmount(asset: Asset, text: String): Boolean {
    val amount = parseAmount(text) ?: return false
    balance.setHolding(asset, amount)
    viewModelScope.launch { market.refresh(listOf(asset)) }
    return true
  }

  /** Records the balance for the days since the last update, now instead of on schedule. */
  fun updateNow() {
    if (status.value.updating) return
    status.update { it.copy(updating = true, error = false) }
    viewModelScope.launch {
      try {
        val update = updater.update()
        status.update { it.copy(lastUpdate = update) }
      } catch (e: DataException) {
        status.update { it.copy(error = true) }
      } finally {
        status.update { it.copy(updating = false) }
      }
    }
    refreshPrices()
  }

  private fun refreshPrices() {
    viewModelScope.launch {
      val held = balance.holdings.value.keys
      market.refresh(watchlist.assets.value.filter { it.id in held })
    }
    viewModelScope.launch { loadRates(settings.settings.value.balanceCurrency) }
  }

  private suspend fun loadRates(base: String) {
    val today = balance.today()
    try {
      // Downloaded, or the stored ones when offline.
      val perBase = withContext(Dispatchers.IO) { exchangeRates.latest(base, today) }
      // An answer for a currency no longer chosen is dropped.
      if (base == settings.settings.value.balanceCurrency) latestRates.value = Rates(base, perBase)
    } catch (_: DataException) {
      // Holdings in other currencies show no value until the rates can be read.
    }
  }

  companion object {
    /** "0.25", "0,25", " 12 " or "" (none). Null when it is not an amount. */
    fun parseAmount(text: String): Double? {
      val trimmed = text.trim().replace(',', '.')
      if (trimmed.isEmpty()) return 0.0
      return trimmed.toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() }
    }

    private fun valueNow(asset: Asset, quantity: Double, quote: Quote?, currency: String, rates: Map<String, Double>): Double? {
      val price = quote?.price ?: return null
      val own = ExchangeRates.normalize(quote.currency ?: asset.currency) ?: currency
      val perBase = if (own == currency) 1.0 else rates[own] ?: return null
      return quantity * price / perBase
    }
  }
}
