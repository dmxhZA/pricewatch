package app.pricewatch.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import app.pricewatch.data.history.Resolution

// The DAOs are blocking on purpose. Everything is read once at start-up into memory, and every
// write goes through [DbWriter], one at a time on a background thread, in the order the changes
// were made.

@Dao
interface AssetDao {
  @Query("SELECT * FROM assets ORDER BY position") fun all(): List<AssetRow>

  @Upsert fun upsert(rows: List<AssetRow>)

  @Query("DELETE FROM assets WHERE id IN (:ids)") fun delete(ids: Collection<String>)

  @Query("DELETE FROM assets WHERE id NOT IN (:keep)") fun retainOnly(keep: Collection<String>)

  @Transaction
  fun apply(upserts: List<AssetRow>, deletes: Collection<String>) {
    if (deletes.isNotEmpty()) delete(deletes)
    if (upserts.isNotEmpty()) upsert(upserts)
  }

  /** Makes the table exactly [rows]: used after a failed write, when the last changes are unknown. */
  @Transaction
  fun replaceAll(rows: List<AssetRow>) {
    retainOnly(rows.map { it.id })
    upsert(rows)
  }
}

@Dao
interface QuoteDao {
  @Query("SELECT * FROM quotes") fun all(): List<QuoteRow>

  @Upsert fun upsert(rows: List<QuoteRow>)

  /** Adds the quotes of assets that have none, keeping the stored ones. */
  @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertMissing(rows: List<QuoteRow>)

  @Query("DELETE FROM quotes WHERE asset_id NOT IN (:keep)") fun retainOnly(keep: Collection<String>)
}

@Dao
interface PriceDao {
  @Query(
    "SELECT * FROM price_bars WHERE asset_id = :assetId AND resolution = :resolution AND start_millis >= :fromMillis " +
      "ORDER BY start_millis"
  )
  fun bars(assetId: String, resolution: Resolution, fromMillis: Long = 0): List<PriceBarRow>

  @Query(
    "SELECT * FROM price_bars WHERE asset_id = :assetId AND resolution = :resolution AND start_millis < :beforeMillis " +
      "ORDER BY start_millis DESC LIMIT 1"
  )
  fun barBefore(assetId: String, resolution: Resolution, beforeMillis: Long): PriceBarRow?

  @Query("SELECT MAX(start_millis) FROM price_bars WHERE asset_id = :assetId AND resolution = :resolution")
  fun lastBarMillis(assetId: String, resolution: Resolution): Long?

  @Query("SELECT * FROM price_sync WHERE asset_id = :assetId AND resolution = :resolution")
  fun sync(assetId: String, resolution: Resolution): PriceSyncRow?

  @Upsert fun upsertBars(rows: List<PriceBarRow>)

  @Upsert fun upsertSync(row: PriceSyncRow)

  @Query("DELETE FROM price_bars WHERE asset_id = :assetId AND resolution = :resolution AND start_millis >= :fromMillis")
  fun deleteFrom(assetId: String, resolution: Resolution, fromMillis: Long)

  /**
   * Stores a sync's answer: it replaces what is stored from the answer's first bar on, so bars the
   * provider dropped go too, while older stored bars stay even if the answer starts later than asked.
   */
  @Transaction
  fun store(assetId: String, resolution: Resolution, rows: List<PriceBarRow>, sync: PriceSyncRow) {
    rows.minOfOrNull { it.startMillis }?.let { deleteFrom(assetId, resolution, it) }
    upsertBars(rows)
    upsertSync(sync)
  }

  @Query("DELETE FROM price_bars WHERE resolution = :resolution AND start_millis < :beforeMillis")
  fun trim(resolution: Resolution, beforeMillis: Long)

  @Query("DELETE FROM price_bars WHERE asset_id NOT IN (:keep)") fun retainBarsOf(keep: Collection<String>)

  @Query("DELETE FROM price_sync WHERE asset_id NOT IN (:keep)") fun retainSyncOf(keep: Collection<String>)

  @Query("DELETE FROM price_bars WHERE asset_id = :assetId") fun deleteBars(assetId: String)

  @Query("DELETE FROM price_sync WHERE asset_id = :assetId") fun deleteSync(assetId: String)

  @Transaction
  fun deleteAsset(assetId: String) {
    deleteBars(assetId)
    deleteSync(assetId)
  }

