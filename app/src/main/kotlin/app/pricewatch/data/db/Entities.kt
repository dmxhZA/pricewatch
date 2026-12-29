package app.pricewatch.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import app.pricewatch.data.history.Resolution
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChangeBasis
import app.pricewatch.data.model.Provider
import app.pricewatch.data.model.Quote

// Enums are stored by name, the same names the JSON files used, so renaming an enum constant needs
// a migration.

/** One watchlist entry. [position] is its place in the whole list, which is kept in display order. */
@Entity(tableName = "assets")
data class AssetRow(
  @PrimaryKey val id: String,
  val provider: Provider,
  val symbol: String,
  val name: String,
  val type: AssetType,
  val exchange: String?,
  val currency: String?,
  val label: String?,
  @ColumnInfo(name = "asset_group") val group: AssetGroup,
  val position: Int,
) {
  fun toAsset() = Asset(provider, symbol, name, type, exchange, currency, label, group)

  companion object {
    fun of(asset: Asset, position: Int) =
      AssetRow(
        asset.id,
        asset.provider,
        asset.symbol,
        asset.name,
        asset.type,
        asset.exchange,
        asset.currency,
        asset.label,
        asset.group,
        position,
      )
  }
}

/** The latest quote of an asset. Kept by asset id, without a foreign key: it is only a cache. */
@Entity(tableName = "quotes")
data class QuoteRow(
  @PrimaryKey @ColumnInfo(name = "asset_id") val assetId: String,
  val price: Double,
  val change: Double,
  @ColumnInfo(name = "change_percent") val changePercent: Double,
  @ColumnInfo(name = "change_basis") val changeBasis: ChangeBasis,
  val open: Double?,
  val high: Double?,
  val low: Double?,
  @ColumnInfo(name = "previous_close") val previousClose: Double?,
  val volume: Double?,
  @ColumnInfo(name = "year_low") val yearLow: Double?,
  @ColumnInfo(name = "year_high") val yearHigh: Double?,
  val currency: String?,
  @ColumnInfo(name = "market_open") val marketOpen: Boolean?,
  @ColumnInfo(name = "as_of_millis") val asOfMillis: Long?,
  @ColumnInfo(name = "fetched_at_millis") val fetchedAtMillis: Long,
) {
  fun toQuote() =
    Quote(
      price,
      change,
      changePercent,
      changeBasis,
      open,
      high,
      low,
      previousClose,
      volume,
      yearLow,
      yearHigh,
      currency,
      marketOpen,
      asOfMillis,
      fetchedAtMillis,
    )

  companion object {
    fun of(assetId: String, q: Quote) =
      QuoteRow(
        assetId,
        q.price,
        q.change,
        q.changePercent,
        q.changeBasis,
        q.open,
        q.high,
        q.low,
        q.previousClose,
        q.volume,
        q.yearLow,
        q.yearHigh,
        q.currency,
        q.marketOpen,
        q.asOfMillis,
        q.fetchedAtMillis,
      )
  }
}

/** One bar of an asset's stored price history, in one of the [Resolution] tiers. */
@Entity(tableName = "price_bars", primaryKeys = ["asset_id", "resolution", "start_millis"])
data class PriceBarRow(
  @ColumnInfo(name = "asset_id") val assetId: String,
  val resolution: Resolution,
  @ColumnInfo(name = "start_millis") val startMillis: Long,
  val open: Double,
  val high: Double,
  val low: Double,
  val close: Double,
  val volume: Double?,
) {
  fun toCandle() = Candle(startMillis, open, high, low, close, volume)

  companion object {
    fun of(assetId: String, resolution: Resolution, c: Candle) =
      PriceBarRow(assetId, resolution, c.timeMillis, c.open, c.high, c.low, c.close, c.volume)
  }
}

