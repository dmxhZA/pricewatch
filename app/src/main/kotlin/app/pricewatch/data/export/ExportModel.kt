package app.pricewatch.data.export

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** What a backup holds. */
enum class BackupScope(val fileTag: String) {
  /** The watchlist and its section order: a few kilobytes. */
  WATCHLIST("watchlist"),
  /** The watchlist, the settings (never the API key) and the portfolio with its history. */
  ALL("all"),
}

/**
 * One backup, as the app reads and writes it; see docs/data-format.md for the files it is stored
 * in and the rules. Enums are plain strings here, so a file from a newer app with values this one
 * does not know still reads; turning them into the app's types, and skipping what is unknown, is
 * the importer's job.
 */
data class ExportFile(
  val scope: BackupScope,
  val appVersion: String? = null,
  val exportedAt: String? = null,
  val watchlist: ExportWatchlist = ExportWatchlist(),
  /** Null in a watchlist backup. */
  val settings: ExportSettings? = null,
  /** Null in a watchlist backup. */
  val portfolio: ExportPortfolio? = null,
) {
  companion object {
    const val FORMAT = "pricewatch"
    const val CURRENT_VERSION = 1
  }
}

/** `manifest.json`: always first in the zip, and never encrypted. */
@Serializable
data class ExportManifest(
  val format: String = ExportFile.FORMAT,
  val formatVersion: Int = ExportFile.CURRENT_VERSION,
  /** `watchlist` or `all`; a newer app may write others. */
  val scope: String,
  val appVersion: String? = null,
  val exportedAt: String? = null,
  /** The data files, in the zip or, when encrypted, in the sealed inner zip. */
  val files: List<String> = emptyList(),
  /** Null for a backup without a password. */
  val encryption: ExportEncryption? = null,
)

/** How `data.enc` was sealed; everything needed to open it except the password. */
@Serializable
data class ExportEncryption(
  val cipher: String,
  val kdf: String,
  val iterations: Int,
  /** Base64. */
  val salt: String,
  /** Base64. */
  val nonce: String,
)

/** `watchlist.json`. */
@Serializable
data class ExportWatchlist(
  /** In display order. */
  val assets: List<ExportAsset> = emptyList(),
  val sectionOrder: List<String> = emptyList(),
)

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

/** `settings.json`. */
@Serializable
data class ExportSettings(
  val autoRefreshSeconds: Int? = null,
  val newsSource: String? = null,
  val balanceCurrency: String? = null,
  val balanceUpdateHours: Int? = null,
  val balanceParallelism: Int? = null,
)

/** `portfolio.json`. */
@Serializable
data class ExportPortfolio(
  val heldAssets: List<ExportAsset> = emptyList(),
  val holdings: List<ExportHolding> = emptyList(),
  val holdingChanges: List<ExportHoldingChange> = emptyList(),
  val balanceDays: List<ExportBalanceDay> = emptyList(),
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
  /** Recorded while the day was still running; redone after importing. */
  val provisional: Boolean = false,
)

/** Why a file cannot be imported. */
open class ExportFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The password is wrong, or the sealed part was changed; the two cannot be told apart. */
class BackupPasswordException(cause: Throwable? = null) : ExportFormatException("Wrong password, or the file is damaged", cause)

/** Turns an [ExportFile] into the backup's JSON files and back, upgrading older format versions. */
object ExportCodec {
  const val MANIFEST = "manifest.json"
  const val WATCHLIST = "watchlist.json"
  const val SETTINGS = "settings.json"
  const val PORTFOLIO = "portfolio.json"

