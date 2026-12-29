package app.pricewatch.data.history

import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Candle
import java.time.Instant
import java.time.ZoneId

/**
 * The tiers of stored price history: how fine a bar is, how long bars of it are kept, and how long
 * a sync of it is trusted before asking the provider again. Stored by name, so a tier can be added
 * without changing the database.
 */
enum class Resolution(
  val barMillis: Long,
  /** Bars older than this are deleted; null keeps them for as long as the asset is listed. */
  val keepMillis: Long?,
  /** How far back the first download of this tier reaches. */
  val initialMillis: Long,
  /** A sync younger than this is not repeated. */
  val ttlMillis: Long,
) {
  M5(5 * MINUTE, keepMillis = 7 * DAY, initialMillis = 7 * DAY, ttlMillis = MINUTE),
  H1(HOUR, keepMillis = 35 * DAY, initialMillis = 35 * DAY, ttlMillis = 15 * MINUTE),
  D1(DAY, keepMillis = null, initialMillis = 5 * 366 * DAY, ttlMillis = HOUR),
}

/** Bars as a provider answered them, and the zone of the exchange's trading days if it said. */
data class Bars(val candles: List<Candle>, val exchangeZone: String? = null)

/** Narrows several days of intraday bars to the most recent session (or 24 hours around the clock). */
internal fun latestSession(candles: List<Candle>, type: AssetType, zone: ZoneId): List<Candle> {
  val last = candles.lastOrNull() ?: return candles
  return if (type.hasSessions) {
    val day = Instant.ofEpochMilli(last.timeMillis).atZone(zone).toLocalDate()
    candles.filter { Instant.ofEpochMilli(it.timeMillis).atZone(zone).toLocalDate() == day }
  } else {
    candles.filter { it.timeMillis >= last.timeMillis - DAY }
  }
}

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR
