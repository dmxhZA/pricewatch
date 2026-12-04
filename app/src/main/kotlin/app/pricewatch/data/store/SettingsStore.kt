package app.pricewatch.data.store

import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.secret.SecretStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the user has set in Settings. */
data class Settings(
  /** Twelve Data API key; blank until the user enters one. */
  val twelveDataApiKey: String = "",
  /** Seconds between automatic refreshes while the watchlist is on screen; 0 turns them off. */
  val autoRefreshSeconds: Int = DEFAULT_AUTO_REFRESH_SECONDS,
) {
  companion object {
    const val DEFAULT_AUTO_REFRESH_SECONDS = 300

    /** Choices offered in Settings, in seconds. */
    val AUTO_REFRESH_CHOICES = listOf(0, 60, 300, 900)
  }
}

/** The preferences kept in `settings.json`: this device's own choices. */
@Serializable
data class DevicePreferences(
  val autoRefreshSeconds: Int = Settings.DEFAULT_AUTO_REFRESH_SECONDS,
  /**
   * The API key as version 1.1 stored it, in the clear. It is only here until [LegacyJsonImport]
   * has moved it into the database; while it is, other changes to the file must keep it.
   */
  @SerialName("twelveDataApiKey") val legacyApiKey: String? = null,
)

/**
 * App settings. The API key is stored encrypted in the database (see [SecretStore]); everything
 * else is a device preference in `settings.json`.
 *
 * Until a key from version 1.1 has been moved into the database, for example because the Keystore
 * failed at start-up, that key is used from `settings.json`, and the move is retried at each start.
 */
class SettingsStore(
  private val preferences: JsonStore<DevicePreferences>,
  private val secrets: SecretStore,
  private val writer: DbWriter,
) {
  private val _settings =
    MutableStateFlow(
      Settings(
        twelveDataApiKey =
          secrets.get(SecretStore.TWELVE_DATA_API_KEY)
            ?: preferences.value.value.legacyApiKey?.trim().orEmpty(),
        autoRefreshSeconds = preferences.value.value.autoRefreshSeconds,
      )
    )

  val settings: StateFlow<Settings> = _settings.asStateFlow()

  fun setTwelveDataApiKey(key: String) {
    val trimmed = key.trim()
    synchronized(this) {
      if (trimmed == _settings.value.twelveDataApiKey) return
      _settings.update { it.copy(twelveDataApiKey = trimmed) }
      writer.submit { secrets.put(SecretStore.TWELVE_DATA_API_KEY, trimmed) }
      // The user's own choice replaces a key from 1.1 that was never moved; it must not come back.
      if (preferences.value.value.legacyApiKey != null) preferences.update { it.copy(legacyApiKey = null) }
    }
  }

  fun setAutoRefreshSeconds(seconds: Int) {
    _settings.update { it.copy(autoRefreshSeconds = seconds) }
    preferences.update { it.copy(autoRefreshSeconds = seconds) }
  }
}
