package app.pricewatch.data.export

import app.pricewatch.data.MarketRepository
import app.pricewatch.data.balance.BalanceRepository
import app.pricewatch.data.balance.BalanceUpdater
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Provider
import app.pricewatch.data.news.NewsSource
import app.pricewatch.data.store.Settings
import app.pricewatch.data.store.SettingsStore
import app.pricewatch.data.store.WatchlistStore
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** A backup turned into the app's types, ready to show and then apply. */
data class ImportPlan(
  val scope: BackupScope,
  val exportedAt: String?,
  /** Every asset of the backup's watchlist this app can show, in order. */
  val assets: List<Asset>,
  /** Of [assets], the ones not on the watchlist now. */
  val newAssets: List<Asset>,
  val sectionOrder: List<AssetGroup>,
  /** Null in a watchlist backup. */
  val settings: RestoredSettings?,
  val portfolio: RestoredPortfolio?,
  /** What could not be read, in words, for example "Asset XYZ (provider SOME_FUTURE_EXCHANGE)". */
  val skipped: List<String>,
)

data class RestoredSettings(
  val autoRefreshSeconds: Int,
  val newsSource: NewsSource,
  val balanceCurrency: String,
  val balanceUpdateHours: Int,
  val balanceParallelism: Int,
)

data class RestoredPortfolio(
  val heldAssets: List<Asset>,
  val holdings: Map<String, Double>,
  val changes: List<HoldingChangeRow>,
  val days: List<BalanceDayRow>,
)

/**
 * A restore that failed. With [partly] false nothing changed; otherwise the portfolio was already
 * replaced when the watchlist or settings could not be saved, and restoring again completes it.
 */
class RestoreException(val partly: Boolean, cause: Throwable) : Exception(cause)

/**
 * Restores backups. A watchlist backup adds the assets that are not listed yet and removes nothing;
 * a full backup replaces the watchlist, the settings (except the API key) and the portfolio.
 * Values a newer app wrote and this one does not know are skipped and reported, never fatal.
 */
