package app.pricewatch

import android.app.Application
import android.content.Context
import app.pricewatch.data.MarketRepository
import app.pricewatch.data.db.DbWriter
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

  val twelveData = TwelveDataSource(http, apiKey = { settingsStore.settings.value.twelveDataApiKey }, clock = clock)

  val coinbase = CoinbaseSource(http, clock)

  val repository =
    MarketRepository(
      sources = listOf(twelveData, coinbase),
      quoteStore = QuoteStore(database.quotes(), writer),
      charts = database.charts(),
      writer = writer,
      ioDispatcher = ioDispatcher,
      clock = clock,
    )

  val news =
    NewsRepository(
      feeds = listOf(YahooNews(http), GoogleNews(http)),
      source = { settingsStore.settings.value.newsSource },
      clock = clock,
    )

  init {
    repository.retainOnly(watchlistStore.assets.value.map { it.id }.toSet())
  }
}

open class PriceWatchApplication : Application() {
  /** Created on first use; tests substitute a container with canned network responses. */
  open val container: AppContainer by lazy { AppContainer(this, filesDir) }
}
