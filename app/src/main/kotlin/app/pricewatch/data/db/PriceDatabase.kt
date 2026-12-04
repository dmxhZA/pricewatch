package app.pricewatch.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import java.io.File

/**
 * Everything the app keeps except device preferences: the watchlist, the latest quotes, downloaded
 * charts and the encrypted API key. One SQLite file in the app's private storage.
 */
@Database(
  entities = [AssetRow::class, QuoteRow::class, ChartRow::class, CandleRow::class, SecretRow::class, CompletedImportRow::class],
  version = 1,
  exportSchema = true,
)
abstract class PriceDatabase : RoomDatabase() {
  abstract fun assets(): AssetDao

  abstract fun quotes(): QuoteDao

  abstract fun charts(): ChartDao

  abstract fun secrets(): SecretDao

  abstract fun imports(): ImportDao

  companion object {
    const val FILE_NAME = "pricewatch.db"

    fun open(context: Context, file: File): PriceDatabase =
      Room.databaseBuilder(context, PriceDatabase::class.java, file.absolutePath)
        // The watchlist and quotes are read once, while the app starts, so the first frame shows
        // them, as the JSON files were before. They are a few kilobytes. Writes never run on the
        // main thread; see DbWriter.
        .allowMainThreadQueries()
        .build()
  }
}
