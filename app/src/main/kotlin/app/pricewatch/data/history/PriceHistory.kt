package app.pricewatch.data.history

import android.database.SQLException
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.PriceBarRow
import app.pricewatch.data.db.PriceDao
import app.pricewatch.data.db.PriceSyncRow
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChartRange
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.source.MarketDataSource
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A chart's bars, and why they may be older than wanted. */
data class Chart(
  val candles: List<Candle>,
  /** Set when the provider could not be asked just now: the bars are what was stored before. */
  val offline: DataException? = null,
)

/** Daily bars for the portfolio. */
class DailyBars(
  /** Oldest first, with the last stored bar before the asked start. */
  val candles: List<Candle>,
  /**
   * Where the provider's answer began, just now; bars before it are what was stored earlier. Null
   * when the answer was empty.
   */
  val freshFromMillis: Long?,
)

/**
 * Every watchlist asset's price history, stored on the phone in [Resolution] tiers so charts and the
 * portfolio work offline and the free APIs are asked as little as possible. Each sync only fetches
 * bars newer than the stored ones (from the last stored bar, which may have been unfinished); old
 * fine bars are trimmed, daily bars are kept while the asset is listed.
 */
class PriceHistory(
  private val dao: PriceDao,
  sources: List<MarketDataSource>,
  private val writer: DbWriter,
  private val ioDispatcher: CoroutineDispatcher,
  private val clock: () -> Long = System::currentTimeMillis,
  /** Whether an asset is on the watchlist; only those keep a history. */
  private val isListed: (String) -> Boolean = { true },
) {
  private val sources: Map<Provider, MarketDataSource> = sources.associateBy { it.provider }
  /** One sync at a time per asset and tier; different assets sync in parallel. */
  private val locks = ConcurrentHashMap<Pair<String, Resolution>, Mutex>()

  /**
   * Removals of each asset, so a sync that overlaps one keeps nothing: its reads may predate the
   * deletion, and an increment stored on top of an emptied tier would leave it with a gap.
   */
  private class Removals {
    /** Bumped by every [forget]. */
    var generation = 0
    /** Deletions submitted and not done yet; while any is, stored bars count as gone. */
    var pending = 0
  }

  private val removals = ConcurrentHashMap<String, Removals>()

  private fun removalsOf(assetId: String) = removals.getOrPut(assetId) { Removals() }

  /** What one sync downloaded, and whether it was stored. */
  private class Download(
    val candles: List<Candle>,
    /** False when the asset was removed meanwhile, or the write failed ([failure]). */
    val kept: Boolean,
    val failure: DataException? = null,
  )

  /**
   * The bars for [range], from what is stored after bringing its tier up to date if that is due.
   * Offline, the stored bars come back with [Chart.offline] set. Throws [DataException] only when
   * nothing is stored and the provider cannot be asked.
   */
  suspend fun chart(asset: Asset, range: ChartRange): Chart {
    val resolution = resolutionFor(range)
    var download: Download? = null
    val offline =
      try {
        download = download(asset, resolution, force = false, fromMillis = null)
        null
      } catch (e: DataException) {
        e
      }
    val span = spanOf(range)
    val (state, stored) =
      withContext(ioDispatcher) {
        readOrNull {
          // Offline, the range reaches back from the end of the newest stored bar, however old it is.
          val end =
            if (offline == null) clock()
            else dao.lastBarMillis(asset.id, resolution)?.let { minOf(clock(), it + resolution.barMillis) } ?: clock()
          dao.sync(asset.id, resolution) to dao.bars(asset.id, resolution, end - span).map { it.toCandle() }
        } ?: (null to emptyList())
      }
    // Bars downloaded but not stored are shown anyway, after the stored ones they did not replace.
    val unsaved = download?.takeUnless { it.kept }?.candles.orEmpty()
    var candles =
      if (unsaved.isEmpty()) stored
      else stored.filter { it.timeMillis < unsaved.first().timeMillis } + unsaved.filter { it.timeMillis >= clock() - span }
    if (candles.isEmpty()) (offline ?: download?.failure)?.let { throw it }
    if (range == ChartRange.DAY) {
      // A trading day is a calendar day where the exchange is, not in UTC.
      val zone = state?.exchangeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
      candles = latestSession(candles, asset.type, zone)
    }
    return Chart(candles, offline)
  }

  /**
   * Brings [asset]'s [resolution] tier up to date if its last sync is older than the tier's
   * time-to-live, or always with [force]. Throws [DataException] when the provider cannot be asked
   * or the answer cannot be stored.
   */
  suspend fun sync(asset: Asset, resolution: Resolution, force: Boolean = false) {
    download(asset, resolution, force, fromMillis = null)?.failure?.let { throw it }
  }

  /**
   * [asset]'s daily bars from [fromMillis] on, and the last one before it, after asking the provider
   * for everything since [fromMillis] (and since the last stored bar), so a late price is picked up.
   * An asset no longer listed gets the answer without keeping it. Throws [DataException].
   */
  suspend fun daily(asset: Asset, fromMillis: Long): DailyBars {
    val download = download(asset, Resolution.D1, force = true, fromMillis = fromMillis) ?: error("A forced sync always downloads")
    download.failure?.let { throw it }
    val freshFrom = download.candles.minOfOrNull { it.timeMillis }
    if (!download.kept) return DailyBars(download.candles.filter { it.timeMillis >= fromMillis }.sortedBy { it.timeMillis }, freshFrom)
    val candles =
      withContext(ioDispatcher) {
        try {
          val earlier = dao.barBefore(asset.id, Resolution.D1, fromMillis)
          listOfNotNull(earlier).map { it.toCandle() } + dao.bars(asset.id, Resolution.D1, fromMillis).map { it.toCandle() }
        } catch (e: SQLException) {
          throw DataException(ErrorKind.SERVER, "Could not read price history", e)
        }
      }
    return DailyBars(candles, freshFrom)
  }

  /**
   * Downloads what [asset]'s [resolution] tier lacks and stores it; null when it was brought up to
   * date within its time-to-live and [force] is off. With [fromMillis], the request reaches back at
   * least that far. Throws [DataException] when the provider cannot be asked; a failed write is
   * returned in [Download.failure] instead, with the downloaded bars.
   */
  private suspend fun download(asset: Asset, resolution: Resolution, force: Boolean, fromMillis: Long?): Download? =
    locks.getOrPut(asset.id to resolution) { Mutex() }.withLock {
      val now = clock()
      val removal = removalsOf(asset.id)
      val (generation, deleting) = synchronized(removal) { removal.generation to (removal.pending > 0) }
      val (state, lastBar) =
        if (deleting) null to null
        else withContext(ioDispatcher) { readOrNull { dao.sync(asset.id, resolution) to dao.lastBarMillis(asset.id, resolution) } ?: (null to null) }
      val age = state?.let { now - it.checkedAtMillis }
      if (!force && age != null && age in 0 until resolution.ttlMillis) return@withLock null
      val oldestUseful = resolution.keepMillis?.let { now - it } ?: (now - resolution.initialMillis)
      // Daily bars are downloaded in full again about once a week, to pick up corrections (splits).
      val full = lastBar == null || (resolution == Resolution.D1 && now - (state?.fullAtMillis ?: 0) >= FULL_REFRESH_MILLIS)
      val incremental = if (full) now - resolution.initialMillis else maxOf(lastBar!!, oldestUseful)
      // The portfolio may need days older than the tier's first download: it reaches back as far as asked.
      val from = fromMillis?.let { minOf(incremental, it) } ?: incremental
      val source = sources[asset.provider] ?: throw DataException(ErrorKind.SERVER, "No source for ${asset.provider}")
      val bars = source.bars(asset, resolution, from)
      val rows = bars.candles.map { PriceBarRow.of(asset.id, resolution, it) }
      val sync =
        PriceSyncRow(
          asset.id,
          resolution,
          checkedAtMillis = now,
          fullAtMillis = if (full) now else state?.fullAtMillis ?: now,
          exchangeZone = bars.exchangeZone ?: state?.exchangeZone,
        )
      try {
        val kept =
          withContext(ioDispatcher) {
            // Checked and stored together with any deletion: removed meanwhile, the answer is not kept.
            synchronized(removal) {
              if (removal.generation != generation || !isListed(asset.id)) return@synchronized false
              dao.store(asset.id, resolution, rows, sync)
              resolution.keepMillis?.let { dao.trim(resolution, now - it) }
              true
            }
          }
        Download(bars.candles, kept)
      } catch (e: SQLException) {
        Download(bars.candles, kept = false, DataException(ErrorKind.SERVER, "Could not store price history", e))
      }
    }

  /** Deletes fine bars past their tier's age. */
  suspend fun trim() = write {
    val now = clock()
    Resolution.entries.forEach { r -> r.keepMillis?.let { dao.trim(r, now - it) } }
  }

  /** Forgets the history of every asset not in [assetIds]: taken off the watchlist. In the background. */
  fun retainOnly(assetIds: Set<String>) = writer.submit { dao.retainOnly(assetIds) }

  /**
   * Forgets [asset]'s history, when it is taken off the watchlist. In the background; a sync that
   * overlaps it keeps nothing, and the next one downloads the tier in full.
   */
  fun forget(asset: Asset) {
    val removal = removalsOf(asset.id)
    synchronized(removal) {
      removal.generation++
      removal.pending++
    }
    writer.submit {
      synchronized(removal) {
        try {
          dao.deleteAsset(asset.id)
        } finally {
          removal.pending--
        }
      }
    }
  }

  private suspend fun write(block: () -> Unit) =
    withContext(ioDispatcher) {
      try {
        block()
      } catch (e: SQLException) {
        throw DataException(ErrorKind.SERVER, "Could not store price history", e)
      }
    }

  /** A read that fails counts as nothing stored: the provider is asked instead. */
  private inline fun <T> readOrNull(block: () -> T): T? =
    try {
      block()
    } catch (_: SQLException) {
      null
    }

  companion object {
    private const val DAY = 24 * 60 * 60 * 1000L
    private const val FULL_REFRESH_MILLIS = 7 * DAY

    /** The tier each chart range is drawn from. */
    fun resolutionFor(range: ChartRange): Resolution =
      when (range) {
        ChartRange.DAY,
        ChartRange.WEEK -> Resolution.M5
        ChartRange.MONTH -> Resolution.H1
        ChartRange.QUARTER,
        ChartRange.YEAR,
        ChartRange.FIVE_YEARS -> Resolution.D1
      }

    /** How far back each range reaches. The day range takes a few days, then keeps the last session. */
    fun spanOf(range: ChartRange): Long =
      when (range) {
        ChartRange.DAY -> 5 * DAY
        ChartRange.WEEK -> 7 * DAY
        ChartRange.MONTH -> 31 * DAY
        ChartRange.QUARTER -> 92 * DAY
        ChartRange.YEAR -> 366 * DAY
        ChartRange.FIVE_YEARS -> 5 * 366 * DAY
      }
  }
}