  /** The data files this version reads. A format upgrade that renames one adds the old name here. */
  private val DATA_FILES = setOf(WATCHLIST, SETTINGS, PORTFOLIO)

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = true
  }

  /** The data files of [file], by name, in the order they are written. */
  fun encodeContents(file: ExportFile): Map<String, ByteArray> =
    buildMap {
      put(WATCHLIST, encode(ExportWatchlist.serializer(), file.watchlist))
      file.settings?.let { put(SETTINGS, encode(ExportSettings.serializer(), it)) }
      file.portfolio?.let { put(PORTFOLIO, encode(ExportPortfolio.serializer(), it)) }
    }

  fun manifestOf(file: ExportFile, files: Collection<String>, encryption: ExportEncryption?) =
    ExportManifest(
      scope = file.scope.fileTag,
      appVersion = file.appVersion,
      exportedAt = file.exportedAt,
      files = files.toList(),
      encryption = encryption,
    )

  fun encodeManifest(manifest: ExportManifest): ByteArray = encode(ExportManifest.serializer(), manifest)

  /**
   * Reads `manifest.json`. Throws [ExportFormatException] for a file that is not a PriceWatch
   * backup or is from a newer app.
   */
  fun decodeManifest(bytes: ByteArray): ExportManifest {
    val root = parse(bytes, "Not a PriceWatch backup")?.jsonObjectOrNull() ?: throw ExportFormatException("Not a PriceWatch backup")
    // The header is checked by type: a damaged one is a format error like any other.
    if ((root["format"] as? JsonPrimitive)?.takeIf { it.isString }?.content != ExportFile.FORMAT) {
      throw ExportFormatException("Not a PriceWatch backup")
    }
    val version = (root["formatVersion"] as? JsonPrimitive)?.intOrNull ?: throw ExportFormatException("The file has no format version")
    if (version < 1) throw ExportFormatException("The file has an invalid format version")
    if (version > ExportFile.CURRENT_VERSION) {
      throw ExportFormatException("The backup is from a newer version of PriceWatch; update the app to import it")
    }
    return decode(ExportManifest.serializer(), root)
  }

  /** Reads the data files of a backup whose manifest is [manifest]. Throws [ExportFormatException]. */
  fun decodeContents(manifest: ExportManifest, contents: Map<String, ByteArray>): ExportFile {
    // Only the files this version reads: an unknown one from a newer app is skipped unread.
    val parsed =
      contents.filterKeys { it in DATA_FILES }.mapValues { (_, bytes) ->
        parse(bytes, "The backup is damaged") ?: throw ExportFormatException("The backup is damaged")
      }
    // Each older version is upgraded one step at a time; version 1 is the current one.
    val upgraded = UPGRADES.drop(manifest.formatVersion - 1).fold(parsed) { files, step -> step(files) }
    val watchlist = upgraded[WATCHLIST] ?: throw ExportFormatException("The backup is damaged: it has no watchlist")
    val settings = upgraded[SETTINGS]?.let { decode(ExportSettings.serializer(), it) }
    val portfolio = upgraded[PORTFOLIO]?.let { decode(ExportPortfolio.serializer(), it) }
    // A scope from a newer app is read by what the backup holds.
    val known = BackupScope.entries.firstOrNull { it.fileTag == manifest.scope }
    // A full backup replaces the portfolio and settings: without them it would wipe them.
    if (known == BackupScope.ALL && (settings == null || portfolio == null)) {
      throw ExportFormatException("The backup is damaged: it is missing ${if (portfolio == null) PORTFOLIO else SETTINGS}")
    }
    val scope = known ?: if (settings != null && portfolio != null) BackupScope.ALL else BackupScope.WATCHLIST
    return ExportFile(
      scope = scope,
      appVersion = manifest.appVersion,
      exportedAt = manifest.exportedAt,
      watchlist = decode(ExportWatchlist.serializer(), watchlist),
      settings = settings.takeIf { scope == BackupScope.ALL },
      portfolio = portfolio.takeIf { scope == BackupScope.ALL },
    )
  }

  private fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray = json.encodeToString(serializer, value).toByteArray()

  private fun parse(bytes: ByteArray, message: String): JsonElement? =
    try {
      json.parseToJsonElement(bytes.decodeToString())
    } catch (e: SerializationException) {
      throw ExportFormatException(message, e)
    } catch (e: IllegalArgumentException) {
      throw ExportFormatException(message, e)
    }

  private fun <T> decode(serializer: KSerializer<T>, element: JsonElement): T =
    try {
      json.decodeFromJsonElement(serializer, element)
    } catch (e: SerializationException) {
      throw ExportFormatException("The backup is damaged", e)
    } catch (e: IllegalArgumentException) {
      throw ExportFormatException("The backup is damaged", e)
    }

  private fun JsonElement.jsonObjectOrNull(): JsonObject? = runCatching { jsonObject }.getOrNull()

  /**
   * Upgrades the data files from version n to n + 1, in order. Add one here for every breaking
   * format change.
   */
  private val UPGRADES: List<(Map<String, JsonElement>) -> Map<String, JsonElement>> = emptyList()
}
