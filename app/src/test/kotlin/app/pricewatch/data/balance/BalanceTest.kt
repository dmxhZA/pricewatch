package app.pricewatch.data.balance

import android.database.sqlite.SQLiteFullException
import app.pricewatch.data.db.BalanceDao
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.HeldAssetRow
import app.pricewatch.data.db.HoldingDao
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.history.Bars
import app.pricewatch.data.history.PriceHistory
import app.pricewatch.data.history.Resolution
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.model.Quote
import app.pricewatch.data.model.SearchResult
import app.pricewatch.data.source.HttpResponse
import app.pricewatch.data.source.MarketDataSource
import app.pricewatch.data.store.Settings
import app.pricewatch.testing.Assets
import app.pricewatch.testing.FakeHttp
import app.pricewatch.testing.ok
import app.pricewatch.testing.openDatabase
import app.pricewatch.ui.balance.BalanceViewModel
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BalanceTest {

  @get:Rule val folder = TemporaryFolder()

  private fun day(text: String) = LocalDate.parse(text)

  private fun bar(date: String, close: Double) =
    Candle(day(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), close, close, close, close)

  /** Daily closes the test sets per symbol; counts calls and how many run at once. */
  private class DailySource(override val provider: Provider) : MarketDataSource {
    val bars = mutableMapOf<String, List<Candle>>()
    val failing = mutableSetOf<String>()
    var gate: CompletableDeferred<Unit>? = null
    val running = AtomicInteger()
    var mostAtOnce = 0
    val calls = mutableListOf<Pair<String, Long>>()

    override suspend fun search(query: String) = SearchResult(emptyList())

    override fun quotes(assets: List<Asset>): Flow<Pair<Asset, Result<Quote>>> = emptyFlow()

    override suspend fun bars(asset: Asset, resolution: Resolution, fromMillis: Long): Bars {
      calls += asset.symbol to fromMillis
      val now = running.incrementAndGet()
      synchronized(this) { mostAtOnce = maxOf(mostAtOnce, now) }
      try {
        gate?.await()
        if (asset.symbol in failing) throw DataException(ErrorKind.NETWORK)
        // Only what was asked for, as a provider answers.
        return Bars(bars[asset.symbol].orEmpty().filter { it.timeMillis >= fromMillis })
      } finally {
        running.decrementAndGet()
      }
    }
  }

  private inner class Fixture(
    scope: TestScope,
    today: String,
    settings: Settings = Settings(),
    rates: FakeHttp? = null,
    holdingDao: (PriceDatabase) -> HoldingDao = { it.holdings() },
    balanceDao: (PriceDatabase) -> BalanceDao = { it.balance() },
  ) {
    var today = day(today)
    var settings = settings
    val db: PriceDatabase = openDatabase(folder.root)
    val stocks = DailySource(Provider.TWELVE_DATA)
    val crypto = DailySource(Provider.COINBASE)
    val http = rates ?: FakeHttp { HttpResponse(503, "") }
    val io = StandardTestDispatcher(scope.testScheduler)
    val writer = DbWriter(scope.backgroundScope, io)
    val clock = { this.today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(holdingDao(db), db.balance(), writer, clock = clock, zone = { ZoneOffset.UTC })
    val history = PriceHistory(db.prices(), listOf(stocks, crypto), writer, io, clock)
    var updatedAt: Long? = null
    val updater =
      BalanceUpdater(
        balance,
        balanceDao(db),
        history,
        ExchangeRates(http),
        settings = { this.settings },
        onUpdated = { updatedAt = it },
        ioDispatcher = io,
      )

    fun totals() = balance.history.associate { it.date.toString() to it.total }

    val historyCurrency: String
      get() = balance.historyCurrency(settings.balanceCurrency)

    fun value(date: String, asset: Asset) = balance.days.value.single { it.date == date && it.assetId == asset.id }.value

    /** The repository as the app would load it after a restart. */
    fun reopened() = BalanceRepository(openDatabase(folder.root).holdings(), openDatabase(folder.root).balance(), writer, clock, { ZoneOffset.UTC })
  }

  @Test
  fun `the amount held on a day is the latest change on or before it`() {
    val held =
      HoldingHistory(
        listOf(
          HoldingChangeRow("A", "2026-12-01", 2.0),
          HoldingChangeRow("A", "2026-12-10", 0.5),
          HoldingChangeRow("A", "2026-12-15", 0.0),
        )
      )
    assertEquals(0.0, held.on("A", day("2026-11-30")), 0.0)
    assertEquals(2.0, held.on("A", day("2026-12-09")), 0.0)
    assertEquals(0.5, held.on("A", day("2026-12-10")), 0.0)
    assertEquals(0.0, held.on("A", day("2026-12-20")), 0.0)
    assertEquals(0.0, held.on("B", day("2026-12-20")), 0.0)
  }

  @Test
  fun `weekends carry the last close and rate, and values are converted`() {
    val euroStock = Asset(Provider.TWELVE_DATA, "SAP", "SAP SE", AssetType.STOCK, "XETR", "EUR")
    val held = HoldingHistory(listOf(HoldingChangeRow("TWELVE_DATA|SAP|XETR", "2026-12-01", 10.0)))
    // Friday Dec 4 has a bar and a rate; the weekend has neither.
    val rates = mapOf(day("2026-12-04") to mapOf("EUR" to 0.8))
    val valued =
      BalanceUpdater.valueDays(
        listOf(day("2026-12-04"), day("2026-12-05"), day("2026-12-06")),
        listOf(euroStock to listOf(bar("2026-12-04", 200.0))),
        held,
        base = "USD",
        rates = rates,
      )

    // 10 × 200 EUR = 2,000 EUR = 2,500 USD, every day.
    assertEquals(listOf(2500.0, 2500.0, 2500.0), valued.rows.map { it.value })
    assertEquals(listOf("2026-12-04", "2026-12-05", "2026-12-06"), valued.rows.map { it.date })
    assertTrue(valued.missingRates.isEmpty())

    val noRate =
      BalanceUpdater.valueDays(
        listOf(day("2026-12-04")),
        listOf(euroStock to listOf(bar("2026-12-04", 200.0))),
        held,
        base = "USD",
        rates = emptyMap(),
      )
    assertNull(noRate.rows.single().value)
    assertEquals(setOf("EUR"), noRate.missingRates)
  }

  @Test
  fun `an update records every day since the last one, with the amounts held then`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] =
      listOf(bar("2026-12-01", 100.0), bar("2026-12-02", 110.0), bar("2026-12-03", 120.0), bar("2026-12-04", 130.0))
    f.balance.setHolding(Assets.bitcoin, 2.0)
    runCurrent()

    f.updater.update()
    assertEquals(mapOf("2026-12-03" to 240.0), f.totals())
    assertTrue(f.updatedAt != null)

    // Two days later, after selling half on Dec 5.
    f.today = day("2026-12-04")
    f.updater.update()
    f.today = day("2026-12-05")
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.updater.update()

    assertEquals(mapOf("2026-12-03" to 240.0, "2026-12-04" to 260.0, "2026-12-05" to 130.0), f.totals())
    // Each run starts from the last recorded day, with some earlier days for weekend closes.
  }

  @Test
  fun `no more requests run at once than the setting allows`() = runTest {
    val f = Fixture(this, today = "2026-12-03", settings = Settings(balanceParallelism = 2))
    val stocks = (1..5).map { Assets.stock("S$it") }
    stocks.forEach {
      f.stocks.bars[it.symbol] = listOf(bar("2026-12-03", 10.0))
      f.balance.setHolding(it, 1.0)
    }
    runCurrent()
    val gate = CompletableDeferred<Unit>()
    f.stocks.gate = gate

    val job = launch { f.updater.update() }
    runCurrent()
    assertEquals(2, f.stocks.running.get())
    gate.complete(Unit)
    job.join()

    assertEquals(2, f.stocks.mostAtOnce)
    assertEquals(5, f.stocks.calls.size)
    assertEquals(mapOf("2026-12-03" to 50.0), f.totals())
  }

  @Test
  fun `an asset that fails keeps what was recorded and is retried next time`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    f.updater.update()
    assertEquals(mapOf("2026-12-03" to 110.0), f.totals())

    f.crypto.failing += Assets.ether.symbol
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 200.0))
    val update = f.updater.update()

    assertEquals(listOf(Assets.ether), update.failed)
    assertEquals("ether's earlier value is kept", mapOf("2026-12-03" to 210.0), f.totals())
  }

  @Test
  fun `holdings in another currency are converted, and kept as they were when rates fail`() = runTest {
    var ratesAnswer: HttpResponse = ok("""{"base":"EUR","rates":{"2026-12-03":{"USD":1.25}}}""")
    val f = Fixture(this, today = "2026-12-03", settings = Settings(balanceCurrency = "EUR"), rates = FakeHttp { ratesAnswer })
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()

    f.updater.update()
    assertEquals("100 USD is 80 EUR", mapOf("2026-12-03" to 80.0), f.totals())
    assertEquals("EUR", f.http.requests.single().query["base"])

    ratesAnswer = HttpResponse(503, "")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 300.0))
    val update = f.updater.update()
    assertEquals(listOf(Assets.bitcoin), update.failed)
    assertEquals(mapOf("2026-12-03" to 80.0), f.totals())
  }

  @Test
  fun `a new balance currency converts what is recorded without fetching prices`() = runTest {
    val f = Fixture(this, today = "2026-12-03", rates = FakeHttp { ok("""{"base":"EUR","rates":{"2026-12-01":{"USD":2.0}}}""") })
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.updater.update()
    val priceCalls = f.crypto.calls.size

    f.settings = f.settings.copy(balanceCurrency = "EUR")
    f.updater.convert()
    assertEquals("EUR", f.historyCurrency)

    assertEquals(mapOf("2026-12-03" to 50.0), f.totals())
    assertEquals(priceCalls, f.crypto.calls.size)
  }

  @Test
  fun `nothing owned means nothing to do`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    val update = f.updater.update()
    assertNull(update.from)
    assertTrue(f.crypto.calls.isEmpty())
    assertNull(f.updatedAt)
  }

  @Test
  fun `amounts accept a comma or a point, and blank means none`() {
    assertEquals(0.25, BalanceViewModel.parseAmount("0,25")!!, 0.0)
    assertEquals(0.25, BalanceViewModel.parseAmount(" 0.25 ")!!, 0.0)
    assertEquals(12.0, BalanceViewModel.parseAmount("12")!!, 0.0)
    assertEquals(0.0, BalanceViewModel.parseAmount("")!!, 0.0)
    assertNull(BalanceViewModel.parseAmount("abc"))
    assertNull(BalanceViewModel.parseAmount("-1"))
  }

  @Test
  fun `a holding whose save failed is saved by the next change, of any asset`() = runTest {
    var failNext = false
    val f =
      Fixture(
        this,
        today = "2026-12-03",
        holdingDao = { db ->
          object : HoldingDao by db.holdings() {
            override fun save(assets: List<HeldAssetRow>, changes: List<HoldingChangeRow>) {
              if (failNext) {
                failNext = false
                throw SQLiteFullException("disk full")
              }
              db.holdings().save(assets, changes)
            }
          }
        },
      )
    failNext = true
    f.balance.setHolding(Assets.bitcoin, 2.0)
    runCurrent()
    assertTrue("not saved yet", f.reopened().holdings.value.isEmpty())

    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()

    assertEquals(mapOf(Assets.bitcoin.id to 2.0, Assets.ether.id to 1.0), f.reopened().holdings.value)
  }

  @Test
  fun `a day one asset missed is filled when it recovers, even after later days`() = runTest {
    val f = Fixture(this, today = "2026-12-04")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-04", 100.0), bar("2026-12-05", 100.0), bar("2026-12-06", 100.0))
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-04", 10.0), bar("2026-12-05", 10.0), bar("2026-12-06", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()

    f.crypto.failing += Assets.ether.symbol
    f.updater.update()
    f.today = day("2026-12-05")
    f.updater.update()
    assertEquals(mapOf("2026-12-04" to 100.0, "2026-12-05" to 100.0), f.totals())

    f.crypto.failing.clear()
    f.today = day("2026-12-06")
    f.updater.update()

    assertEquals(mapOf("2026-12-04" to 110.0, "2026-12-05" to 110.0, "2026-12-06" to 110.0), f.totals())
  }

  @Test
  fun `an asset sold and gone from the watchlist is still valued for the days it was owned`() = runTest {
    val f = Fixture(this, today = "2026-12-01")
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-01", 10.0), bar("2026-12-02", 20.0))
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    f.updater.update()

    // Removed on Dec 3, before the update that covers Dec 2.
    f.today = day("2026-12-03")
    f.balance.setHolding(Assets.ether, 0.0)
    runCurrent()
    f.updater.update()

    // Dec 2 is valued from the asset kept with the holding; from the sale on, the balance is 0.
    assertEquals(mapOf("2026-12-01" to 10.0, "2026-12-02" to 20.0, "2026-12-03" to 0.0), f.totals())
  }

  @Test
  fun `selling everything replaces the day's value with zero and the history goes on at zero`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 2.0)
    runCurrent()
    f.updater.update()
    assertEquals(mapOf("2026-12-03" to 200.0), f.totals())

    f.balance.setHolding(Assets.bitcoin, 0.0)
    runCurrent()
    f.updater.update()
    f.today = day("2026-12-04")
    f.updater.update()

    assertEquals(mapOf("2026-12-03" to 0.0, "2026-12-04" to 0.0), f.totals())
  }

  @Test
  fun `an empty answer for prices keeps what was recorded, from the stored bars`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.stocks.bars[Assets.apple.symbol] = listOf(bar("2026-12-03", 300.0))
    f.balance.setHolding(Assets.apple, 1.0)
    runCurrent()
    f.updater.update()

    // "Nothing new" from the provider: the stored daily bar still values the day.
    f.stocks.bars[Assets.apple.symbol] = emptyList()
    val update = f.updater.update()

    assertTrue(update.failed.isEmpty())
    assertEquals(mapOf("2026-12-03" to 300.0), f.totals())
  }

  @Test
  fun `a conversion that fails keeps the old currency and is retried by the next update`() = runTest {
    var online = false
    val f = Fixture(this, today = "2026-12-03", rates = FakeHttp { if (online) ok("""{"rates":{"2026-12-03":{"USD":2.0}}}""") else HttpResponse(503, "") })
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.updater.update()

    f.settings = f.settings.copy(balanceCurrency = "EUR")
    try {
      f.updater.convert()
    } catch (_: DataException) {
      // offline
    }
    assertEquals("still in dollars, and labelled so", "USD", f.historyCurrency)
    assertEquals(mapOf("2026-12-03" to 100.0), f.totals())

    online = true
    f.updater.update()

    assertEquals("EUR", f.historyCurrency)
    assertEquals(mapOf("2026-12-03" to 50.0), f.totals())
  }

  @Test
  fun `a database that cannot be written fails the update with a data error`() = runTest {
    val f =
      Fixture(
        this,
        today = "2026-12-03",
        balanceDao = { db ->
          object : BalanceDao by db.balance() {
            override fun replaceFrom(fromDate: String, assetIds: Collection<String>, rows: List<app.pricewatch.data.db.BalanceDayRow>) =
              throw SQLiteFullException("disk full")
          }
        },
      )
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()

    try {
      f.updater.update()
      fail("expected a data error")
    } catch (e: DataException) {
      assertEquals(ErrorKind.SERVER, e.kind)
    }
    assertNull(f.updatedAt)
  }

  @Test
  fun `a day recorded without an exchange rate is valued once the rate arrives`() = runTest {
    var rates = """{"rates":{"2026-12-03":{"GBP":0.8}}}""" // no EUR yet
    val f = Fixture(this, today = "2026-12-03", rates = FakeHttp { ok(rates) })
    val sap = Asset(Provider.TWELVE_DATA, "SAP", "SAP SE", AssetType.STOCK, "XETR", "EUR")
    f.stocks.bars[sap.symbol] = listOf(bar("2026-12-03", 200.0), bar("2026-12-04", 200.0))
    f.balance.setHolding(sap, 1.0)
    runCurrent()
    val first = f.updater.update()
    assertEquals(setOf("EUR"), first.missingRates)
    assertNull(f.value("2026-12-03", sap))

    // Dec 4 is recorded while EUR is still missing, so Dec 3 is no longer the last recorded day.
    f.today = day("2026-12-04")
    f.updater.update()
    assertNull(f.value("2026-12-04", sap))

    rates = """{"rates":{"2026-12-03":{"EUR":0.8},"2026-12-04":{"EUR":0.8},"2026-12-05":{"EUR":0.8}}}"""
    f.stocks.bars[sap.symbol] = listOf(bar("2026-12-03", 200.0), bar("2026-12-04", 200.0), bar("2026-12-05", 200.0))
    f.today = day("2026-12-05")
    f.updater.update()

    assertEquals("Dec 3 is tried again", 250.0, f.value("2026-12-03", sap)!!, 0.001)
    assertEquals(250.0, f.value("2026-12-04", sap)!!, 0.001)
    assertEquals(250.0, f.value("2026-12-05", sap)!!, 0.001)
  }

  @Test
  fun `a sold asset whose prices fail still drops to zero from the sale`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0), bar("2026-12-04", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    // Bitcoin keeps failing, so updates keep starting from Dec 3.
    f.crypto.failing += Assets.bitcoin.symbol
    f.updater.update()
    f.today = day("2026-12-04")
    f.updater.update()
    assertEquals(10.0, f.value("2026-12-04", Assets.ether)!!, 0.0)

    // Ether is sold on Dec 4, and its prices fail too this time.
    f.balance.setHolding(Assets.ether, 0.0)
    runCurrent()
    f.crypto.failing += Assets.ether.symbol
    f.updater.update()

    assertEquals("kept for the retry", 10.0, f.value("2026-12-03", Assets.ether)!!, 0.0)
    assertEquals("sold", 0.0, f.value("2026-12-04", Assets.ether)!!, 0.0)
  }

  @Test
  fun `an answer that starts after an unfinished day keeps it pending until a fresh close arrives`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0)) // still moving
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.updater.update()

    f.today = day("2026-12-04")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-04", 120.0))
    val partial = f.updater.update()

    // The stored Dec 3 close was seen while the day ran: it must not become final.
    assertEquals(listOf(Assets.bitcoin), partial.failed)
    assertTrue(f.balance.days.value.single { it.date == "2026-12-03" }.provisional)

    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 105.0), bar("2026-12-04", 120.0))
    assertTrue(f.updater.update().failed.isEmpty())
    assertEquals(mapOf("2026-12-03" to 105.0, "2026-12-04" to 120.0), f.totals())
  }

  @Test
  fun `a settled day is valued from its stored close when the answer starts later`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0), bar("2026-12-04", 110.0))
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0), bar("2026-12-04", 10.0), bar("2026-12-05", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    f.crypto.failing += Assets.ether.symbol
    f.updater.update()
    f.today = day("2026-12-04")
    f.updater.update() // bitcoin's Dec 3 is settled now

    // Ether recovers, so Dec 3 is redone; bitcoin's answer starts on Dec 4, its stored Dec 3 is final.
    f.today = day("2026-12-05")
    f.crypto.failing.clear()
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-04", 112.0), bar("2026-12-05", 120.0))
    assertTrue(f.updater.update().failed.isEmpty())
    assertEquals(mapOf("2026-12-03" to 110.0, "2026-12-04" to 122.0, "2026-12-05" to 130.0), f.totals())
  }

  @Test
  fun `an answer that starts after a day with a changed amount retries it`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.updater.update()

    // Bought more the same day, and the next answer only has Dec 4.
    f.balance.setHolding(Assets.bitcoin, 2.0)
    runCurrent()
    f.today = day("2026-12-04")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-04", 120.0))
    val partial = f.updater.update()

    assertEquals(listOf(Assets.bitcoin), partial.failed)
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0), bar("2026-12-04", 120.0))
    assertTrue(f.updater.update().failed.isEmpty())
    assertEquals(mapOf("2026-12-03" to 200.0, "2026-12-04" to 240.0), f.totals())
  }

  @Test
  fun `a conversion whose answer lacks a rate keeps the old values and currency`() = runTest {
    var rates = """{"rates":{"2026-12-03":{"GBP":0.5}}}""" // EUR to USD missing
    val f = Fixture(this, today = "2026-12-03", rates = FakeHttp { ok(rates) })
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.updater.update()

    f.settings = f.settings.copy(balanceCurrency = "EUR")
    try {
      f.updater.convert()
      fail("expected the conversion to wait for the rate")
    } catch (_: DataException) {
      // kept as it was
    }
    assertEquals("USD", f.historyCurrency)
    assertEquals(mapOf("2026-12-03" to 100.0), f.totals())

    rates = """{"rates":{"2026-12-03":{"USD":2.0}}}"""
    f.updater.convert()
    assertEquals("EUR", f.historyCurrency)
    assertEquals(mapOf("2026-12-03" to 50.0), f.totals())
  }

  @Test
  fun `a day with an outdated amount is redone even after another asset records later days`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0), bar("2026-12-04", 10.0), bar("2026-12-05", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    f.updater.update()

    // Bitcoin bought up to 2 on Dec 3; its next answer starts on Dec 4, while ether records Dec 4.
    f.balance.setHolding(Assets.bitcoin, 2.0)
    runCurrent()
    f.today = day("2026-12-04")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-04", 120.0))
    f.updater.update()

    // A full answer on Dec 5: Dec 3 is corrected although ether's days are complete past it.
    f.today = day("2026-12-05")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0), bar("2026-12-04", 120.0), bar("2026-12-05", 130.0))
    f.updater.update()

    assertEquals(200.0, f.value("2026-12-03", Assets.bitcoin)!!, 0.0)
    assertEquals(mapOf("2026-12-03" to 210.0, "2026-12-04" to 250.0, "2026-12-05" to 270.0), f.totals())
  }

  @Test
  fun `a value recorded while the day was still running is finalized, even after other assets move on`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0)) // still moving
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0), bar("2026-12-04", 10.0), bar("2026-12-05", 10.0))
    f.balance.setHolding(Assets.bitcoin, 1.0)
    f.balance.setHolding(Assets.ether, 1.0)
    runCurrent()
    f.updater.update()

    // Dec 4: bitcoin fails while ether records the day.
    f.today = day("2026-12-04")
    f.crypto.failing += Assets.bitcoin.symbol
    f.updater.update()

    // Dec 5: bitcoin recovers, and Dec 3 closed at 105, not the 100 seen during the day.
    f.today = day("2026-12-05")
    f.crypto.failing.clear()
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 105.0), bar("2026-12-04", 110.0), bar("2026-12-05", 120.0))
    f.updater.update()

    assertEquals(105.0, f.value("2026-12-03", Assets.bitcoin)!!, 0.0)
  }

  @Test
  fun `a day without a price is asked for again for a week`() = runTest {
    val f = Fixture(this, today = "2026-12-01")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-02", 100.0)) // the provider is behind on Dec 1
    f.balance.setHolding(Assets.bitcoin, 1.0)
    runCurrent()
    f.today = day("2026-12-02")
    f.updater.update()
    assertNull(f.value("2026-12-01", Assets.bitcoin))

    f.today = day("2026-12-03")
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-01", 90.0), bar("2026-12-02", 100.0), bar("2026-12-03", 100.0))
    f.updater.update()
    assertEquals(90.0, f.value("2026-12-01", Assets.bitcoin)!!, 0.0)
  }
}
