package app.pricewatch.data.balance

import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChartRange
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
    val calls = mutableListOf<Pair<String, LocalDate>>()

    override suspend fun search(query: String) = SearchResult(emptyList())

    override fun quotes(assets: List<Asset>): Flow<Pair<Asset, Result<Quote>>> = emptyFlow()

    override suspend fun history(asset: Asset, range: ChartRange): List<Candle> = emptyList()

    override suspend fun dailyCloses(asset: Asset, from: LocalDate): List<Candle> {
      calls += asset.symbol to from
      val now = running.incrementAndGet()
      synchronized(this) { mostAtOnce = maxOf(mostAtOnce, now) }
      try {
        gate?.await()
        if (asset.symbol in failing) throw DataException(ErrorKind.NETWORK)
        return bars[asset.symbol].orEmpty()
      } finally {
        running.decrementAndGet()
      }
    }
  }

  private inner class Fixture(scope: TestScope, today: String, settings: Settings = Settings(), rates: FakeHttp? = null) {
    var today = day(today)
    var settings = settings
    val db: PriceDatabase = openDatabase(folder.root)
    val stocks = DailySource(Provider.TWELVE_DATA)
    val crypto = DailySource(Provider.COINBASE)
    val watchlist = mutableListOf<Asset>()
    val http = rates ?: FakeHttp { HttpResponse(503, "") }
    val io = StandardTestDispatcher(scope.testScheduler)
    val balance =
      BalanceRepository(
        db.holdings(),
        db.balance(),
        DbWriter(scope.backgroundScope, io),
        clock = { this.today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() },
        zone = { ZoneOffset.UTC },
      )
    var updatedAt: Long? = null
    val updater =
      BalanceUpdater(balance, db.balance(), listOf(stocks, crypto), ExchangeRates(http), { watchlist }, { this.settings }, { updatedAt = it }, io)

    fun totals() = balance.history.associate { it.date.toString() to it.total }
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

    val noRate = BalanceUpdater.valueDays(listOf(day("2026-12-04")), listOf(euroStock to listOf(bar("2026-12-04", 200.0))), held, "USD", emptyMap())
    assertNull(noRate.rows.single().value)
    assertEquals(setOf("EUR"), noRate.missingRates)
  }

  @Test
  fun `an update records every day since the last one, with the amounts held then`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.watchlist += Assets.bitcoin
    f.crypto.bars[Assets.bitcoin.symbol] =
      listOf(bar("2026-12-01", 100.0), bar("2026-12-02", 110.0), bar("2026-12-03", 120.0), bar("2026-12-04", 130.0))
    f.balance.setHolding(Assets.bitcoin.id, 2.0)
    runCurrent()

    f.updater.update()
    assertEquals(mapOf("2026-12-03" to 240.0), f.totals())
    assertTrue(f.updatedAt != null)

    // Two days later, after selling half on Dec 5.
    f.today = day("2026-12-04")
    f.updater.update()
    f.today = day("2026-12-05")
    f.balance.setHolding(Assets.bitcoin.id, 1.0)
    f.updater.update()

    assertEquals(mapOf("2026-12-03" to 240.0, "2026-12-04" to 260.0, "2026-12-05" to 130.0), f.totals())
    // Each run starts from the last recorded day, with some earlier days for weekend closes.
    assertEquals(day("2026-12-04").minusDays(10), f.crypto.calls.last().second)
  }

  @Test
  fun `no more requests run at once than the setting allows`() = runTest {
    val f = Fixture(this, today = "2026-12-03", settings = Settings(balanceParallelism = 2))
    val stocks = (1..5).map { Assets.stock("S$it") }
    f.watchlist += stocks
    stocks.forEach {
      f.stocks.bars[it.symbol] = listOf(bar("2026-12-03", 10.0))
      f.balance.setHolding(it.id, 1.0)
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
    f.watchlist += listOf(Assets.bitcoin, Assets.ether)
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.crypto.bars[Assets.ether.symbol] = listOf(bar("2026-12-03", 10.0))
    f.balance.setHolding(Assets.bitcoin.id, 1.0)
    f.balance.setHolding(Assets.ether.id, 1.0)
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
    f.watchlist += Assets.bitcoin
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin.id, 1.0)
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
    f.watchlist += Assets.bitcoin
    f.crypto.bars[Assets.bitcoin.symbol] = listOf(bar("2026-12-03", 100.0))
    f.balance.setHolding(Assets.bitcoin.id, 1.0)
    runCurrent()
    f.updater.update()
    val priceCalls = f.crypto.calls.size

    f.settings = f.settings.copy(balanceCurrency = "EUR")
    f.updater.convert()

    assertEquals(mapOf("2026-12-03" to 50.0), f.totals())
    assertEquals(priceCalls, f.crypto.calls.size)
  }

  @Test
  fun `nothing owned means nothing to do`() = runTest {
    val f = Fixture(this, today = "2026-12-03")
    f.watchlist += Assets.bitcoin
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
}
