package app.pricewatch.data.db

import android.database.sqlite.SQLiteDatabase
import app.pricewatch.testing.openDatabase
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A database written by 1.2 or 1.3 (version 1) opens in this version with everything kept. */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {

  @get:Rule val folder = TemporaryFolder()

  /** Builds a version-1 database from the schema Room exported for it. */
  private fun createVersion1(file: File) {
    val schema = File("schemas/app.pricewatch.data.db.PriceDatabase/1.json").takeIf { it.exists() }
      ?: File("app/schemas/app.pricewatch.data.db.PriceDatabase/1.json")
    val database = Json.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
    val db = SQLiteDatabase.openOrCreateDatabase(file, null)
    database.getValue("entities").jsonArray.forEach { entity ->
      val table = entity.jsonObject.getValue("tableName").jsonPrimitive.content
      db.execSQL(entity.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
    }
    database.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
    db.execSQL(
      "INSERT INTO assets (id, provider, symbol, name, type, exchange, currency, label, asset_group, position) " +
        "VALUES ('COINBASE|BTC-USD|Coinbase', 'COINBASE', 'BTC-USD', 'Bitcoin', 'CRYPTO', 'Coinbase', 'USD', 'Savings', 'CRYPTO', 0)"
    )
    db.version = 1
    db.close()
  }

  @Test
  fun `version 1 is migrated, keeping the watchlist and adding the balance tables`() {
    createVersion1(File(folder.root, PriceDatabase.FILE_NAME))

    val db = openDatabase(folder.root)

    val asset = db.assets().all().single()
    assertEquals("BTC-USD", asset.symbol)
    assertEquals("Savings", asset.label)
    db.holdings().set(HoldingChangeRow(asset.id, "2026-12-20", 0.5))
    assertEquals(0.5, db.holdings().all().single().quantity, 0.0)
    assertTrue(db.balance().all().isEmpty())
  }
}
