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
import java.util.concurrent.ConcurrentHashMap
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A chart's bars, and why they may be older than wanted. */
data class Chart(
  val candles: List<Candle>,
  /** Set when the provider could not be asked just now: the bars are what was stored before. */
  val offline: DataException? = null,
  /** When this tier was last brought up to date; null if never. */
  val checkedAtMillis: Long? = null,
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
) {
  private val sources: Map<Provider, MarketDataSource> = sources.associateBy { it.provider }
  /** One sync at a time per asset and tier; different assets sync in parallel. */
  private val locks = ConcurrentHashMap<Pair<String, Resolution>, Mutex>()

  /**
   * The bars for [range], from what is stored after bringing its tier up to date if that is due.
   * Offline, the stored bars come back with [Chart.offline] set. Throws [DataException] only when
   * nothing is stored and the provider cannot be asked.
   */
  suspend fun chart(asset: Asset, range: ChartRange): Chart {
    val resolution = resolutionFor(range)
    val failure =
      try {
        sync(asset, resolution)
        null
      } catch (e: DataException) {
        e
      }
    val state = withContext(ioDispatcher) { readOrNull { dao.sync(asset.id, resolution) } }
    val stored = withContext(ioDispatcher) { readOrNull { dao.bars(asset.id, resolution, clock() - spanOf(range)) }.orEmpty() }
    if (stored.isEmpty() && failure != null) throw failure
    var candles = stored.map { it.toCandle() }
    if (range == ChartRange.DAY) {
      // A trading day is a calendar day where the exchange is, not in UTC.
      val zone = state?.exchangeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
      candles = latestSession(candles, asset.type, zone)
    }
    return Chart(candles, failure, state?.checkedAtMillis)
  }

  /**
   * Brings [asset]'s [resolution] tier up to date if its last sync is older than the tier's
   * time-to-live, or always with [force]. Throws [DataException] when the provider cannot be asked
   * or the answer cannot be stored.
   */
  suspend fun sync(asset: Asset, resolution: Resolution, force: Boolean = false) {
    locks.getOrPut(asset.id to resolution) { Mutex() }.withLock {
      val now = clock()
      val state = withContext(ioDispatcher) { readOrNull { dao.sync(asset.id, resolution) } }
      val age = state?.let { now - it.checkedAtMillis }
      if (!force && age != null && age in 0 until resolution.ttlMillis) return
      val lastBar = withContext(ioDispatcher) { readOrNull { dao.lastBarMillis(asset.id, resolution) } }
      val oldestUseful = resolution.keepMillis?.let { now - it } ?: (now - resolution.initialMillis)
      // Daily bars are downloaded in full again about once a week, to pick up corrections (splits).
      val full = lastBar == null || (resolution == Resolution.D1 && now - (state?.fullAtMillis ?: 0) >= FULL_REFRESH_MILLIS)
      val from =
        when {
          full -> now - resolution.initialMillis
          else -> maxOf(lastBar!!, oldestUseful)
        }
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
      write {
        dao.store(asset.id, resolution, rows, sync)
        resolution.keepMillis?.let { dao.trim(resolution, now - it) }
      }
    }
  }

  /**
   * Stored daily bars of [asset] from [fromMillis] on, oldest first, and the last one before it, so
   * the first days have a close to carry even after a long pause in trading; blocking.
   */
  fun storedDaily(asset: Asset, fromMillis: Long): List<Candle> {
    val earlier = dao.barBefore(asset.id, Resolution.D1, fromMillis)
    return listOfNotNull(earlier).map { it.toCandle() } + dao.bars(asset.id, Resolution.D1, fromMillis).map { it.toCandle() }
  }

  /** Deletes fine bars past their tier's age. */
  suspend fun trim() = write {
    val now = clock()
    Resolution.entries.forEach { r -> r.keepMillis?.let { dao.trim(r, now - it) } }
  }

  /** Forgets the history of every asset not in [assetIds]: taken off the watchlist. In the background. */
  fun retainOnly(assetIds: Set<String>) = writer.submit { dao.retainOnly(assetIds) }

  /** Forgets [asset]'s history, when it is taken off the watchlist. In the background. */
  fun forget(asset: Asset) = writer.submit { dao.deleteAsset(asset.id) }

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
