package app.pricewatch.data.history

import android.database.sqlite.SQLiteFullException
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.PriceBarRow
import app.pricewatch.data.db.PriceDao
import app.pricewatch.data.db.PriceSyncRow
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChartRange
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.model.Quote
import app.pricewatch.data.model.SearchResult
import app.pricewatch.data.source.MarketDataSource
import app.pricewatch.testing.Assets
import app.pricewatch.testing.openDatabase
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
class PriceHistoryTest {

  @get:Rule val folder = TemporaryFolder()

  private val minute = 60_000L
  private val day = 24 * 60 * minute
  private val start = Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()

  /** Answers with a bar per step from the asked start to now; records what was asked. */
  private class FakeSource(override val provider: Provider, private val now: () -> Long) : MarketDataSource {
    val asked = mutableListOf<Pair<Resolution, Long>>()
    var offline = false
    var zone: String? = null
    var price = 100.0
    /** The provider has nothing earlier than this. */
    var earliest = 0L
    /** Holds each answer until completed, to overlap a sync with something else. */
    var gate: CompletableDeferred<Unit>? = null

    override suspend fun search(query: String) = SearchResult(emptyList())

    override fun quotes(assets: List<Asset>): Flow<Pair<Asset, Result<Quote>>> = emptyFlow()

    override suspend fun bars(asset: Asset, resolution: Resolution, fromMillis: Long): Bars {
      asked += resolution to fromMillis
      gate?.await()
      if (offline) throw DataException(ErrorKind.NETWORK)
      val step = resolution.barMillis
      val first = maxOf(fromMillis, earliest) / step * step
      val candles = generateSequence(first) { it + step }.takeWhile { it <= now() }.map { Candle(it, price, price, price, price) }.toList()
      return Bars(candles, zone)
    }
  }

  /** Fails to store bars while [failing]. */
  private class FlakyDao(private val dao: PriceDao) : PriceDao by dao {
    var failing = false

    override fun store(assetId: String, resolution: Resolution, rows: List<PriceBarRow>, sync: PriceSyncRow) {
      if (failing) throw SQLiteFullException("full")
      dao.store(assetId, resolution, rows, sync)
    }
  }

  private inner class Fixture(scope: TestScope) {
    var now = start
    var listed = true
    val db = openDatabase(folder.root)
    val dao = FlakyDao(db.prices())
    val crypto = FakeSource(Provider.COINBASE) { now }
    val stocks = FakeSource(Provider.TWELVE_DATA) { now }
    val io = StandardTestDispatcher(scope.testScheduler)
    /** Background writes (deletions) run only when this scheduler is advanced. */
    val writes = TestCoroutineScheduler()
    val history =
      PriceHistory(dao, listOf(crypto, stocks), DbWriter(CoroutineScope(Job() + StandardTestDispatcher(writes)), StandardTestDispatcher(writes)), io, { now }) { listed }

    fun stored(asset: Asset, resolution: Resolution) = db.prices().bars(asset.id, resolution)
  }

  @Test
  fun `each range is drawn from its tier`() {
    assertEquals(Resolution.M5, PriceHistory.resolutionFor(ChartRange.DAY))
    assertEquals(Resolution.M5, PriceHistory.resolutionFor(ChartRange.WEEK))
    assertEquals(Resolution.H1, PriceHistory.resolutionFor(ChartRange.MONTH))
    assertEquals(Resolution.D1, PriceHistory.resolutionFor(ChartRange.QUARTER))
    assertEquals(Resolution.D1, PriceHistory.resolutionFor(ChartRange.FIVE_YEARS))
  }

  @Test
  fun `the first download fills the tier, later ones only fetch from the last stored bar`() = runTest {
    val f = Fixture(this)
    f.history.chart(Assets.bitcoin, ChartRange.MONTH)
    assertEquals(start - Resolution.H1.initialMillis, f.crypto.asked.single().second)
    val firstCount = f.stored(Assets.bitcoin, Resolution.H1).size
    assertEquals(35 * 24 + 1, firstCount)

    f.now += 3 * 60 * minute
    f.history.chart(Assets.bitcoin, ChartRange.MONTH)

    // From the last stored bar, which may have been unfinished, not the whole month again.
    assertEquals(start / Resolution.H1.barMillis * Resolution.H1.barMillis, f.crypto.asked.last().second)
    // Three new hours in, three oldest out: the tier keeps 35 days.
    val stored = f.stored(Assets.bitcoin, Resolution.H1)
    assertEquals(firstCount, stored.size)
    assertEquals(f.now, stored.last().startMillis)
  }

  @Test
  fun `a recent sync is not repeated, so reopening a chart asks for nothing`() = runTest {
    val f = Fixture(this)
    f.history.chart(Assets.bitcoin, ChartRange.YEAR)
    f.history.chart(Assets.bitcoin, ChartRange.QUARTER) // same daily tier
    f.now += 30 * minute
    f.history.chart(Assets.bitcoin, ChartRange.FIVE_YEARS)
    assertEquals(1, f.crypto.asked.size)

    f.now += 31 * minute // past the daily tier's hour
    f.history.chart(Assets.bitcoin, ChartRange.YEAR)
    assertEquals(2, f.crypto.asked.size)
  }

  @Test
  fun `offline, the stored chart is shown and marked, and with nothing stored the error`() = runTest {
    val f = Fixture(this)
    f.crypto.offline = true
    try {
      f.history.chart(Assets.bitcoin, ChartRange.YEAR)
      fail("nothing stored yet")
    } catch (e: DataException) {
      assertEquals(ErrorKind.NETWORK, e.kind)
    }

    f.crypto.offline = false
    val online = f.history.chart(Assets.bitcoin, ChartRange.YEAR)
    assertNull(online.offline)

    f.crypto.offline = true
    f.now += 2 * 60 * minute
    val offline = f.history.chart(Assets.bitcoin, ChartRange.YEAR)
    assertEquals(online.candles, offline.candles)
    assertNotNull(offline.offline)
  }

  @Test
  fun `offline longer than a range, the stored bars still show`() = runTest {
    val f = Fixture(this)
    val online = f.history.chart(Assets.bitcoin, ChartRange.DAY)
    f.crypto.offline = true
    f.now += 6 * day // past the day range's five days, within the week the bars are kept

    val offline = f.history.chart(Assets.bitcoin, ChartRange.DAY)
    assertEquals(online.candles, offline.candles)
    assertNotNull(offline.offline)
  }

  @Test
  fun `bars that could not be stored are shown anyway, not as offline`() = runTest {
    val f = Fixture(this)
    f.dao.failing = true
    val chart = f.history.chart(Assets.bitcoin, ChartRange.MONTH)
    assertTrue(chart.candles.isNotEmpty())
    assertNull(chart.offline)
    assertTrue(f.stored(Assets.bitcoin, Resolution.H1).isEmpty())

    // With older bars stored, the new ones follow them.
    f.dao.failing = false
    f.history.chart(Assets.bitcoin, ChartRange.MONTH)
    f.dao.failing = true
    f.now += 3 * 60 * minute
    f.crypto.price = 200.0
    val later = f.history.chart(Assets.bitcoin, ChartRange.MONTH)
    assertEquals(f.now, later.candles.last().timeMillis)
    assertEquals(200.0, later.candles.last().close, 0.0)
    assertEquals(100.0, later.candles.first().close, 0.0)
    assertNull(later.offline)
  }

  @Test
  fun `fine bars past their tier's age are trimmed, daily bars are kept`() = runTest {
    val f = Fixture(this)
    f.history.chart(Assets.bitcoin, ChartRange.WEEK)
    f.history.chart(Assets.bitcoin, ChartRange.FIVE_YEARS)
    val daily = f.stored(Assets.bitcoin, Resolution.D1).size

    f.now += 3 * day
    f.history.chart(Assets.bitcoin, ChartRange.WEEK)

    val oldest = f.stored(Assets.bitcoin, Resolution.M5).first().startMillis
    assertTrue("nothing older than 7 days", oldest >= f.now - 7 * day)
    f.history.trim()
    runCurrent()
    assertEquals(daily, f.stored(Assets.bitcoin, Resolution.D1).size)
  }

  @Test
  fun `history of an asset taken off the watchlist is forgotten`() = runTest {
    val f = Fixture(this)
    f.history.chart(Assets.bitcoin, ChartRange.YEAR)
    f.history.chart(Assets.ether, ChartRange.YEAR)

    f.history.forget(Assets.ether)
    f.writes.runCurrent()

    assertTrue(f.stored(Assets.ether, Resolution.D1).isEmpty())
    assertTrue(f.stored(Assets.bitcoin, Resolution.D1).isNotEmpty())
    f.history.retainOnly(emptySet())
    f.writes.runCurrent()
    assertTrue(f.stored(Assets.bitcoin, Resolution.D1).isEmpty())
  }