/** Where an asset's history in one tier stands: up to when it is stored, and when it was last asked for. */
@Entity(tableName = "price_sync", primaryKeys = ["asset_id", "resolution"])
data class PriceSyncRow(
  @ColumnInfo(name = "asset_id") val assetId: String,
  val resolution: Resolution,
  /** When the provider was last asked; a younger sync is not repeated. */
  @ColumnInfo(name = "checked_at_millis") val checkedAtMillis: Long,
  /** When the whole tier was last downloaded rather than only its newest bars. */
  @ColumnInfo(name = "full_at_millis") val fullAtMillis: Long,
  /** The zone of the exchange's trading days, as the provider gave it; null for around-the-clock markets. */
  @ColumnInfo(name = "exchange_zone") val exchangeZone: String?,
)

/**
 * A secret, such as an API key, encrypted by [app.pricewatch.data.secret.SecretCipher]. The value
 * is never stored in the clear.
 */
@Entity(tableName = "secrets")
class SecretRow(@PrimaryKey val name: String, @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val value: ByteArray)

/** A one-time import that has finished, so it is never repeated over later changes. */
@Entity(tableName = "completed_imports")
data class CompletedImportRow(@PrimaryKey val name: String)

/** How much of an asset the user owns now. A decimal amount: 0.25 BTC, 12 AAPL. */
@Entity(tableName = "holdings")
data class HoldingRow(@PrimaryKey @ColumnInfo(name = "asset_id") val assetId: String, val quantity: Double)

/**
 * A change to a holding, dated: from [effectiveDate] on, the user held [quantity]. The amount held
 * on any past day is the latest change on or before it.
 */
@Entity(tableName = "holding_changes", primaryKeys = ["asset_id", "effective_date"])
data class HoldingChangeRow(
  @ColumnInfo(name = "asset_id") val assetId: String,
  /** ISO date, for example `2026-12-20`, in the phone's time zone. */
  @ColumnInfo(name = "effective_date") val effectiveDate: String,
  val quantity: Double,
)

/**
 * What one holding was worth at the end of one day. [value] is in [valueCurrency], the balance
 * currency when it was recorded or last converted; [close] and [currency] are the asset's own, so
 * values can be recomputed when that choice changes. Keeping the currency on the row means values
 * and their currency are always saved together.
 *
 * Null [value]: unknown. With a [close] of 0 there was no price for the day (before the asset's
 * first bar, or a provider that is late); otherwise there was no exchange rate yet.
 */
@Entity(tableName = "balance_days", primaryKeys = ["date", "asset_id"])
data class BalanceDayRow(
  /** ISO date, for example `2026-12-20`. */
  val date: String,
  @ColumnInfo(name = "asset_id") val assetId: String,
  val quantity: Double,
  val close: Double,
  val currency: String,
  val value: Double?,
  @ColumnInfo(name = "value_currency") val valueCurrency: String,
  /** Recorded on the day itself, with the price still moving; done again once the day is over. */
  val provisional: Boolean = false,
)

/**
 * An asset the user has owned at some point. Kept apart from the watchlist so that days on which
 * it was owned can still be valued after it is removed from the list.
 */
@Entity(tableName = "held_assets")
data class HeldAssetRow(
  @PrimaryKey val id: String,
  val provider: Provider,
  val symbol: String,
  val name: String,
  val type: AssetType,
  val exchange: String?,
  val currency: String?,
) {
  fun toAsset() = Asset(provider, symbol, name, type, exchange, currency)

  companion object {
    fun of(asset: Asset) = HeldAssetRow(asset.id, asset.provider, asset.symbol, asset.name, asset.type, asset.exchange, asset.currency)
  }
}

/** The latest exchange rates fetched for a base currency, kept so values convert offline too. */
@Entity(tableName = "exchange_rates", primaryKeys = ["base", "currency"])
data class ExchangeRateRow(
  val base: String,
  val currency: String,
  /** Units of [currency] per one [base]. */
  val rate: Double,
  /** The working day the rate is for, ISO. */
  val date: String,
)

