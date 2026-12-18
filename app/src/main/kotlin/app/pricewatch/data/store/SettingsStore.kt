package app.pricewatch.data.store

import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.news.NewsSource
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
  /** Where headlines on the detail screen come from. */
  val newsSource: NewsSource = NewsSource.YAHOO,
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
  val newsSource: NewsSource = NewsSource.YAHOO,
  /**
   * The API key as version 1.1 stored it, in the clear. It is only here until it is settled (see
   * [ApiKeyStore]) and removed from the file; until then, other changes to the file must keep it.
   */
  @SerialName("twelveDataApiKey") val legacyApiKey: String? = null,
)

/**
 * App settings. The API key is stored encrypted in the database (see [ApiKeyStore]); everything
 * else is a device preference in `settings.json`.
 *
 * Until a key from version 1.1 has been moved into the database, for example because the Keystore
 * failed at start-up, that key is used from `settings.json`, and the move is retried at each start.
 */
class SettingsStore(
  private val preferences: JsonStore<DevicePreferences>,
  private val apiKeys: ApiKeyStore,
  private val writer: DbWriter,
) {
  private val _settings =
    MutableStateFlow(
      Settings(
        twelveDataApiKey = initialApiKey(),
        autoRefreshSeconds = preferences.value.value.autoRefreshSeconds,
        newsSource = preferences.value.value.newsSource,
      )
    )

  val settings: StateFlow<Settings> = _settings.asStateFlow()

  fun setTwelveDataApiKey(key: String) {
    val trimmed = key.trim()
    synchronized(this) {
      // Saved even when it equals the value in memory: that value is set before it is saved, so it
      // may be one whose save failed.
      _settings.update { it.copy(twelveDataApiKey = trimmed) }
      writer.submit {
        apiKeys.set(trimmed)
        // Only now that the user's key is saved: if saving failed, a key from 1.1 is still there
        // for the next start. Once saved, that key is settled and can no longer be imported.
        if (preferences.value.value.legacyApiKey != null) preferences.update { it.copy(legacyApiKey = null) }
      }
    }
  }

  private fun initialApiKey(): String {
    apiKeys.get()?.let { return it }
    val legacy = preferences.value.value.legacyApiKey?.trim()
    return if (legacy != null && apiKeys.legacyPending()) legacy else ""
  }

  fun setAutoRefreshSeconds(seconds: Int) {
    _settings.update { it.copy(autoRefreshSeconds = seconds) }
    preferences.update { it.copy(autoRefreshSeconds = seconds) }
  }

  fun setNewsSource(source: NewsSource) {
    _settings.update { it.copy(newsSource = source) }
    preferences.update { it.copy(newsSource = source) }
  }
}
