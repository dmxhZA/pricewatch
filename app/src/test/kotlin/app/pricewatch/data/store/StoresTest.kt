package app.pricewatch.data.store

import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import app.pricewatch.data.db.AssetDao
import app.pricewatch.data.db.AssetRow
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.ImportDao
import app.pricewatch.data.db.QuoteRow
import app.pricewatch.data.db.SecretRow
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.ChangeBasis
import app.pricewatch.data.model.Quote
import app.pricewatch.data.news.NewsSource
import app.pricewatch.data.secret.SecretStore
import app.pricewatch.testing.Assets
import app.pricewatch.testing.FakeCipher
import app.pricewatch.testing.openDatabase
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class StoresTest {

  @get:Rule val folder = TemporaryFolder()

  private val cipher = FakeCipher()

  private fun TestScope.writer() = DbWriter(backgroundScope, StandardTestDispatcher(testScheduler))

  /** Set to make every read of the import records fail, as on a database that cannot be read. */
  private var importRecordsUnreadable = false

  private fun apiKeys(): ApiKeyStore {
    val db = openDatabase(folder.root)
    val imports =
      object : ImportDao by db.imports() {
        override fun isDone(name: String): Boolean {
          if (importRecordsUnreadable) throw SQLiteException("cannot read")
          return db.imports().isDone(name)
        }
      }
    return ApiKeyStore(db, SecretStore(db.secrets(), cipher), imports)
  }

  /** Each call opens the stores afresh from disk, like an app restart. */
  private fun TestScope.watchlist(dbWriter: DbWriter = writer()) =
    WatchlistStore(openDatabase(folder.root).assets(), dbWriter)

  private fun TestScope.settings(dbWriter: DbWriter = writer()): SettingsStore {
    val prefs =
      JsonStore(
        File(folder.root, LegacyJsonImport.SETTINGS_FILE),
        DevicePreferences.serializer(),
        DevicePreferences(),
        backgroundScope,
        StandardTestDispatcher(testScheduler),
      )
    return SettingsStore(prefs, apiKeys(), dbWriter)
  }

  private fun runImport() {
    LegacyJsonImport(folder.root, openDatabase(folder.root), apiKeys()).run()
  }

  private fun file(name: String, text: String) = File(folder.root, name).apply { writeText(text) }

  @Test
  fun `the watchlist survives a restart, in order, in sections and with custom names`() = runTest {
    val first = watchlist()
    first.add(Assets.apple)
    first.add(Assets.bitcoin)
    first.add(Assets.stock("IBM"))
    first.add(Assets.euro)
    first.move(Assets.stock("IBM").id, -1)
    first.setGroup(Assets.euro.id, AssetGroup.INDICES)
    first.rename(Assets.bitcoin.id, "  Savings  ")
    runCurrent() // lets the background writes finish

    val reopened = watchlist().assets.value

    assertEquals(listOf("BTC-USD", "IBM", "AAPL", "EUR/USD"), reopened.map { it.symbol })
    assertEquals("Savings", reopened.first().label)
    assertEquals("Savings", reopened.first().displayName)
    assertEquals(Assets.euro.copy(group = AssetGroup.INDICES), reopened.last())
  }

  @Test
  fun `new entries go to the end of their own section`() = runTest {
    val store = watchlist()

    store.add(Assets.apple)
    store.add(Assets.euro)
    store.add(Assets.bitcoin)
    store.add(Assets.stock("IBM"))
    store.add(Assets.ether.copy(group = AssetGroup.OTHER))

    assertEquals(listOf("BTC-USD", "AAPL", "IBM", "EUR/USD", "ETH-USD"), store.assets.value.map { it.symbol })
  }

  @Test
  fun `changing an entry's section puts it at the end of the new one`() = runTest {
    val store = watchlist()
    listOf(Assets.apple, Assets.stock("IBM"), Assets.stock("SPY").copy(group = AssetGroup.INDICES), Assets.bitcoin)
      .forEach { store.add(it) }

    store.setGroup(Assets.apple.id, AssetGroup.INDICES)
    assertEquals(listOf("BTC-USD", "IBM", "SPY", "AAPL"), store.assets.value.map { it.symbol })
    assertEquals(AssetGroup.INDICES, store.assets.value.last().group)

    // Choosing the section it is already in changes nothing.
    store.setGroup(Assets.bitcoin.id, AssetGroup.CRYPTO)
    store.setGroup("not on the list", AssetGroup.STOCKS)
    assertEquals(listOf("BTC-USD", "IBM", "SPY", "AAPL"), store.assets.value.map { it.symbol })
  }

  @Test
  fun `adding the same asset twice keeps one entry`() = runTest {
    val store = watchlist()

    store.add(Assets.apple)
    store.add(Assets.apple.copy(name = "Apple again"))

    assertEquals(listOf(Assets.apple), store.assets.value)
  }

  @Test
  fun `a removed asset can be put back where it was`() = runTest {
    val store = watchlist()
    val (a, b, c) = listOf(Assets.stock("A"), Assets.stock("B"), Assets.stock("C"))
    listOf(Assets.bitcoin, a, b, c, Assets.euro).forEach { store.add(it) }

    store.remove(b.id)
    assertEquals(listOf(Assets.bitcoin, a, c, Assets.euro), store.assets.value)

    store.add(b, index = 2)
    assertEquals(listOf(Assets.bitcoin, a, b, c, Assets.euro), store.assets.value)
  }

  @Test
  fun `moving stays within the section and stops at its ends`() = runTest {
    val store = watchlist()
    val (a, b, c) = listOf(Assets.stock("A"), Assets.stock("B"), Assets.stock("C"))
    listOf(Assets.bitcoin, a, b, c, Assets.euro).forEach { store.add(it) }
    fun symbols() = store.assets.value.map { it.symbol }

    // The first and last stock do not leave Stocks for the neighbouring sections.
    store.move(a.id, -1)
    store.move(c.id, 1)
    assertEquals(listOf("BTC-USD", "A", "B", "C", "EUR/USD"), symbols())

    store.move(a.id, 1)
    assertEquals(listOf("BTC-USD", "B", "A", "C", "EUR/USD"), symbols())

    store.move(c.id, -2)
    assertEquals(listOf("BTC-USD", "C", "B", "A", "EUR/USD"), symbols())

    // Alone in its section, an entry cannot move at all.
    store.move(Assets.bitcoin.id, 1)
    store.move("not on the list", 1)
    assertEquals(listOf("BTC-USD", "C", "B", "A", "EUR/USD"), symbols())
  }

  @Test
  fun `each type suggests the section it belongs in`() {
    assertEquals(AssetGroup.STOCKS, AssetType.STOCK.suggestedGroup)
    assertEquals(AssetGroup.INDICES, AssetType.ETF.suggestedGroup)
    assertEquals(AssetGroup.INDICES, AssetType.INDEX.suggestedGroup)
    assertEquals(AssetGroup.INDICES, AssetType.FUND.suggestedGroup)
    assertEquals(AssetGroup.CRYPTO, AssetType.CRYPTO.suggestedGroup)
    assertEquals(AssetGroup.OTHER, AssetType.FOREX.suggestedGroup)
    assertEquals(AssetGroup.OTHER, AssetType.COMMODITY.suggestedGroup)
  }

  @Test
  fun `an empty name restores the provider's name`() = runTest {
    val store = watchlist()
    store.add(Assets.apple)

    store.rename(Assets.apple.id, "My fruit")
    assertEquals("My fruit", store.assets.value.single().displayName)

    store.rename(Assets.apple.id, "   ")
    assertNull(store.assets.value.single().label)
    assertEquals("Apple Inc.", store.assets.value.single().displayName)
  }

  @Test
  fun `every kind of change to the watchlist is saved`() = runTest {
    val store = watchlist()
    val (a, b, c) = listOf(Assets.stock("A"), Assets.stock("B"), Assets.stock("C"))
    listOf(a, b, c, Assets.bitcoin, Assets.euro).forEach { store.add(it) }
    store.remove(b.id)
    store.move(c.id, -1)
    store.setGroup(Assets.euro.id, AssetGroup.CRYPTO)
    store.rename(a.id, "First")
    store.add(b, index = 1)
    runCurrent()

    assertEquals(store.assets.value, watchlist().assets.value)
  }

  @Test
  fun `settings survive a restart`() = runTest {
    val first = settings()
    assertEquals(Settings(), first.settings.value)
    first.setTwelveDataApiKey("  abc123 ")
    first.setAutoRefreshSeconds(900)
    runCurrent() // lets the background writes finish

    assertEquals(Settings(twelveDataApiKey = "abc123", autoRefreshSeconds = 900), settings().settings.value)
  }

  @Test
  fun `the API key is stored encrypted in the database, never in settings json`() = runTest {
    settings().setTwelveDataApiKey("secret-key-123")
    runCurrent()

    val stored = openDatabase(folder.root).secrets().get(SecretStore.TWELVE_DATA_API_KEY)!!.value
    assertArrayEquals(cipher.encrypt(SecretStore.TWELVE_DATA_API_KEY, "secret-key-123"), stored)
    assertFalse(String(stored).contains("secret-key-123"))
    val prefs = File(folder.root, LegacyJsonImport.SETTINGS_FILE)
    assertFalse(prefs.exists() && prefs.readText().contains("secret-key-123"))
  }

  @Test
  fun `clearing the API key deletes it`() = runTest {
    settings().setTwelveDataApiKey("k")
    runCurrent()
    settings().setTwelveDataApiKey("   ")
    runCurrent()

    assertNull(openDatabase(folder.root).secrets().get(SecretStore.TWELVE_DATA_API_KEY))
    assertEquals("", settings().settings.value.twelveDataApiKey)
  }

  @Test
  fun `a key that no longer decrypts is dropped, so the user is asked again`() = runTest {
    val db = openDatabase(folder.root)
    // Stored under another name, so it fails authentication like a tampered or orphaned value.
    db.secrets().put(SecretRow(SecretStore.TWELVE_DATA_API_KEY, cipher.encrypt("other", "k")))

    assertEquals("", settings().settings.value.twelveDataApiKey)
    assertNull(db.secrets().get(SecretStore.TWELVE_DATA_API_KEY))
  }

  @Test
  fun `version 1_1 JSON files are moved into the database`() = runTest {
    file(
      "watchlist.json",
      """
      [
        {"provider":"TWELVE_DATA","symbol":"SPY","name":"SPDR S&P 500 ETF Trust","type":"ETF","exchange":"NYSE"},
        {"provider":"COINBASE","symbol":"ETH-USD","name":"Ethereum","type":"CRYPTO","exchange":"Coinbase"},
        {"provider":"TWELVE_DATA","symbol":"AAPL","name":"Apple Inc.","type":"STOCK","exchange":"NASDAQ","label":"Mine"},
        {"provider":"COINBASE","symbol":"BTC-USD","name":"Bitcoin","type":"CRYPTO","exchange":"Coinbase","group":"OTHER"}
      ]
      """,
    )
    file(
      "quotes.json",
      """{"COINBASE|ETH-USD|Coinbase":{"price":3000.5,"change":1.0,"changePercent":0.1,"changeBasis":"ROLLING_24H","fetchedAtMillis":5}}""",
    )
    file("settings.json", """{"twelveDataApiKey":"legacy-key","autoRefreshSeconds":60,"somethingNew":true}""")

    runImport()

    val assets = watchlist().assets.value
    // Files from before sections existed get suggested sections, keeping the order within them.
    assertEquals(listOf("ETH-USD", "AAPL", "SPY", "BTC-USD"), assets.map { it.symbol })
    assertEquals(listOf(AssetGroup.CRYPTO, AssetGroup.STOCKS, AssetGroup.INDICES, AssetGroup.OTHER), assets.map { it.group })
    assertEquals("Mine", assets[1].label)
    val quote = openDatabase(folder.root).quotes().all().single()
    assertEquals(3000.5, quote.price, 0.0)
    assertEquals(Settings("legacy-key", 60), settings().settings.value)

    assertFalse(File(folder.root, "watchlist.json").exists())
    assertFalse(File(folder.root, "quotes.json").exists())
    val prefs = File(folder.root, "settings.json").readText()
    assertFalse("the plain-text key is gone", prefs.contains("legacy-key"))
    assertTrue("other preferences stay", prefs.contains("\"autoRefreshSeconds\":60"))
  }

  @Test
  fun `the import can run again without changing anything`() = runTest {
    file("watchlist.json", """[{"provider":"TWELVE_DATA","symbol":"AAPL","name":"Apple Inc.","type":"STOCK"}]""")
    file("settings.json", """{"twelveDataApiKey":"k","autoRefreshSeconds":60}""")
    runImport()
    val prefs = File(folder.root, "settings.json").readText()

    runImport()

    assertEquals(listOf("AAPL"), watchlist().assets.value.map { it.symbol })
    assertEquals(prefs, File(folder.root, "settings.json").readText())
    assertEquals("k", settings().settings.value.twelveDataApiKey)
  }

  @Test
  fun `damaged JSON files are dropped and the app starts empty`() = runTest {
    file("watchlist.json", "{ this is not a watchlist")
    file("quotes.json", "[")
    file("settings.json", "nope")

    runImport()

    assertTrue(watchlist().assets.value.isEmpty())
    assertFalse(File(folder.root, "watchlist.json").exists())
    assertFalse(File(folder.root, "quotes.json").exists())
    assertEquals(Settings(), settings().settings.value)
  }

  @Test
  fun `a failed watchlist write is made good by the next one`() = runTest {
    val db = openDatabase(folder.root)
    var failNext = false
    val flaky =
      object : AssetDao by db.assets() {
        override fun apply(upserts: List<AssetRow>, deletes: Collection<String>) {
          if (failNext) {
            failNext = false
            throw SQLiteFullException("disk full")
          }
          db.assets().apply(upserts, deletes)
        }
      }
    val store = WatchlistStore(flaky, writer())
    store.add(Assets.apple)
    runCurrent()

    failNext = true
    store.add(Assets.bitcoin) // lost on disk for now
    runCurrent()
    store.add(Assets.stock("IBM"))
    runCurrent()

    assertEquals(listOf("BTC-USD", "AAPL", "IBM"), watchlist().assets.value.map { it.symbol })
  }

  @Test
  fun `a write that throws something other than a database error does not stop later writes`() = runTest {
    // One queue for both stores, as in the app: the watchlist write must run after the failure.
    val dbWriter = writer()
    val store = settings(dbWriter)
    cipher.unavailable = true
    store.setTwelveDataApiKey("k") // encryption fails in the background
    runCurrent()
    cipher.unavailable = false

    val list = watchlist(dbWriter)
    list.add(Assets.apple)
    runCurrent()

    assertEquals(listOf(Assets.apple), watchlist().assets.value)
  }

  @Test
  fun `a Keystore that is temporarily unavailable does not delete the stored key`() = runTest {
    settings().setTwelveDataApiKey("keep-me")
    runCurrent()

    cipher.unavailable = true
    assertEquals("", settings().settings.value.twelveDataApiKey)
    assertTrue(openDatabase(folder.root).secrets().get(SecretStore.TWELVE_DATA_API_KEY) != null)

    cipher.unavailable = false
    assertEquals("keep-me", settings().settings.value.twelveDataApiKey)
  }

  @Test
  fun `a 1_1 key that could not be moved yet keeps working and survives other settings changes`() = runTest {
    file("settings.json", """{"twelveDataApiKey":"legacy-key","autoRefreshSeconds":60}""")
    cipher.unavailable = true
    runImport()
    cipher.unavailable = false

    val store = settings()
    assertEquals("the key from the file is used meanwhile", "legacy-key", store.settings.value.twelveDataApiKey)
    store.setAutoRefreshSeconds(900)
    runCurrent()
    assertTrue(File(folder.root, "settings.json").readText().contains("legacy-key"))

    runImport() // the next start, with the Keystore back
    assertFalse(File(folder.root, "settings.json").readText().contains("legacy-key"))
    assertEquals(Settings("legacy-key", 900), settings().settings.value)
  }

  @Test
  fun `a key entered by the user replaces a 1_1 key that was never moved`() = runTest {
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")
    cipher.unavailable = true
    runImport()
    cipher.unavailable = false

    settings().setTwelveDataApiKey("new-key")
    runCurrent()
    runImport()

    assertEquals("new-key", settings().settings.value.twelveDataApiKey)
    assertFalse(File(folder.root, "settings.json").readText().contains("legacy-key"))
  }

  @Test
  fun `a finished import is not repeated if its files are still there`() = runTest {
    val oldWatchlist = """[{"provider":"TWELVE_DATA","symbol":"AAPL","name":"Apple Inc.","type":"STOCK"}]"""
    file("watchlist.json", oldWatchlist)
    file("settings.json", """{"twelveDataApiKey":"old-key"}""")
    runImport()
    val store = settings()
    store.setTwelveDataApiKey("new-key")
    watchlist().remove(Assets.apple.copy(exchange = null, currency = null).id)
    runCurrent()

    // As if deleting and rewriting the files had failed.
    file("watchlist.json", oldWatchlist)
    file("settings.json", """{"twelveDataApiKey":"old-key"}""")
    runImport()

    assertTrue(watchlist().assets.value.isEmpty())
    assertEquals("new-key", settings().settings.value.twelveDataApiKey)
    assertFalse(File(folder.root, "watchlist.json").exists())
    assertFalse(File(folder.root, "settings.json").readText().contains("old-key"))
  }

  @Test
  fun `a retried import keeps what the user changed after an earlier attempt failed`() = runTest {
    // An earlier start could not import, and the user built a watchlist meanwhile.
    val store = watchlist()
    store.add(Assets.apple)
    store.rename(Assets.apple.id, "Mine")
    store.add(Assets.bitcoin)
    runCurrent()
    val db = openDatabase(folder.root)
    db.quotes().upsert(listOf(QuoteRow.of(Assets.bitcoin.id, Quote(90_000.0, 0.0, 0.0, ChangeBasis.ROLLING_24H, fetchedAtMillis = 100))))
    file(
      "watchlist.json",
      """
      [
        {"provider":"TWELVE_DATA","symbol":"AAPL","name":"Apple Inc.","type":"STOCK","exchange":"NASDAQ","currency":"USD"},
        {"provider":"TWELVE_DATA","symbol":"SPY","name":"SPDR S&P 500 ETF Trust","type":"ETF","exchange":"NYSE"},
        {"provider":"COINBASE","symbol":"ETH-USD","name":"Ethereum","type":"CRYPTO","exchange":"Coinbase"}
      ]
      """,
    )
    file(
      "quotes.json",
      """{"${Assets.bitcoin.id}":{"price":1.0,"change":0,"changePercent":0,"changeBasis":"ROLLING_24H","fetchedAtMillis":5}}""",
    )

    runImport()

    val assets = watchlist().assets.value
    assertEquals(listOf("BTC-USD", "ETH-USD", "AAPL", "SPY"), assets.map { it.symbol })
    assertEquals("the user's name is kept", "Mine", assets.single { it.symbol == "AAPL" }.label)
    assertEquals("the newer quote is kept", 90_000.0, db.quotes().all().single().price, 0.0)
  }

  @Test
  fun `a key that fails to save does not lose the 1_1 key`() = runTest {
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")
    cipher.unavailable = true
    runImport()

    settings().setTwelveDataApiKey("new-key") // cannot be encrypted either
    runCurrent()
    assertTrue(File(folder.root, "settings.json").readText().contains("legacy-key"))

    cipher.unavailable = false
    runImport() // the next start
    assertEquals("legacy-key", settings().settings.value.twelveDataApiKey)
  }

  @Test
  fun `a key the user saved is never replaced by the 1_1 key`() = runTest { keepsUsersChoiceOverLegacyKey("new-key") }

  @Test
  fun `a key the user cleared is never replaced by the 1_1 key`() = runTest { keepsUsersChoiceOverLegacyKey("") }

  private fun TestScope.keepsUsersChoiceOverLegacyKey(choice: String) {
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")
    cipher.unavailable = true
    runImport()
    cipher.unavailable = false

    settings().setTwelveDataApiKey(choice)
    runCurrent()
    // As if removing the 1.1 key from the file had failed.
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")
    runImport()

    assertEquals(choice, settings().settings.value.twelveDataApiKey)
    assertFalse(File(folder.root, "settings.json").readText().contains("legacy-key"))
  }

  @Test
  fun `a key whose save failed is saved when it is entered again`() = runTest {
    val store = settings()
    cipher.unavailable = true
    store.setTwelveDataApiKey("k")
    runCurrent()
    cipher.unavailable = false

    store.setTwelveDataApiKey("k") // the same value as in memory
    runCurrent()

    assertEquals("k", settings().settings.value.twelveDataApiKey)
  }

  @Test
  fun `an unreadable import record neither imports nor uses the 1_1 key`() = runTest {
    // The user cleared the key, but removing the 1.1 key from the file failed.
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")
    cipher.unavailable = true
    runImport()
    cipher.unavailable = false
    settings().setTwelveDataApiKey("")
    runCurrent()
    file("settings.json", """{"twelveDataApiKey":"legacy-key"}""")

    importRecordsUnreadable = true
    runImport()
    assertNull(openDatabase(folder.root).secrets().get(SecretStore.TWELVE_DATA_API_KEY))
    assertEquals("", settings().settings.value.twelveDataApiKey)

    importRecordsUnreadable = false
    runImport() // the next start
    assertEquals("", settings().settings.value.twelveDataApiKey)
    assertFalse(File(folder.root, "settings.json").readText().contains("legacy-key"))
  }

  @Test
  fun `the news source survives a restart, and older files default to yahoo`() = runTest {
    file("settings.json", """{"autoRefreshSeconds":60}""")
    assertEquals(NewsSource.YAHOO, settings().settings.value.newsSource)

    settings().setNewsSource(NewsSource.GOOGLE)
    runCurrent()

    assertEquals(NewsSource.GOOGLE, settings().settings.value.newsSource)
    assertEquals(60, settings().settings.value.autoRefreshSeconds)
  }

  @Test
  fun `sections move past the ones on screen, and hidden ones keep their place`() {
    val (crypto, stocks, indices, other) = AssetGroup.entries
    val all = AssetGroup.entries

    assertEquals(listOf(indices, crypto, stocks, other), movedSection(all, indices, -2, all))
    assertEquals(listOf(stocks, indices, other, crypto), movedSection(all, crypto, 3, all))
    // At the top already, or past the end: nothing changes.
    assertEquals(all, movedSection(all, crypto, -1, all))
    assertEquals(all, movedSection(all, other, 5, all))

    // Stocks is empty and not shown: Indices moves up past it to the top, and Stocks keeps its slot.
    val shown = setOf(crypto, indices, other)
    assertEquals(listOf(indices, stocks, crypto, other), movedSection(all, indices, -1, shown))
  }

  @Test
  fun `the section order survives a restart and is completed when a section is missing`() = runTest {
    file("settings.json", """{"sectionOrder":["OTHER","CRYPTO"]}""")
    assertEquals(
      listOf(AssetGroup.OTHER, AssetGroup.CRYPTO, AssetGroup.STOCKS, AssetGroup.INDICES),
      settings().settings.value.sectionOrder,
    )

    settings().moveSection(AssetGroup.INDICES, -3, AssetGroup.entries)
    runCurrent()

    assertEquals(
      listOf(AssetGroup.INDICES, AssetGroup.OTHER, AssetGroup.CRYPTO, AssetGroup.STOCKS),
      settings().settings.value.sectionOrder,
    )
  }

  @Test
  fun `balance settings survive a restart, and older files use the defaults`() = runTest {
    file("settings.json", """{"autoRefreshSeconds":60}""")
    val defaults = settings().settings.value
    assertEquals("USD", defaults.balanceCurrency)
    assertEquals(24, defaults.balanceUpdateHours)
    assertEquals(5, defaults.balanceParallelism)

    val store = settings()
    store.setBalanceCurrency("EUR")
    store.setBalanceUpdateHours(6)
    store.setBalanceParallelism(42) // more than allowed
    store.setBalanceUpdatedAt(1234L)
    runCurrent()

    val reopened = settings()
    assertEquals("EUR", reopened.settings.value.balanceCurrency)
    assertEquals(6, reopened.settings.value.balanceUpdateHours)
    assertEquals(Settings.BALANCE_PARALLELISM_RANGE.last, reopened.settings.value.balanceParallelism)
    assertEquals(1234L, reopened.balanceUpdatedAtMillis)
  }
}