class Importer(
  private val watchlist: WatchlistStore,
  private val settings: SettingsStore,
  private val balance: BalanceRepository,
  private val balanceUpdater: BalanceUpdater,
  private val repository: MarketRepository,
) {
  fun plan(file: ExportFile): ImportPlan {
    val skipped = mutableListOf<String>()
    val assets = file.watchlist.assets.mapNotNull { it.toAsset(skipped) }.distinctBy { it.id }
    val listed = watchlist.assets.value.mapTo(HashSet()) { it.id }
    val order =
      file.watchlist.sectionOrder.mapNotNull { name ->
        enumOrNull<AssetGroup>(name).also { if (it == null) skipped += "Section $name" }
      }
    return ImportPlan(
      scope = file.scope,
      exportedAt = file.exportedAt,
      assets = assets,
      newAssets = assets.filter { it.id !in listed },
      sectionOrder = order,
      settings = file.settings?.let { restoredSettings(it, skipped) },
      portfolio = file.portfolio?.let { restoredPortfolio(it, skipped) },
      skipped = skipped,
    )
  }

  /**
   * Applies [plan], every part saved before it returns. Throws [RestoreException] if something
   * cannot be saved. Runs to the end even if the caller is cancelled (the screen closed), so memory
   * and storage never disagree.
   */
  suspend fun apply(plan: ImportPlan): Int =
    withContext(NonCancellable) {
      when (plan.scope) {
        BackupScope.WATCHLIST -> restoreWatchlist(plan)
        BackupScope.ALL -> restoreAll(plan)
      }
    }

  /** Returns how many assets were added. */
  private suspend fun restoreWatchlist(plan: ImportPlan): Int {
    try {
      // Onto an empty watchlist (a new phone), the backup's section order comes along. Saved
      // first: once the list is filled, a retry would no longer see it empty.
      if (watchlist.assets.value.isEmpty() && plan.sectionOrder.isNotEmpty()) settings.setSectionOrder(plan.sectionOrder)
    } catch (e: Exception) {
      // The new order already shows; only saving it failed, and a retry saves it.
      throw RestoreException(partly = true, e)
    }
    // Read after the wait above, so a change made meanwhile is kept, and everything of the backup
    // missing now is added: also an asset removed since the preview.
    val current = watchlist.assets.value
    val added = plan.assets.filter { asset -> current.none { it.id == asset.id } }
    try {
      // The whole list is written even when nothing is new: a retry after a failed write must
      // still save what is already in memory.
      watchlist.replaceAll(current + added)
    } catch (e: Exception) {
      throw RestoreException(partly = true, e)
    }
    return added.size
  }

  /** No balance update runs meanwhile: it would value the restored portfolio with the old settings. */
  private suspend fun restoreAll(plan: ImportPlan): Int = balanceUpdater.whileIdle { replaceEverything(plan) }

  /** Returns how many assets the restored watchlist has. */
  private suspend fun replaceEverything(plan: ImportPlan): Int {
    // Never an empty stand-in: that would wipe the portfolio. The codec refuses such backups.
    val portfolio = plan.portfolio ?: throw RestoreException(partly = false, IllegalStateException("A full backup without a portfolio"))
    try {
      balance.replaceAll(portfolio.heldAssets, portfolio.holdings, portfolio.changes, portfolio.days)
    } catch (e: Exception) {
      throw RestoreException(partly = false, e)
    }
    try {
      watchlist.replaceAll(plan.assets)
      val restored = plan.settings
      if (restored != null) {
        settings.restore(
          restored.autoRefreshSeconds,
          restored.newsSource,
          plan.sectionOrder,
          restored.balanceCurrency,
          restored.balanceUpdateHours,
          restored.balanceParallelism,
        )
      } else if (plan.sectionOrder.isNotEmpty()) {
        settings.setSectionOrder(plan.sectionOrder)
      }
    } catch (e: Exception) {
      throw RestoreException(partly = true, e)
    }
    // Quotes and price history of assets no longer listed go; the rest download as usual.
    repository.retainOnly(plan.assets.mapTo(HashSet()) { it.id })
    return plan.assets.size
  }

  private fun restoredSettings(file: ExportSettings, skipped: MutableList<String>): RestoredSettings {
    val current = settings.settings.value
    fun <T> pick(name: String, value: T?, valid: (T) -> Boolean, default: T): T =
      when {
        value == null -> default
        valid(value) -> value
        else -> default.also { skipped += "Setting $name ($value)" }
      }
    val news = file.newsSource?.let { name -> enumOrNull<NewsSource>(name) ?: current.newsSource.also { skipped += "Setting news source ($name)" } }
    return RestoredSettings(
      autoRefreshSeconds = pick("automatic refresh", file.autoRefreshSeconds, { it in Settings.AUTO_REFRESH_CHOICES }, current.autoRefreshSeconds),
      newsSource = news ?: current.newsSource,
      balanceCurrency = pick("portfolio currency", file.balanceCurrency, { it in Settings.BALANCE_CURRENCIES }, current.balanceCurrency),
      balanceUpdateHours = pick("update frequency", file.balanceUpdateHours, { it in Settings.BALANCE_UPDATE_CHOICES }, current.balanceUpdateHours),
      balanceParallelism = pick("requests at a time", file.balanceParallelism, { it in Settings.BALANCE_PARALLELISM_RANGE }, current.balanceParallelism),
    )
  }

  private fun restoredPortfolio(file: ExportPortfolio, skipped: MutableList<String>): RestoredPortfolio {
    val held = file.heldAssets.mapNotNull { it.toAsset(skipped) }.distinctBy { it.id }
    val known = held.mapTo(HashSet()) { it.id }
    // Amounts only for assets this app can value; a balance day is a past value and always stays.
    // Two reasons to leave an amount out, reported apart: an asset this version can't show, or a
    // value that can't be right (none or negative, a bad date, the same day twice).
    val ofKnown = file.holdings.filter { it.assetId in known }
    val holdings = ofKnown.filter { it.quantity > 0 && it.quantity.isFinite() }.associate { it.assetId to it.quantity }
    val changesOfKnown = file.holdingChanges.filter { it.assetId in known }
    val changes =
      changesOfKnown
        .filter { it.quantity >= 0 && it.quantity.isFinite() && isDate(it.date) }
        .map { HoldingChangeRow(it.assetId, it.date, it.quantity) }
        .distinctBy { it.assetId to it.effectiveDate }
    val unknown = (file.holdings.size - ofKnown.size) + (file.holdingChanges.size - changesOfKnown.size)
    if (unknown > 0) skipped += "${entries(unknown, "holding entry", "holding entries")} of assets this version can't show"
    val damaged = (ofKnown.size - holdings.size) + (changesOfKnown.size - changes.size)
    if (damaged > 0) skipped += "${entries(damaged, "damaged holding entry", "damaged holding entries")}"
    val days =
      file.balanceDays
        .filter { isDate(it.date) && it.quantity.isFinite() && it.close.isFinite() && it.value?.isFinite() != false }
        .map { BalanceDayRow(it.date, it.assetId, it.quantity, it.close, it.currency, it.value, it.valueCurrency, it.provisional) }
        .distinctBy { it.date to it.assetId }
    if (days.size < file.balanceDays.size) skipped += entries(file.balanceDays.size - days.size, "damaged portfolio day", "damaged portfolio days")
    return RestoredPortfolio(held, holdings, changes, days)
  }

  private fun entries(count: Int, one: String, many: String) = if (count == 1) "1 $one" else "$count $many"

  private fun ExportAsset.toAsset(skipped: MutableList<String>): Asset? {
    val provider = enumOrNull<Provider>(provider)
    val type = enumOrNull<AssetType>(type)
    if (provider == null || type == null || symbol.isBlank()) {
      skipped += "Asset $symbol (${if (provider == null) "provider ${this.provider}" else "type ${this.type}"})"
      return null
    }
    val asset = Asset(provider = provider, symbol = symbol, name = name, type = type, exchange = exchange, currency = currency, label = label?.takeIf { it.isNotBlank() })
    val section = group?.let { enumOrNull<AssetGroup>(it) }
    if (group != null && section == null) skipped += "Section $group of $symbol (kept in ${asset.group.label})"
    return if (section != null) asset.copy(group = section) else asset
  }

  /**
   * A date the portfolio can work with. Far-off ones (year -999999999 parses) would have the
   * updater walk through every day since.
   */
  private fun isDate(text: String): Boolean =
    try {
      LocalDate.parse(text) in EARLIEST_DATE..LATEST_DATE
    } catch (_: DateTimeParseException) {
      false
    }

  private companion object {
    val EARLIEST_DATE: LocalDate = LocalDate.of(1970, 1, 1)
    val LATEST_DATE: LocalDate = LocalDate.of(2200, 12, 31)
  }

  private inline fun <reified E : Enum<E>> enumOrNull(name: String): E? = enumValues<E>().firstOrNull { it.name == name }
}
