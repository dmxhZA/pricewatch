package app.pricewatch.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import app.pricewatch.data.model.ChartRange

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
interface ChartDao {
  @Query("SELECT * FROM charts WHERE asset_id = :assetId AND chart_range = :range")
  fun chart(assetId: String, range: ChartRange): ChartRow?

  @Query("SELECT * FROM candles WHERE asset_id = :assetId AND chart_range = :range ORDER BY time_millis")
  fun candles(assetId: String, range: ChartRange): List<CandleRow>

  @Upsert fun upsertChart(row: ChartRow)

  @Upsert fun upsertCandles(rows: List<CandleRow>)

  @Query("DELETE FROM candles WHERE asset_id = :assetId AND chart_range = :range")
  fun deleteCandles(assetId: String, range: ChartRange)

  /** Replaces the stored chart, so bars that the provider no longer returns do not linger. */
  @Transaction
  fun replace(chart: ChartRow, candles: List<CandleRow>) {
    deleteCandles(chart.assetId, chart.range)
    upsertCandles(candles)
    upsertChart(chart)
  }

  @Query("DELETE FROM charts WHERE asset_id NOT IN (:keep)") fun retainChartsOf(keep: Collection<String>)

  @Query("DELETE FROM candles WHERE asset_id NOT IN (:keep)") fun retainCandlesOf(keep: Collection<String>)

  @Transaction
  fun retainOnly(keep: Collection<String>) {
    retainCandlesOf(keep)
    retainChartsOf(keep)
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
