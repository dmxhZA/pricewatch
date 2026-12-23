package app.pricewatch.data.export

import android.database.sqlite.SQLiteFullException
import app.pricewatch.data.balance.BalanceRepository
import app.pricewatch.data.db.AssetDao
import app.pricewatch.data.db.AssetRow
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.HeldAssetRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.db.HoldingDao
import app.pricewatch.data.db.HoldingRow
import app.pricewatch.data.store.WatchlistStore
import app.pricewatch.testing.Assets
import app.pricewatch.testing.openDatabase
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The restore's own writes: failures, retries and changes made while they run. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class RestoreWritesTest {

  @get:Rule val folder = TemporaryFolder()

  private val today = LocalDate.parse("2026-12-23")

  /** Fails saves while [failing]; runs [duringReplace] in the middle of a portfolio replacement. */
  private class ScriptedHoldingDao(private val dao: HoldingDao) : HoldingDao by dao {
    var failing = false
    var duringReplace: () -> Unit = {}

    override fun save(assets: List<HeldAssetRow>, changes: List<HoldingChangeRow>) {
      if (failing) throw SQLiteFullException("full")
      dao.save(assets, changes)
    }

    override fun replacePortfolio(assets: List<HeldAssetRow>, holdings: List<HoldingRow>, changes: List<HoldingChangeRow>, days: List<BalanceDayRow>) {
      duringReplace()
      dao.replacePortfolio(assets, holdings, changes, days)
    }
  }

  @Test
  fun `an edit made while the portfolio is replaced survives it, an older unsaved one does not`() = runTest {
    val db = openDatabase(folder.root)
    val dao = ScriptedHoldingDao(db.holdings())
    val writer = DbWriter(backgroundScope, StandardTestDispatcher(testScheduler))
    val clock = { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(dao, db.balance(), writer, clock, zone = { ZoneOffset.UTC })

    // An edit whose save failed: it belongs to the portfolio about to be replaced.
    dao.failing = true
    balance.setHolding(Assets.ether, 5.0)
    runCurrent()
    dao.failing = false
    // While the replacement runs, the user sets an amount: its save is queued behind it.
    dao.duringReplace = { balance.setHolding(Assets.apple, 3.0) }

    val restore =
      async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), listOf(HoldingChangeRow(Assets.bitcoin.id, "2026-12-01", 0.5)), emptyList()) }
    runCurrent()
    restore.await()
    runCurrent()

    val expected = mapOf(Assets.bitcoin.id to 0.5, Assets.apple.id to 3.0)
    assertEquals(expected, balance.holdings.value)
    assertEquals(expected, db.holdings().all().associate { it.assetId to it.quantity })
    assertEquals(setOf(Assets.bitcoin.id, Assets.apple.id), db.holdings().heldAssets().mapTo(HashSet()) { it.id })
    assertEquals(setOf(Assets.bitcoin.id, Assets.apple.id), balance.heldAssets.value.keys)
  }

  /** Fails whole-list writes while [failing]. */
  private class FlakyAssetDao(private val dao: AssetDao) : AssetDao by dao {
    var failing = false

    override fun replaceAll(rows: List<AssetRow>) {
      if (failing) throw SQLiteFullException("full")
      dao.replaceAll(rows)
    }
  }

  @Test
  fun `a restored watchlist whose save failed is saved by the retry, though memory already has it`() = runTest {
    val db = openDatabase(folder.root)
    val dao = FlakyAssetDao(db.assets())
    val store = WatchlistStore(dao, DbWriter(backgroundScope, StandardTestDispatcher(testScheduler)))
    val list = listOf(Assets.bitcoin, Assets.apple)

    dao.failing = true
    val first = async { runCatching { store.replaceAll(list) } }
    runCurrent()
    assertTrue("the failed save is reported", first.await().exceptionOrNull() is SQLiteFullException)
    assertTrue(db.assets().all().isEmpty())

    dao.failing = false
    val retry = async { store.replaceAll(list) }
    runCurrent()
    retry.await()
    assertEquals(list.map { it.id }.toSet(), db.assets().all().mapTo(HashSet()) { it.id })
  }
}
