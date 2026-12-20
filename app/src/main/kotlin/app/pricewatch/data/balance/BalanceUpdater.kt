package app.pricewatch.data.balance

import app.pricewatch.data.db.BalanceDao
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.source.MarketDataSource
import app.pricewatch.data.store.Settings
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** What an update did. */
data class BalanceUpdate(
  /** The first and last day written; null when nothing was owned. */
  val from: LocalDate?,
  val to: LocalDate?,
  /** Assets whose prices could not be fetched this time; the next update tries again. */
  val failed: List<Asset> = emptyList(),
  /** Currencies without an exchange rate into the balance currency; those holdings count as unknown. */
  val missingRates: Set<String> = emptySet(),
)

/**
 * Records the balance for every day since the last update: for each asset owned on any of those
 * days, its daily closes are fetched (at most [Settings.balanceParallelism] requests at a time),
 * converted into the balance currency and multiplied by the amount owned that day.
 */
class BalanceUpdater(
  private val balance: BalanceRepository,
  private val balanceDao: BalanceDao,
  sources: List<MarketDataSource>,
  private val rates: ExchangeRates,
  private val watchlist: () -> List<Asset>,
  private val settings: () -> Settings,
  private val onUpdated: (Long) -> Unit,
  private val ioDispatcher: CoroutineDispatcher,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val sources: Map<Provider, MarketDataSource> = sources.associateBy { it.provider }
  private val running = Mutex()

  /** Runs one update; a second caller waits for the first and then finds little left to do. */
  suspend fun update(): BalanceUpdate =
    running.withLock {
      val today = balance.today()
      val changes = balance.changes.value
      val firstChange = changes.minOfOrNull { LocalDate.parse(it.effectiveDate) } ?: return BalanceUpdate(null, null)
      // The last recorded day is done again: it may have been today, with prices still moving.
      val lastRecorded = balance.days.value.maxOfOrNull { LocalDate.parse(it.date) }
      val start = minOf(lastRecorded ?: firstChange, today).let { maxOf(it, firstChange) }
      val days = generateSequence(start) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.toList()

      val held = HoldingHistory(changes)
      val assets = watchlist().filter { asset -> days.any { held.on(asset.id, it) > 0.0 } }
      // A little earlier than needed, so the first days have a close to carry over weekends.
      val fetchFrom = start.minusDays(LOOKBACK_DAYS)
      val permits = Semaphore(settings().balanceParallelism.coerceIn(Settings.BALANCE_PARALLELISM_RANGE))
      val results =
        coroutineScope {
          assets
            .map { asset -> async { asset to runCatchingData { permits.withPermit { closesOf(asset, fetchFrom) } } } }
            .awaitAll()
        }
      val fetched = results.mapNotNull { (asset, result) -> result.getOrNull()?.let { asset to it } }
      val failed = results.filter { it.second.isFailure }.map { it.first }.toMutableList()

      val base = settings().balanceCurrency
      fun foreign(asset: Asset) = (ExchangeRates.normalize(asset.currency) ?: base) != base
      val ratesByDay =
        if (fetched.none { foreign(it.first) }) Result.success(emptyMap())
        else runCatchingData { rates.daily(base, fetchFrom, today) }
      // Without rates, holdings in other currencies keep what was recorded and are retried next time.
      val closes = if (ratesByDay.isSuccess) fetched else fetched.filterNot { foreign(it.first) }
      if (ratesByDay.isFailure) failed += fetched.filter { foreign(it.first) }.map { it.first }

      val rows = valueDays(days, closes, held, base, ratesByDay.getOrDefault(emptyMap()))
      val written = closes.map { it.first.id }
      withContext(ioDispatcher) {
        balanceDao.replaceFrom(start.toString(), written, rows.rows)
        balance.reloadDays()
      }
      if (written.isNotEmpty()) onUpdated(clock())
      BalanceUpdate(start, today, failed, rows.missingRates)
    }

  /**
   * Converts every recorded day into the balance currency again, after it changed in Settings. The
   * closes are stored, so only exchange rates are fetched: one request. Throws [DataException].
   */
  suspend fun convert(): Unit =
    running.withLock {
      val rows = balance.days.value
      if (rows.isEmpty()) return@withLock
      val base = settings().balanceCurrency
      val first = rows.minOf { LocalDate.parse(it.date) }
      val ratesByDay =
        if (rows.all { it.currency == base }) emptyMap() else rates.daily(base, first.minusDays(LOOKBACK_DAYS), balance.today())
      val rateDays = ratesByDay.keys.sorted()
      val converted =
        rows.map { row ->
          val day = LocalDate.parse(row.date)
          val perBase =
            if (row.currency == base) 1.0
            else (rateDays.lastOrNull { !it.isAfter(day) } ?: rateDays.firstOrNull())?.let { ratesByDay[it]?.get(row.currency) }
          row.copy(value = perBase?.let { row.quantity * row.close / it })
        }
      withContext(ioDispatcher) {
        balanceDao.upsert(converted)
        balance.reloadDays()
      }
    }

  private suspend fun closesOf(asset: Asset, from: LocalDate): List<Candle> {
    val source = sources[asset.provider] ?: throw DataException(ErrorKind.SERVER, "No source for ${asset.provider}")
    return source.dailyCloses(asset, from)
  }

  private inline fun <T> runCatchingData(block: () -> T): Result<T> =
    try {
      Result.success(block())
    } catch (e: CancellationException) {
      throw e
    } catch (e: DataException) {
      Result.failure(e)
    }

  internal class Valued(val rows: List<BalanceDayRow>, val missingRates: Set<String>)

  companion object {
    private const val LOOKBACK_DAYS = 10L

    /**
     * Each owned holding's value on each of [days]. A day without a bar or a rate (weekend, holiday)
     * uses the latest one before it. [rates] gives, per day, units of each currency per one [base].
     */
    internal fun valueDays(
      days: List<LocalDate>,
      closes: List<Pair<Asset, List<Candle>>>,
      held: HoldingHistory,
      base: String,
      rates: Map<LocalDate, Map<String, Double>>,
    ): Valued {
      val rateDays = rates.keys.sorted()
      val missing = mutableSetOf<String>()
      val rows = mutableListOf<BalanceDayRow>()
      for ((asset, candles) in closes) {
        val bars = candles.map { dateOf(it.timeMillis) to it.close }.sortedBy { it.first }
        val currency = ExchangeRates.normalize(asset.currency) ?: base
        for (day in days) {
          val quantity = held.on(asset.id, day)
          if (quantity <= 0.0) continue
          val close = bars.lastOrNull { !it.first.isAfter(day) }?.second ?: continue
          val perBase =
            if (currency == base) 1.0
            else (rateDays.lastOrNull { !it.isAfter(day) } ?: rateDays.firstOrNull())?.let { rates[it]?.get(currency) }
          if (perBase == null) missing += currency
          rows += BalanceDayRow(day.toString(), asset.id, quantity, close, currency, perBase?.let { quantity * close / it })
        }
      }
      return Valued(rows, missing)
    }

    /** Daily bars are stamped at 00:00 UTC of their date. */
    private fun dateOf(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
  }
}

/** The amount of each asset owned on any day, from the dated changes. */
class HoldingHistory(changes: List<HoldingChangeRow>) {
  private val byAsset =
    changes.groupBy { it.assetId }.mapValues { (_, rows) -> rows.map { LocalDate.parse(it.effectiveDate) to it.quantity }.sortedBy { it.first } }

  fun on(assetId: String, day: LocalDate): Double =
    byAsset[assetId]?.lastOrNull { !it.first.isAfter(day) }?.second ?: 0.0
}
