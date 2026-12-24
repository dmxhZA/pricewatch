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

  /** Builds a version-[version] database from the schema Room exported for it. */
  private fun schema(version: Int): File =
    File("schemas/app.pricewatch.data.db.PriceDatabase/$version.json").takeIf { it.exists() }
      ?: File("app/schemas/app.pricewatch.data.db.PriceDatabase/$version.json")

  private fun createVersion1(file: File) = create(file, 1)

  private fun create(file: File, version: Int, extra: (SQLiteDatabase) -> Unit = {}) {
    val schema = schema(version)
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
    extra(db)
    db.version = version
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

  @Test
  fun `version 2, from 1_4 and 1_5, is migrated, keeping holdings and the balance, and dropping the chart cache`() {
    create(File(folder.root, PriceDatabase.FILE_NAME), 2) { db ->
      db.execSQL("INSERT INTO holdings (asset_id, quantity) VALUES ('COINBASE|BTC-USD|Coinbase', 0.25)")
      db.execSQL(
        "INSERT INTO balance_days (date, asset_id, quantity, close, currency, value, value_currency, provisional) " +
          "VALUES ('2026-12-01', 'COINBASE|BTC-USD|Coinbase', 0.25, 70000.0, 'USD', 17500.0, 'USD', 0)"
      )
      db.execSQL("INSERT INTO charts (asset_id, chart_range, fetched_at_millis) VALUES ('COINBASE|BTC-USD|Coinbase', 'YEAR', 1)")
    }

    val db = openDatabase(folder.root)

    assertEquals("BTC-USD", db.assets().all().single().symbol)
    assertEquals(0.25, db.holdings().all().single().quantity, 0.0)
    assertEquals(17500.0, db.balance().all().single().value!!, 0.0)
    assertTrue(db.prices().bars("COINBASE|BTC-USD|Coinbase", app.pricewatch.data.history.Resolution.D1).isEmpty())
    val tables = db.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { c ->
      generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
    }
    assertTrue("charts" !in tables && "candles" !in tables)
    assertTrue("price_bars" in tables && "price_sync" in tables && "exchange_rates" in tables)
  }
}

