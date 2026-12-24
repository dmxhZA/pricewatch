package app.pricewatch.data.export

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * The export file, version [CURRENT_VERSION]; see docs/data-format.md for the rules. Enums are
 * plain strings here, so a file from a newer app with values this one does not know still reads;
 * turning them into the app's types, and skipping what is unknown, is the importer's job.
 */
@Serializable
data class ExportFile(
  val format: String = FORMAT,
  val formatVersion: Int = CURRENT_VERSION,
  val appVersion: String? = null,
  val exportedAt: String? = null,
  val watchlist: List<ExportAsset> = emptyList(),
  val sectionOrder: List<String> = emptyList(),
  val settings: ExportSettings = ExportSettings(),
  val heldAssets: List<ExportAsset> = emptyList(),
  val holdings: List<ExportHolding> = emptyList(),
  val holdingChanges: List<ExportHoldingChange> = emptyList(),
  val balanceDays: List<ExportBalanceDay> = emptyList(),
) {
  companion object {
    const val FORMAT = "pricewatch"
    const val CURRENT_VERSION = 1
  }
}

@Serializable
data class ExportAsset(
  val provider: String,
  val symbol: String,
  val name: String,
  val type: String,
  val exchange: String? = null,
  val currency: String? = null,
  val label: String? = null,
  val group: String? = null,
)

@Serializable
data class ExportSettings(
  val autoRefreshSeconds: Int? = null,
  val newsSource: String? = null,
  val balanceCurrency: String? = null,
  val balanceUpdateHours: Int? = null,
  val balanceParallelism: Int? = null,
)

@Serializable data class ExportHolding(val assetId: String, val quantity: Double)

@Serializable data class ExportHoldingChange(val assetId: String, val date: String, val quantity: Double)

@Serializable
data class ExportBalanceDay(
  val date: String,
  val assetId: String,
  val quantity: Double,
  val close: Double,
  val currency: String,
  val value: Double? = null,
  val valueCurrency: String,
)

/** Why a file cannot be imported. */
class ExportFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Reads and writes export files, upgrading older format versions on the way in. */
object ExportCodec {
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = true
  }

  fun encode(file: ExportFile): String = json.encodeToString(ExportFile.serializer(), file)

  /** Throws [ExportFormatException] for a file that is not a PriceWatch export or is from a newer app. */
  fun decode(text: String): ExportFile {
    val root =
      try {
        json.parseToJsonElement(text).jsonObject
      } catch (e: SerializationException) {
        throw ExportFormatException("Not a PriceWatch export file", e)
      } catch (e: IllegalArgumentException) {
        throw ExportFormatException("Not a PriceWatch export file", e)
      }
    // The header is checked by type: a damaged one is a format error like any other.
    if ((root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content != ExportFile.FORMAT) {
      throw ExportFormatException("Not a PriceWatch export file")
    }
    val version = (root["formatVersion"] as? JsonPrimitive)?.intOrNull ?: throw ExportFormatException("The file has no format version")
    if (version < 1) throw ExportFormatException("The file has an invalid format version")
    if (version > ExportFile.CURRENT_VERSION) {
      throw ExportFormatException("The file is from a newer version of PriceWatch; update the app to import it")
    }
    // Each older version is upgraded one step at a time; version 1 is the current one.
    val upgraded = UPGRADES.drop(version - 1).fold(root) { element, step -> step(element) }
    return try {
      json.decodeFromJsonElement(ExportFile.serializer(), upgraded)
    } catch (e: SerializationException) {
      throw ExportFormatException("The file is damaged", e)
    } catch (e: IllegalArgumentException) {
      throw ExportFormatException("The file is damaged", e)
    }
  }

  /** Upgrades from version n to n + 1, in order. Add one here for every breaking format change. */
  private val UPGRADES: List<(JsonObject) -> JsonObject> = emptyList()
}
