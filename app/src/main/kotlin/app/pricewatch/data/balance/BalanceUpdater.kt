package app.pricewatch.data.balance

import android.database.SQLException
import app.pricewatch.data.db.BalanceDao
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.history.DailyBars
import app.pricewatch.data.history.PriceHistory
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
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
  /** The first and last day written; null when nothing was ever owned. */
  val from: LocalDate?,
  val to: LocalDate?,
  /** Assets whose prices could not be fetched this time; the next update tries again. */
  val failed: List<Asset> = emptyList(),
  /** Currencies without an exchange rate into the history's currency; those holdings count as unknown. */
  val missingRates: Set<String> = emptySet(),
)

/**
 * Records the balance for every day it is missing, up to today: for each asset owned on any of
 * those days, its daily closes are fetched (at most [Settings.balanceParallelism] requests at a
 * time), converted into the history's currency and multiplied by the amount owned that day.
 *
 * Every day from an asset's first purchase on gets a row for it, with value 0 once it is sold, so
 * the history shows the balance falling to zero and a later update can tell which days are done.
 */
class BalanceUpdater(
  private val balance: BalanceRepository,
  private val balanceDao: BalanceDao,
  /** Daily closes come from the stored price history, which the charts share. */
  private val history: PriceHistory,
  private val rates: ExchangeRates,
  private val settings: () -> Settings,
  private val onUpdated: (Long) -> Unit,
  private val ioDispatcher: CoroutineDispatcher,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val running = Mutex()

  /** Runs [block] while no update or conversion is running, for replacing the portfolio. */
  suspend fun <T> whileIdle(block: suspend () -> T): T = running.withLock { block() }

  /**
   * Runs one update; a second caller waits for the first and then finds little left to do. Throws
   * [DataException] only when the results cannot be saved.
   */
  suspend fun update(): BalanceUpdate {
    val update =
      running.withLock {
        val today = balance.today()
        val held = HoldingHistory(balance.changes.value)
        val assets = balance.heldAssets.value
        val recordedRows = balance.days.value.associateBy { it.date to it.assetId }
        // A day still lacking an exchange rate, or recorded with an amount since changed, counts as
        // missing, so it is done again whatever the other assets' days say.
        val recorded = recordedRows.filterValues { done(it, held, today) }.keys
        val lastRecorded = balance.days.value.maxOfOrNull { LocalDate.parse(it.date) }
        // From when each asset counts: its first purchase, or its first recorded day if earlier (a
        // purchase undone the same day leaves only the record).
        val firstRecorded =
          balance.days.value.groupBy { it.assetId }.mapValues { (_, rows) -> rows.minOf { LocalDate.parse(it.date) } }
        val owned: Map<String, LocalDate> =
          assets.keys.mapNotNull { id -> listOfNotNull(held.firstHeld(id), firstRecorded[id]).minOrNull()?.let { id to it } }.toMap()
        // The earliest day any asset still lacks, and the last recorded day again: it may have
        // been today, with prices still moving.
        val earliestMissing =
          owned.mapNotNull { (id, since) -> daysBetween(since, today).firstOrNull { (it.toString() to id) !in recorded } }.minOrNull()
        val start = listOfNotNull(earliestMissing, lastRecorded).minOrNull() ?: return@withLock BalanceUpdate(null, null)
        val days = daysBetween(start, today)

        // Assets needing a row on some day: owned then, or sold earlier (a zero row).
        val targets = assets.values.filter { asset -> owned[asset.id]?.let { !it.isAfter(today) } == true }
        val toPrice = targets.filter { asset -> days.any { held.on(asset.id, it) > 0.0 } }
        val zeroOnly = targets - toPrice.toSet()

        // A little earlier than needed, so the first days have a close to carry over weekends.
        val fetchFrom = start.minusDays(LOOKBACK_DAYS)
        val permits = Semaphore(settings().balanceParallelism.coerceIn(Settings.BALANCE_PARALLELISM_RANGE))
        val results =
          coroutineScope {
            toPrice.map { asset -> async { asset to runCatchingData { permits.withPermit { closesOf(asset, fetchFrom) } } } }.awaitAll()
          }
        // No bars at all values nothing; that must not replace what was recorded.
        val fetched = results.mapNotNull { (asset, result) -> result.getOrNull()?.takeIf { it.candles.isNotEmpty() }?.let { asset to it } }
        val failed = toPrice.filter { asset -> fetched.none { it.first == asset } }.toMutableList()
        // A day recorded with a price but not settled (still running when recorded, or held in a
        // different amount since) is only settled by a fresh answer. If the provider's answer starts
        // after it, the stored close may be an unfinished one: keep what is recorded and try again.
        val partial =
          fetched.filter { (asset, bars) ->
            val freshFrom = bars.freshFromMillis?.let(::dateOf)
            days.any { day ->
              val row = recordedRows[day.toString() to asset.id]
              (freshFrom == null || day.isBefore(freshFrom)) &&
                held.on(asset.id, day) > 0.0 &&
                row != null &&
                row.close > 0.0 &&
                !done(row, held, today)
            }
          }
        failed += partial.map { it.first }
        val usable = (fetched - partial.toSet()).map { (asset, bars) -> asset to bars.candles }

        val base = balance.historyCurrency(settings().balanceCurrency)
        fun foreign(asset: Asset) = (ExchangeRates.normalize(asset.currency) ?: base) != base
        val ratesByDay =
          if (usable.none { foreign(it.first) }) Result.success(emptyMap())
          else runCatchingData { rates.daily(base, fetchFrom, today) }
        // Without rates, holdings in other currencies keep what was recorded and are retried next time.
        val priced = if (ratesByDay.isSuccess) usable else usable.filterNot { foreign(it.first) }
        if (ratesByDay.isFailure) failed += usable.filter { foreign(it.first) }.map { it.first }

        val valued =
          valueDays(
            days,
            priced + zeroOnly.map { it to emptyList() },
            held,
            owned,
            base,
            ratesByDay.getOrDefault(emptyMap()),
            today,
          )
        val written = (priced.map { it.first } + zeroOnly).map { it.id }
        // Assets whose prices failed still get their days after a sale set to zero; their other
        // recorded days stay as they are for the retry.
        val zeroDays =
          valueDays(days, failed.map { it to emptyList() }, held, owned, base, emptyMap(), today).rows.filter { it.quantity == 0.0 }
        saving {
          balanceDao.replaceFrom(start.toString(), written, valued.rows + zeroDays)
          balance.reloadDays()
        }
        if (written.isNotEmpty()) onUpdated(clock())
        BalanceUpdate(start, today, failed, valued.missingRates)
      }
    // A change of currency that could not be converted earlier is tried again.
    if (balance.historyCurrency(settings().balanceCurrency) != settings().balanceCurrency) {
      try {
        convert()
      } catch (_: DataException) {
        // Tried again after the next update.
      }
    }
    return update
  }

  /**
   * Converts every recorded day into the balance currency chosen in Settings. The closes are
   * stored, so only exchange rates are fetched: one request. Until it succeeds, the history stays
   * in its old currency and says so. Throws [DataException].
   */
  suspend fun convert(): Unit =
    running.withLock {
      val base = settings().balanceCurrency
      val rows = balance.days.value
      if (rows.all { it.valueCurrency == base }) return@withLock
      val first = rows.minOf { LocalDate.parse(it.date) }
      val ratesByDay =
        if (rows.all { it.currency == base || it.quantity == 0.0 }) emptyMap()
        else rates.daily(base, first.minusDays(LOOKBACK_DAYS), balance.today())
      val rateDays = ratesByDay.keys.sorted()
      fun rateOn(day: LocalDate, currency: String): Double? =
        (rateDays.lastOrNull { !it.isAfter(day) } ?: rateDays.firstOrNull())?.let { ratesByDay[it]?.get(currency) }
      // All or nothing: with a rate missing, the history keeps its values and currency, and the
      // conversion is tried again later.
      val missing =
        rows.filter { it.quantity != 0.0 && it.close != 0.0 && it.currency != base }
          .mapNotNullTo(HashSet()) { row -> row.currency.takeIf { rateOn(LocalDate.parse(row.date), it) == null } }
      if (missing.isNotEmpty()) throw DataException(ErrorKind.SERVER, "No exchange rate for ${missing.joinToString()} into $base")
      val converted =
        rows.map { row ->
          when {
            row.quantity == 0.0 -> row.copy(value = 0.0, valueCurrency = base)
            row.close == 0.0 && row.value == null -> row.copy(valueCurrency = base) // no price that day: still unknown
            else -> {
              val perBase = if (row.currency == base) 1.0 else rateOn(LocalDate.parse(row.date), row.currency)
              row.copy(value = perBase?.let { row.quantity * row.close / it }, valueCurrency = base)
            }
          }
        }
      // Values and their currency are saved together, in one statement.
      saving {
        balanceDao.upsert(converted)
        balance.reloadDays()
      }
    }

  /** Database work, with storage failures reported like any other failed update. */
  private suspend fun saving(block: () -> Unit) =
    withContext(ioDispatcher) {
      try {
        block()
      } catch (e: SQLException) {
        throw DataException(ErrorKind.SERVER, "Could not save the balance", e)
      }
    }

  /**
   * Daily bars from [from] on. The provider is always asked, from [from] on: the days being
   * recorded include today's, whose close is still moving, and days whose price came late. The
   * answer goes into the stored history, so charts and the portfolio share one download. A failed
   * request fails the asset, rather than valuing days with closes that may be missing.
   */
  private suspend fun closesOf(asset: Asset, from: LocalDate): DailyBars =
    history.daily(asset, from.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())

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

    /** How long a day without any price is asked for again, in case the provider was late. */
    private const val UNKNOWN_PRICE_RETRY_DAYS = 7L

    /**
     * Whether a recorded row needs no more work: valued for the amount held that day, and not a
     * provisional value from a day since ended. A missing rate is retried until it arrives; a
     * missing price for a week, then the day stays unknown.
     */
    internal fun done(row: BalanceDayRow, held: HoldingHistory, today: LocalDate): Boolean {
      val day = LocalDate.parse(row.date)
      return when {
        row.quantity != held.on(row.assetId, day) -> false
        row.provisional && day.isBefore(today) -> false
        row.value != null -> true
        row.close == 0.0 -> day.isBefore(today.minusDays(UNKNOWN_PRICE_RETRY_DAYS))
        else -> false
      }
    }

    private fun daysBetween(from: LocalDate, to: LocalDate): List<LocalDate> =
      generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.toList()

    /**
     * Each holding's value on each of [days], from its first purchase on. A day without a bar or a
     * rate (weekend, holiday) uses the latest one before it; a day before the asset's first bar is
     * recorded with an unknown value. After a sale the value is 0. [rates] gives, per day, units of
     * each currency per one [base].
     */
    internal fun valueDays(
      days: List<LocalDate>,
      closes: List<Pair<Asset, List<Candle>>>,
      held: HoldingHistory,
      /** From which day each asset gets a row; by default its first purchase. */
      since: Map<String, LocalDate> = emptyMap(),
      base: String,
      rates: Map<LocalDate, Map<String, Double>>,
      /** Rows for this day are provisional: its price is still moving. */
      today: LocalDate? = null,
    ): Valued {
      val rateDays = rates.keys.sorted()
      val missing = mutableSetOf<String>()
      val rows = mutableListOf<BalanceDayRow>()
      for ((asset, candles) in closes) {
        val bars = candles.map { dateOf(it.timeMillis) to it.close }.sortedBy { it.first }
        val currency = ExchangeRates.normalize(asset.currency) ?: base
        val from = since[asset.id] ?: held.firstHeld(asset.id) ?: continue
        for (day in days) {
          if (day.isBefore(from)) continue
          val quantity = held.on(asset.id, day)
          if (quantity <= 0.0) {
            rows += BalanceDayRow(day.toString(), asset.id, 0.0, 0.0, currency, 0.0, base)
            continue
          }
          val close = bars.lastOrNull { !it.first.isAfter(day) }?.second
          if (close == null) {
            // Before the asset's first price: unknown for good. (A day that had a price before
            // never gets here; see the check for partial answers in update.)
            rows += BalanceDayRow(day.toString(), asset.id, quantity, 0.0, currency, null, base, provisional = day == today)
            continue
          }
          val perBase =
            if (currency == base) 1.0
            else (rateDays.lastOrNull { !it.isAfter(day) } ?: rateDays.firstOrNull())?.let { rates[it]?.get(currency) }
          if (perBase == null) missing += currency
          rows +=
            BalanceDayRow(day.toString(), asset.id, quantity, close, currency, perBase?.let { quantity * close / it }, base, provisional = day == today)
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

  /** The first day the asset was owned at all; null if never. */
  fun firstHeld(assetId: String): LocalDate? = byAsset[assetId]?.firstOrNull { it.second > 0.0 }?.first
}