  /** Forgets the history of every asset not in [keep]. */
  @Transaction
  fun retainOnly(keep: Collection<String>) {
    retainBarsOf(keep)
    retainSyncOf(keep)
  }
}

@Dao
interface SecretDao {
  @Query("SELECT * FROM secrets WHERE name = :name") fun get(name: String): SecretRow?

  @Upsert fun put(row: SecretRow)

  @Query("DELETE FROM secrets WHERE name = :name") fun delete(name: String)
}

@Dao
interface ImportDao {
  @Query("SELECT EXISTS(SELECT 1 FROM completed_imports WHERE name = :name)") fun isDone(name: String): Boolean

  @Upsert fun markDone(row: CompletedImportRow)
}

@Dao
interface HoldingDao {
  @Query("SELECT * FROM holdings") fun all(): List<HoldingRow>

  @Query("SELECT * FROM holding_changes ORDER BY effective_date") fun changes(): List<HoldingChangeRow>

  @Upsert fun upsert(row: HoldingRow)

  @Query("DELETE FROM holdings WHERE asset_id = :assetId") fun delete(assetId: String)

  @Upsert fun upsertChange(row: HoldingChangeRow)

  @Query("SELECT * FROM held_assets") fun heldAssets(): List<HeldAssetRow>

  @Upsert fun upsertHeldAssets(rows: List<HeldAssetRow>)

  /** Sets what the user owns from [change]'s date on; zero removes the current holding. */
  @Transaction
  fun set(change: HoldingChangeRow) {
    if (change.quantity == 0.0) delete(change.assetId) else upsert(HoldingRow(change.assetId, change.quantity))
    upsertChange(change)
  }

  /** Saves [changes] and the assets they concern, all or nothing. */
  @Transaction
  fun save(assets: List<HeldAssetRow>, changes: List<HoldingChangeRow>) {
    upsertHeldAssets(assets)
    changes.forEach { set(it) }
  }

  @Query("DELETE FROM holdings") fun deleteHoldings()

  @Query("DELETE FROM holding_changes") fun deleteChanges()

  @Query("DELETE FROM held_assets") fun deleteHeldAssets()

  @Query("DELETE FROM balance_days") fun deleteDays()

  @Upsert fun upsertHoldings(rows: List<HoldingRow>)

  @Upsert fun upsertChanges(rows: List<HoldingChangeRow>)

  @Upsert fun upsertDays(rows: List<BalanceDayRow>)

  /** Replaces the whole portfolio, its history included, all or nothing: for restoring a backup. */
  @Transaction
  fun replacePortfolio(assets: List<HeldAssetRow>, holdings: List<HoldingRow>, changes: List<HoldingChangeRow>, days: List<BalanceDayRow>) {
    deleteHoldings()
    deleteChanges()
    deleteHeldAssets()
    deleteDays()
    upsertHeldAssets(assets)
    upsertHoldings(holdings)
    upsertChanges(changes)
    upsertDays(days)
  }
}

@Dao
interface BalanceDao {
  @Query("SELECT * FROM balance_days ORDER BY date") fun all(): List<BalanceDayRow>

  @Query("SELECT MAX(date) FROM balance_days") fun lastDate(): String?

  @Upsert fun upsert(rows: List<BalanceDayRow>)

  @Query("DELETE FROM balance_days WHERE date >= :fromDate AND asset_id IN (:assetIds)")
  fun deleteFrom(fromDate: String, assetIds: Collection<String>)

  /**
   * Replaces what is recorded from [fromDate] on for [assetIds], so a day is never half old and half
   * new. Other assets' rows (say, ones whose prices could not be fetched this time) stay.
   */
  @Transaction
  fun replaceFrom(fromDate: String, assetIds: Collection<String>, rows: List<BalanceDayRow>) {
    deleteFrom(fromDate, assetIds)
    upsert(rows)
  }
}

@Dao
interface ExchangeRateDao {
  @Query("SELECT * FROM exchange_rates WHERE base = :base") fun latest(base: String): List<ExchangeRateRow>

  @Query("DELETE FROM exchange_rates WHERE base = :base") fun clear(base: String)

  @Upsert fun upsert(rows: List<ExchangeRateRow>)

  @Transaction
  fun replace(base: String, rows: List<ExchangeRateRow>) {
    clear(base)
    upsert(rows)
  }
}

