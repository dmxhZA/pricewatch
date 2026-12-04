package app.pricewatch.data.store

import android.util.Log
import app.pricewatch.data.db.AssetRow
import app.pricewatch.data.db.CompletedImportRow
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.db.QuoteRow
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Quote
import app.pricewatch.data.secret.SecretStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Moves what version 1.1 and earlier kept in JSON files into the database, once:
 * - `watchlist.json` and `quotes.json` are imported and then deleted;
 * - the API key in `settings.json` is encrypted into the database and removed from the file, which
 *   keeps only the device preferences.
 *
 * Each import is recorded in the same transaction as the data it imports, so a finished import is
 * never repeated over later changes, even if removing its file failed. Each step is independent:
 * one that fails (storage, Keystore) leaves its file alone and is retried at the next start. Files
 * that cannot be read are dropped, as the JSON stores did with them before.
 */
class LegacyJsonImport(private val storageDir: File, private val db: PriceDatabase, private val secrets: SecretStore) {

  fun run() {
    step("watchlist", ::importWatchlist)
    step("quotes", ::importQuotes)
    step("API key", ::importApiKey)
  }

  private fun importWatchlist() {
    val file = File(storageDir, "watchlist.json")
    if (!file.exists()) return
    if (!isDone(WATCHLIST)) {
      val assets = read(file) { FORMAT.decodeFromString(ListSerializer(Asset.serializer()), it) }.orEmpty()
      // Files from before sections existed are in the user's mixed order. The sort is stable, so
      // the order within each section is kept.
      val rows = assets.distinctBy { it.id }.sortedBy { it.group.ordinal }.mapIndexed { i, a -> AssetRow.of(a, i) }
      db.runInTransaction {
        db.assets().upsert(rows)
        markDone(WATCHLIST)
      }
    }
    delete(file)
  }

  private fun importQuotes() {
    val file = File(storageDir, "quotes.json")
    if (!file.exists()) return
    if (!isDone(QUOTES)) {
      val quotes = read(file) { FORMAT.decodeFromString(MapSerializer(String.serializer(), Quote.serializer()), it) }
      db.runInTransaction {
        quotes?.let { q -> db.quotes().upsert(q.map { (id, quote) -> QuoteRow.of(id, quote) }) }
        markDone(QUOTES)
      }
    }
    delete(file)
  }

  private fun importApiKey() {
    val file = File(storageDir, SETTINGS_FILE)
    if (!file.exists()) return
    val json = read(file) { FORMAT.parseToJsonElement(it).jsonObject } ?: return
    if (API_KEY_FIELD !in json) return
    if (!isDone(API_KEY)) {
      val key = (json[API_KEY_FIELD] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
      // Encrypted before the transaction: a Keystore failure leaves everything as it was.
      val row = key?.takeIf { it.isNotEmpty() }?.let { secrets.encrypted(SecretStore.TWELVE_DATA_API_KEY, it) }
      db.runInTransaction {
        row?.let { db.secrets().put(it) }
        markDone(API_KEY)
      }
    }
    // Only once the key is safely in the database, rewrite the file without it.
    replace(file, FORMAT.encodeToString(JsonObject.serializer(), JsonObject(json - API_KEY_FIELD)))
  }

  private fun step(what: String, import: () -> Unit) {
    try {
      import()
    } catch (e: Exception) {
      Log.w(TAG, "Could not import the $what; trying again at the next start", e)
    }
  }

  private fun isDone(name: String) = db.imports().isDone(name)

  private fun markDone(name: String) = db.imports().markDone(CompletedImportRow(name))

  private fun <T> read(file: File, parse: (String) -> T): T? =
    try {
      parse(file.readText())
    } catch (_: IOException) {
      null
    } catch (_: SerializationException) {
      null
    } catch (_: IllegalArgumentException) {
      null
    }

  private fun delete(file: File) {
    if (!file.delete() && file.exists()) Log.w(TAG, "Could not delete ${file.name}; trying again at the next start")
  }

  private fun replace(file: File, text: String) {
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeText(text)
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  companion object {
    const val SETTINGS_FILE = "settings.json"
    private const val TAG = "LegacyJsonImport"
    private const val API_KEY_FIELD = "twelveDataApiKey"
    private const val WATCHLIST = "1.1/watchlist.json"
    private const val QUOTES = "1.1/quotes.json"
    private const val API_KEY = "1.1/settings.json:twelveDataApiKey"
    private val FORMAT = Json { ignoreUnknownKeys = true }
  }
}
