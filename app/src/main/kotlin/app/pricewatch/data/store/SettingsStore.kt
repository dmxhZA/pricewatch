package app.pricewatch.data.store

import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.export.BackupScope
import app.pricewatch.data.security.PortfolioLock
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.news.NewsSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
  /** The order the watchlist's sections are shown in, top to bottom; every section exactly once. */
  val sectionOrder: List<AssetGroup> = AssetGroup.entries,
  /** The currency the balance is shown in, an ISO code such as "USD". */
  val balanceCurrency: String = DEFAULT_BALANCE_CURRENCY,
  /** Hours between background updates of the balance. */
  val balanceUpdateHours: Int = DEFAULT_BALANCE_UPDATE_HOURS,
  /** How many price requests a balance update makes at the same time. */
  val balanceParallelism: Int = DEFAULT_BALANCE_PARALLELISM,
  /** What the last backup held; offered again for the next one. */
  val backupScope: BackupScope = BackupScope.WATCHLIST,
  /** Whether the last backup was protected with a password (never the password itself). */
  val backupProtected: Boolean = false,
  /** When Portfolio asks for the phone's lock; off by default. A setting of this phone, never in backups. */
  val portfolioLock: PortfolioLock = PortfolioLock.OFF,
) {
  companion object {
    const val DEFAULT_BALANCE_CURRENCY = "USD"
    const val DEFAULT_BALANCE_UPDATE_HOURS = 24
    const val DEFAULT_BALANCE_PARALLELISM = 5

    /** Choices offered in Settings. */
    val BALANCE_UPDATE_CHOICES = listOf(24, 12, 6)
    val BALANCE_PARALLELISM_RANGE = 1..10

    /** Currencies the exchange rates cover (the European Central Bank's reference rates). */
    val BALANCE_CURRENCIES =
      listOf("USD", "EUR", "GBP", "CHF", "JPY", "CAD", "AUD", "NZD", "SEK", "NOK", "DKK", "PLN", "CZK", "HUF", "CNY", "HKD", "SGD", "KRW", "INR", "BRL", "MXN", "ZAR", "TRY", "ILS")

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
  val sectionOrder: List<AssetGroup> = AssetGroup.entries,
  val balanceCurrency: String = Settings.DEFAULT_BALANCE_CURRENCY,
  val balanceUpdateHours: Int = Settings.DEFAULT_BALANCE_UPDATE_HOURS,
  val balanceParallelism: Int = Settings.DEFAULT_BALANCE_PARALLELISM,
  /** When the balance was last updated, in epoch millis; null before the first update. */
  val balanceUpdatedAtMillis: Long? = null,
  /** [BackupScope.fileTag] of the last backup. */
  val backupScope: String = BackupScope.WATCHLIST.fileTag,
  val backupProtected: Boolean = false,
  /** [PortfolioLock] by name. */
  val portfolioLock: String = PortfolioLock.OFF.name,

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
        sectionOrder = AssetGroup.completeOrder(preferences.value.value.sectionOrder),
        balanceCurrency = preferences.value.value.balanceCurrency,
        balanceUpdateHours = preferences.value.value.balanceUpdateHours,
        balanceParallelism =
          preferences.value.value.balanceParallelism.coerceIn(Settings.BALANCE_PARALLELISM_RANGE),
        backupScope = BackupScope.entries.firstOrNull { it.fileTag == preferences.value.value.backupScope } ?: BackupScope.WATCHLIST,
        backupProtected = preferences.value.value.backupProtected,
        portfolioLock = PortfolioLock.entries.firstOrNull { it.name == preferences.value.value.portfolioLock } ?: PortfolioLock.OFF,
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

  /**
   * Changes what shows and what is saved as one step. A restore saving meanwhile (see [restore])
   * takes the same lock, so each setting ends the same on screen and on disk.
   */
  private fun change(shown: (Settings) -> Settings, saved: (DevicePreferences) -> DevicePreferences) =
    synchronized(changeLock) {
      _settings.update(shown)
      preferences.update(saved)
    }

  private val changeLock = Any()

  fun setAutoRefreshSeconds(seconds: Int) {
    change({ it.copy(autoRefreshSeconds = seconds) }, { it.copy(autoRefreshSeconds = seconds) })
  }

  /**
   * Moves [group] up (negative [offset]) or down among the sections on screen, [shown]; sections
   * that are empty, and so hidden, keep their places and are skipped over.
   */
  fun moveSection(group: AssetGroup, offset: Int, shown: Collection<AssetGroup>) {
    synchronized(changeLock) {
      val order = movedSection(_settings.value.sectionOrder, group, offset, shown)
      if (order == _settings.value.sectionOrder) return
      change({ it.copy(sectionOrder = order) }, { it.copy(sectionOrder = order) })
    }
  }

  fun setBalanceCurrency(currency: String) {
    change({ it.copy(balanceCurrency = currency) }, { it.copy(balanceCurrency = currency) })
  }

  fun setBalanceUpdateHours(hours: Int) {
    change({ it.copy(balanceUpdateHours = hours) }, { it.copy(balanceUpdateHours = hours) })
  }

  fun setBalanceParallelism(requests: Int) {
    val value = requests.coerceIn(Settings.BALANCE_PARALLELISM_RANGE)
    change({ it.copy(balanceParallelism = value) }, { it.copy(balanceParallelism = value) })
  }

  /** When the balance was last updated; device state rather than a setting, kept in the same file. */
  val balanceUpdatedAtMillis: Long?
    get() = preferences.value.value.balanceUpdatedAtMillis

  /** [balanceUpdatedAtMillis] as it changes, for screens open while a background update finishes. */
  val balanceUpdatedAt: Flow<Long?> = preferences.value.map { it.balanceUpdatedAtMillis }.distinctUntilChanged()

  fun setBalanceUpdatedAt(millis: Long) = preferences.update { it.copy(balanceUpdatedAtMillis = millis) }

  /**
   * Saved before returning. If the file cannot be written, the setting goes back to what it was
   * and [java.io.IOException] is thrown: the screen must not show a lock that a restart would lose.
   */
  suspend fun setPortfolioLock(lock: PortfolioLock) =
    // One change at a time, read to rollback: a failed older change must not undo a newer one.
    portfolioLockChanges.withLock {
      val previous = _settings.value.portfolioLock
      _settings.update { it.copy(portfolioLock = lock) }
      try {
        // The file's copy is undone inside the save, before a background write can run.
        preferences.save(rollback = { it.copy(portfolioLock = previous.name) }) { it.copy(portfolioLock = lock.name) }
      } catch (e: java.io.IOException) {
        _settings.update { it.copy(portfolioLock = previous) }
        throw e
      }
    }

  private val portfolioLockChanges = Mutex()

  /** Remembers the choices of a backup, to offer them again. */
  fun setBackupChoice(scope: BackupScope, protected: Boolean) {
    change({ it.copy(backupScope = scope, backupProtected = protected) }, { it.copy(backupScope = scope.fileTag, backupProtected = protected) })
  }

  /**
   * Applies the settings of a restored backup in one go, and saves them before returning. The API
   * key and this device's backup choices stay as they are. Throws [java.io.IOException] if the
   * settings file cannot be written; the new values still apply for this session.
   */
  suspend fun restore(
    autoRefreshSeconds: Int,
    newsSource: NewsSource,
    sectionOrder: List<AssetGroup>,
    balanceCurrency: String,
    balanceUpdateHours: Int,
    balanceParallelism: Int,
  ) {
    val order = AssetGroup.completeOrder(sectionOrder)
    val parallelism = balanceParallelism.coerceIn(Settings.BALANCE_PARALLELISM_RANGE)
    // Shown and saved together: published and committed under the save's lock and the setters'
    // lock, so a setting changed meanwhile ends the same in both, before or after the restore. On a failed write the
    // restored values stay for this session.
    preferences.save(lock = changeLock) { saved ->
      run {
        _settings.update {
          it.copy(
            autoRefreshSeconds = autoRefreshSeconds,
            newsSource = newsSource,
            sectionOrder = order,
            balanceCurrency = balanceCurrency,
            balanceUpdateHours = balanceUpdateHours,
            balanceParallelism = parallelism,
          )
        }
        saved.copy(
          autoRefreshSeconds = autoRefreshSeconds,
          newsSource = newsSource,
          sectionOrder = order,
          balanceCurrency = balanceCurrency,
          balanceUpdateHours = balanceUpdateHours,
          balanceParallelism = parallelism,
        )
      }
    }
  }

  /** Sets the section order alone, for a restored watchlist; saved before returning, see [restore]. */
  suspend fun setSectionOrder(order: List<AssetGroup>) {
    val complete = AssetGroup.completeOrder(order)
    preferences.save(lock = changeLock) { saved ->
      run {
        _settings.update { it.copy(sectionOrder = complete) }
        saved.copy(sectionOrder = complete)
      }
    }
  }

  fun setNewsSource(source: NewsSource) {
    change({ it.copy(newsSource = source) }, { it.copy(newsSource = source) })
  }
}

/** [order] with [group] moved [offset] places among [shown]; hidden sections keep their places. */
internal fun movedSection(
  order: List<AssetGroup>,
  group: AssetGroup,
  offset: Int,
  shown: Collection<AssetGroup>,
): List<AssetGroup> {
  val full = AssetGroup.completeOrder(order)
  val visible = full.filter { it in shown || it == group }
  val from = visible.indexOf(group)
  val to = (from + offset).coerceIn(0, visible.lastIndex)
  if (from == to) return full
  val moved = visible.toMutableList().apply { add(to, removeAt(from)) }.iterator()
  return full.map { if (it in visible) moved.next() else it }
}
