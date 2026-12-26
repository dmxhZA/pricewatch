package app.pricewatch

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.pricewatch.data.MarketRepository
import app.pricewatch.data.balance.AssetRemoval
import app.pricewatch.data.balance.BalanceRepository
import app.pricewatch.data.balance.BalanceUpdater
import app.pricewatch.data.balance.BalanceWorker
import app.pricewatch.data.balance.ExchangeRates
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.export.Exporter
import app.pricewatch.data.security.PortfolioGuard
import app.pricewatch.ui.lock.BiometricUnlocker
import app.pricewatch.ui.lock.UnlockBroker
import app.pricewatch.ui.lock.Unlocker
import app.pricewatch.data.export.Importer
import app.pricewatch.data.history.PriceHistory
import app.pricewatch.data.history.Resolution
import app.pricewatch.data.model.DataException
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.news.GoogleNews
import app.pricewatch.data.news.NewsRepository
import app.pricewatch.data.news.YahooNews
import app.pricewatch.data.secret.KeystoreSecretCipher
import app.pricewatch.data.secret.SecretCipher
import app.pricewatch.data.secret.SecretStore
import app.pricewatch.data.source.CoinbaseSource
import app.pricewatch.data.source.Http
import app.pricewatch.data.source.OkHttpHttp
import app.pricewatch.data.source.TwelveDataSource
import app.pricewatch.data.store.ApiKeyStore
import app.pricewatch.data.store.DevicePreferences
import app.pricewatch.data.store.JsonStore
import app.pricewatch.data.store.LegacyJsonImport
import app.pricewatch.data.store.QuoteStore
import app.pricewatch.data.store.SettingsStore
import app.pricewatch.data.store.WatchlistStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's few long-lived objects, wired by hand. Everything lives under [storageDir] (the app's
 * private storage): the watchlist, quotes, charts and the encrypted API key in one SQLite database,
 * and device preferences in `settings.json`. Nothing is sent anywhere except the price requests to
 * the two data providers and, for headlines, requests to the one news feed chosen in Settings.
 */
class AppContainer(
  context: Context,
  storageDir: File,
  http: Http = OkHttpHttp(),
  clock: () -> Long = System::currentTimeMillis,
  scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
  ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  cipher: SecretCipher = KeystoreSecretCipher(),
  /** Schedules the background balance update every given number of hours; tests leave it out. */
  scheduleBalanceUpdates: ((Int) -> Unit)? = null,
  /** Asks for the phone's lock for Portfolio; tests answer without a prompt. */
  val unlocker: Unlocker = BiometricUnlocker(),
  /** For how long the app was away: forward-only and counting sleep, unlike [clock]. */
  elapsedClock: () -> Long = SystemClock::elapsedRealtime,
) {
  val database = PriceDatabase.open(context, File(storageDir, PriceDatabase.FILE_NAME))

  private val writer = DbWriter(scope, ioDispatcher)

  private val apiKeys = ApiKeyStore(database, SecretStore(database.secrets(), cipher))

  init {
    // Must run before the stores below read the database.
    LegacyJsonImport(storageDir, database, apiKeys).run()
  }

  val settingsStore =
    SettingsStore(
      JsonStore(
        File(storageDir, LegacyJsonImport.SETTINGS_FILE),
        DevicePreferences.serializer(),
        DevicePreferences(),
        scope,
        ioDispatcher,
      ),
      apiKeys,
      writer,
    )

  val watchlistStore = WatchlistStore(database.assets(), writer)

  /** Whether Portfolio is unlocked, when its lock is on. */
  val portfolioGuard = PortfolioGuard({ settingsStore.settings.value.portfolioLock }, elapsedClock)

  /** Unlock prompts and their outcomes, across the phone turning. */
  val unlockBroker = UnlockBroker()

  val twelveData = TwelveDataSource(http, apiKey = { settingsStore.settings.value.twelveDataApiKey }, clock = clock)

  val coinbase = CoinbaseSource(http, clock)

  /** Every watchlist asset's price history in tiers, shared by charts and the portfolio. */
  val priceHistory = PriceHistory(database.prices(), listOf(twelveData, coinbase), writer, ioDispatcher, clock) { id ->
      watchlistStore.assets.value.any { it.id == id }
    }

  val repository =
    MarketRepository(
      sources = listOf(twelveData, coinbase),
      quoteStore = QuoteStore(database.quotes(), writer),
      history = priceHistory,
      writer = writer,
      clock = clock,
    )

  val news =
    NewsRepository(
      feeds = listOf(YahooNews(http), GoogleNews(http)),
      source = { settingsStore.settings.value.newsSource },
      clock = clock,
    )

  val balance = BalanceRepository(database.holdings(), database.balance(), writer, clock)

  val exchangeRates = ExchangeRates(http, database.exchangeRates())

  val assetRemoval = AssetRemoval(watchlistStore, balance, priceHistory)

  val balanceUpdater =
    BalanceUpdater(
      balance = balance,
      balanceDao = database.balance(),
      history = priceHistory,
      rates = exchangeRates,
      settings = { settingsStore.settings.value },
      onUpdated = settingsStore::setBalanceUpdatedAt,
      ioDispatcher = ioDispatcher,
      clock = clock,
    )

  /** Backups never include the API key; see docs/data-format.md. */
  val exporter =
    Exporter(
      watchlistStore,
      settingsStore,
      balance,
      appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull(),
      clock = clock,
    )

  val importer = Importer(watchlistStore, settingsStore, balance, balanceUpdater, repository)

  /**
   * Brings the daily history of every watchlist asset up to date, at most the chosen number at a
   * time; for the background job. Failures are left for the next run.
   */
  suspend fun syncDailyHistory() {
    val permits = Semaphore(settingsStore.settings.value.balanceParallelism)
    coroutineScope {
      watchlistStore.assets.value.forEach { asset ->
        launch {
          permits.withPermit {
            // Removed while waiting: its history is gone and must not be downloaded again.
            if (watchlistStore.assets.value.none { it.id == asset.id }) return@withPermit
            try {
              priceHistory.sync(asset, Resolution.D1)
            } catch (e: DataException) {
              Log.w("AppContainer", "Could not update the history of ${asset.symbol}", e)
            }
          }
        }
      }
    }
  }

  init {
    repository.retainOnly(watchlistStore.assets.value.map { it.id }.toSet())
    if (scheduleBalanceUpdates != null) {
      // Follows the frequency chosen in Settings.
      scope.launch {
        settingsStore.settings.map { it.balanceUpdateHours }.distinctUntilChanged().collect { scheduleBalanceUpdates(it) }
      }
    }
    // A new balance currency converts what is recorded; prices are not fetched again. This also
    // runs at start, so a conversion that failed (offline, say) is tried again.
    scope.launch {
      settingsStore.settings.map { it.balanceCurrency }.distinctUntilChanged().collect {
        try {
          balanceUpdater.convert()
        } catch (e: DataException) {
          // The history stays in its old currency, labelled as such, until a later try succeeds.
          Log.w("AppContainer", "Could not convert the balance into $it", e)
        }
      }
    }
  }
}

open class PriceWatchApplication : Application() {
  /** Created on first use; tests substitute a container with canned network responses. */
  open val container: AppContainer by lazy {
    AppContainer(this, filesDir, scheduleBalanceUpdates = { hours -> BalanceWorker.schedule(this, hours) })
  }
}