  @Test
  fun `a sync running while the asset is removed keeps nothing`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    f.now += 2 * 60 * minute
    f.crypto.gate = CompletableDeferred()
    val running = launch { f.history.sync(Assets.bitcoin, Resolution.D1) }
    runCurrent() // read the stored bars, now waiting for the provider

    f.history.forget(Assets.bitcoin) // removed, then put back with Undo
    f.writes.runCurrent()
    f.crypto.gate!!.complete(Unit)
    running.join()

    assertTrue("no increment on an emptied tier", f.stored(Assets.bitcoin, Resolution.D1).isEmpty())
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertEquals("the whole tier again", f.now - Resolution.D1.initialMillis, f.crypto.asked.last().second)
  }

  @Test
  fun `a sync starting while a removal is still pending downloads the whole tier`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    f.now += 2 * 60 * minute

    f.history.forget(Assets.bitcoin) // the deletion has not run yet
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertEquals(f.now - Resolution.D1.initialMillis, f.crypto.asked.last().second)

    f.writes.runCurrent()
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertEquals("the deletion emptied the tier", f.now - Resolution.D1.initialMillis, f.crypto.asked.last().second)
  }

  @Test
  fun `daily bars for the portfolio reach back past the tier's first download`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    val from = (start - Resolution.D1.initialMillis - 30 * day) / day * day

    val daily = f.history.daily(Assets.bitcoin, from)
    assertEquals(from, f.crypto.asked.last().second)
    assertEquals(from, daily.candles.first().timeMillis)
    assertEquals(from, f.stored(Assets.bitcoin, Resolution.D1).first().startMillis)
  }

  @Test
  fun `an asset not on the watchlist gets its daily bars without keeping them`() = runTest {
    val f = Fixture(this)
    f.listed = false
    val daily = f.history.daily(Assets.ether, (start - 10 * day) / day * day)
    assertEquals(11, daily.candles.size)
    assertTrue(f.stored(Assets.ether, Resolution.D1).isEmpty())
  }

  @Test
  fun `daily bars for the portfolio are asked from the day it needs, not only the last stored bar`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    f.now += 60 * minute

    val from = (start - 10 * day) / day * day
    val daily = f.history.daily(Assets.bitcoin, from)
    assertEquals(from, f.crypto.asked.last().second)
    assertEquals(from, daily.freshFromMillis)
    assertEquals("the bar before, then the asked days", from - day, daily.candles.first().timeMillis)
    assertEquals(12, daily.candles.size)
  }

  @Test
  fun `the one-day chart of a stock keeps the latest session in the exchange's zone`() = runTest {
    val f = Fixture(this)
    f.stocks.zone = "America/New_York"
    f.now = Instant.parse("2026-12-11T20:00:00Z").toEpochMilli() // 15:00 in New York
    val chart = f.history.chart(Assets.apple, ChartRange.DAY)

    // Bars since midnight New York time (05:00 UTC) only, though five days are stored.
    assertEquals(Instant.parse("2026-12-11T05:00:00Z").toEpochMilli(), chart.candles.first().timeMillis)
    assertTrue(f.stored(Assets.apple, Resolution.M5).size > chart.candles.size)
  }

  @Test
  fun `daily bars are downloaded in full again about once a week`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    f.now += 2 * day
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertTrue("an increment", f.crypto.asked.last().second > f.now - 3 * day)

    f.now += 6 * day
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertEquals("the whole tier again", f.now - Resolution.D1.initialMillis, f.crypto.asked.last().second)
  }

  @Test
  fun `an answer that starts later than asked keeps the older stored bars`() = runTest {
    val f = Fixture(this)
    f.history.sync(Assets.bitcoin, Resolution.D1)
    val oldest = f.stored(Assets.bitcoin, Resolution.D1).first().startMillis
    f.now += 8 * day // a full download is due
    f.crypto.earliest = f.now - 30 * day
    f.history.sync(Assets.bitcoin, Resolution.D1)
    assertEquals(f.now - Resolution.D1.initialMillis, f.crypto.asked.last().second)
    assertEquals(oldest, f.stored(Assets.bitcoin, Resolution.D1).first().startMillis)
  }
}
