package app.pricewatch.data.store

import android.database.SQLException
import android.util.Log
import app.pricewatch.data.db.AssetRow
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
 * Every step is safe to repeat, so a crash halfway simply redoes the rest at the next start. Files
 * that cannot be read are dropped, as the JSON stores did with them before.
 */
class LegacyJsonImport(private val storageDir: File, private val db: PriceDatabase, private val secrets: SecretStore) {

  fun run() {
    try {
      importWatchlist()
      importQuotes()
      importApiKey()
    } catch (e: SQLException) {
      // Leave the files where they are and try again at the next start.
      Log.w(TAG, "Could not import the JSON files", e)
    } catch (e: IOException) {
      Log.w(TAG, "Could not import the JSON files", e)
    }
  }

  private fun importWatchlist() {
    val file = File(storageDir, "watchlist.json")
    if (!file.exists()) return
    read(file) { FORMAT.decodeFromString(ListSerializer(Asset.serializer()), it) }?.let { assets ->
      // Files from before sections existed are in the user's mixed order. The sort is stable, so
      // the order within each section is kept.
      val rows = assets.distinctBy { it.id }.sortedBy { it.group.ordinal }.mapIndexed { i, a -> AssetRow.of(a, i) }
      db.assets().upsert(rows)
    }
    file.delete()
  }

  private fun importQuotes() {
    val file = File(storageDir, "quotes.json")
    if (!file.exists()) return
    read(file) { FORMAT.decodeFromString(MapSerializer(String.serializer(), Quote.serializer()), it) }
      ?.let { quotes -> db.quotes().upsert(quotes.map { (id, quote) -> QuoteRow.of(id, quote) }) }
    file.delete()
  }

  private fun importApiKey() {
    val file = File(storageDir, SETTINGS_FILE)
    if (!file.exists()) return
    val json = read(file) { FORMAT.parseToJsonElement(it).jsonObject } ?: return
    val key = (json[API_KEY_FIELD] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (key == null && API_KEY_FIELD !in json) return
    if (!key.isNullOrBlank()) secrets.put(SecretStore.TWELVE_DATA_API_KEY, key.trim())
    // Only once the key is safely in the database, rewrite the file without it.
    replace(file, FORMAT.encodeToString(JsonObject.serializer(), JsonObject(json - API_KEY_FIELD)))
  }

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

  private fun replace(file: File, text: String) {
    val temp = File(file.parentFile, file.name + ".tmp")
    temp.writeText(text)
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }

  companion object {
    const val SETTINGS_FILE = "settings.json"
    private const val TAG = "LegacyJsonImport"
    private const val API_KEY_FIELD = "twelveDataApiKey"
    private val FORMAT = Json { ignoreUnknownKeys = true }
  }
}
