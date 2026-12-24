package app.pricewatch.data.export

import app.pricewatch.data.balance.BalanceRepository
import app.pricewatch.data.model.Asset
import app.pricewatch.data.store.SettingsStore
import app.pricewatch.data.store.WatchlistStore
import java.time.Instant
import java.time.ZoneId

/** Takes what a backup holds from the stores, as they are in memory. Never the API key. */
class Exporter(
  private val watchlist: WatchlistStore,
  private val settings: SettingsStore,
  private val balance: BalanceRepository,
  private val appVersion: String?,
  private val clock: () -> Long = System::currentTimeMillis,
  private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
  fun snapshot(scope: BackupScope): ExportFile {
    val current = settings.settings.value
    val list = ExportWatchlist(watchlist.assets.value.map { it.toExport() }, current.sectionOrder.map { it.name })
    if (scope == BackupScope.WATCHLIST) return ExportFile(scope, appVersion, exportedAt(), list)
    val portfolio = balance.snapshot()
    return ExportFile(
      scope,
      appVersion,
      exportedAt(),
      list,
      settings =
        ExportSettings(
          autoRefreshSeconds = current.autoRefreshSeconds,
          newsSource = current.newsSource.name,
          balanceCurrency = current.balanceCurrency,
          balanceUpdateHours = current.balanceUpdateHours,
          balanceParallelism = current.balanceParallelism,
        ),
      portfolio =
        ExportPortfolio(
          heldAssets = portfolio.heldAssets.values.map { it.toExport(withPlace = false) },
          holdings = portfolio.holdings.map { (id, quantity) -> ExportHolding(id, quantity) },
          holdingChanges = portfolio.changes.map { ExportHoldingChange(it.assetId, it.effectiveDate, it.quantity) },
          balanceDays =
            portfolio.days.map {
              ExportBalanceDay(it.date, it.assetId, it.quantity, it.close, it.currency, it.value, it.valueCurrency, it.provisional)
            },
        ),
    )
  }

  /** A file name such as `pricewatch-watchlist-2026-12-23.zip`. */
  fun fileName(scope: BackupScope): String =
    "pricewatch-${scope.fileTag}-${Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate()}.zip"

  private fun exportedAt(): String = Instant.ofEpochMilli(clock()).toString()
}

internal fun Asset.toExport(withPlace: Boolean = true) =
  ExportAsset(
    provider = provider.name,
    symbol = symbol,
    name = name,
    type = type.name,
    exchange = exchange,
    currency = currency,
    label = label.takeIf { withPlace },
    group = group.name.takeIf { withPlace },
  )
