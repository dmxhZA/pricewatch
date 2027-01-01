package app.pricewatch.data.export

import android.database.sqlite.SQLiteFullException
import androidx.test.core.app.ApplicationProvider
import app.pricewatch.AppContainer
import app.pricewatch.data.source.HttpResponse
import app.pricewatch.testing.FakeCipher
import app.pricewatch.testing.FakeHttp
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.Job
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

  @Test
  fun `a newer change of an asset whose earlier save failed keeps the asset through a replacement`() = runTest {
    val db = openDatabase(folder.root)
    val dao = ScriptedHoldingDao(db.holdings())
    val writer = DbWriter(backgroundScope, StandardTestDispatcher(testScheduler))
    val clock = { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(dao, db.balance(), writer, clock, zone = { ZoneOffset.UTC })
    dao.failing = true
    balance.setHolding(Assets.ether, 5.0)
    runCurrent()
    dao.failing = false
    // The same asset again, while a backup without it is restored.
    dao.duringReplace = { balance.setHolding(Assets.ether, 7.0) }

    val restore = async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), emptyList(), emptyList()) }
    runCurrent()
    restore.await()
    runCurrent()

    assertEquals(7.0, db.holdings().all().single { it.assetId == Assets.ether.id }.quantity, 0.0)
    assertTrue(db.holdings().heldAssets().any { it.id == Assets.ether.id })
    assertTrue(Assets.ether.id in balance.heldAssets.value)
    assertEquals(7.0, balance.holdings.value[Assets.ether.id])
  }

  @Test
  fun `the same amount entered again during a replacement is saved, not taken for the dropped one`() = runTest {
    val db = openDatabase(folder.root)
    val dao = ScriptedHoldingDao(db.holdings())
    val writer = DbWriter(backgroundScope, StandardTestDispatcher(testScheduler))
    val clock = { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(dao, db.balance(), writer, clock, zone = { ZoneOffset.UTC })
    dao.failing = true
    balance.setHolding(Assets.ether, 5.0)
    runCurrent()
    dao.failing = false
    // The same value as the failed edit, submitted again while a backup without Ether is restored.
    dao.duringReplace = { balance.setHolding(Assets.ether, 5.0) }

    val restore = async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), emptyList(), emptyList()) }
    runCurrent()
    restore.await()
    runCurrent()

    assertEquals(5.0, db.holdings().all().single { it.assetId == Assets.ether.id }.quantity, 0.0)
    assertTrue(db.holdings().heldAssets().any { it.id == Assets.ether.id })
    assertEquals(5.0, balance.holdings.value[Assets.ether.id])
  }

  @Test
  fun `an edit made after a replacement is queued, before it runs, is saved after it`() = runTest {
    val db = openDatabase(folder.root)
    // Writes run only when this scheduler is advanced: the replacement waits in the queue.
    val writes = TestCoroutineScheduler()
    val writer = DbWriter(CoroutineScope(Job() + StandardTestDispatcher(writes)), StandardTestDispatcher(writes))
    val clock = { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(db.holdings(), db.balance(), writer, clock, zone = { ZoneOffset.UTC })

    val restore = async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), emptyList(), emptyList()) }
    runCurrent() // queued, not run
    balance.setHolding(Assets.ether, 4.0)
    writes.runCurrent() // the replacement, then the edit's save
    runCurrent()
    restore.await()

    assertEquals(4.0, db.holdings().all().single { it.assetId == Assets.ether.id }.quantity, 0.0)
    assertEquals(mapOf(Assets.bitcoin.id to 0.5, Assets.ether.id to 4.0), balance.holdings.value)
  }

  @Test
  fun `a save queued before a replacement does not take an edit made after it was queued`() = runTest {
    val db = openDatabase(folder.root)
    val writes = TestCoroutineScheduler()
    val writer = DbWriter(CoroutineScope(Job() + StandardTestDispatcher(writes)), StandardTestDispatcher(writes))
    val clock = { today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(db.holdings(), db.balance(), writer, clock, zone = { ZoneOffset.UTC })

    balance.setHolding(Assets.ether, 2.0) // its save is queued first
    val restore = async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), emptyList(), emptyList()) }
    runCurrent() // the replacement is queued behind it
    balance.setHolding(Assets.apple, 3.0) // made after: belongs to the restored portfolio
    writes.runCurrent()
    runCurrent()
    restore.await()

    assertEquals(mapOf(Assets.bitcoin.id to 0.5, Assets.apple.id to 3.0), db.holdings().all().associate { it.assetId to it.quantity })
    assertEquals(mapOf(Assets.bitcoin.id to 0.5, Assets.apple.id to 3.0), balance.holdings.value)
  }

  /** Records each save, to check that every change goes with its asset's row. */
  private class RecordingHoldingDao(private val dao: HoldingDao) : HoldingDao by dao {
    val saves = mutableListOf<Pair<List<HeldAssetRow>, List<HoldingChangeRow>>>()

    override fun save(assets: List<HeldAssetRow>, changes: List<HoldingChangeRow>) {
      saves += assets to changes
      dao.save(assets, changes)
    }
  }

  @Test
  fun `a change is saved with its asset's row even when that row was submitted again after a replacement was queued`() = runTest {
    val db = openDatabase(folder.root)
    val dao = RecordingHoldingDao(db.holdings())
    val writes = TestCoroutineScheduler()
    val writer = DbWriter(CoroutineScope(Job() + StandardTestDispatcher(writes)), StandardTestDispatcher(writes))
    var day = today
    val clock = { day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val balance = BalanceRepository(dao, db.balance(), writer, clock, zone = { ZoneOffset.UTC })

    balance.setHolding(Assets.ether, 2.0) // saved before the replacement
    val restore = async { balance.replaceAll(listOf(Assets.bitcoin), mapOf(Assets.bitcoin.id to 0.5), emptyList(), emptyList()) }
    runCurrent()
    day = day.plusDays(1) // after midnight: a new change of the same asset, for the restored portfolio
    balance.setHolding(Assets.ether, 3.0)
    writes.runCurrent()
    runCurrent()
    restore.await()

    dao.saves.forEach { (assets, changes) ->
      changes.forEach { change -> assertTrue("${change.assetId} saved without its row", assets.any { it.id == change.assetId }) }
    }
    assertEquals(mapOf(Assets.bitcoin.id to 0.5, Assets.ether.id to 3.0), db.holdings().all().associate { it.assetId to it.quantity })
    assertTrue(db.holdings().heldAssets().any { it.id == Assets.ether.id })
  }

  private fun phone(dir: File = folder.newFolder()) =
    AppContainer(ApplicationProvider.getApplicationContext(), dir, http = FakeHttp { HttpResponse(503, "") }, cipher = FakeCipher())

  private val watchlistBackup =
    ExportFile(
      BackupScope.WATCHLIST,
      watchlist = ExportWatchlist(listOf(Assets.bitcoin.toExport()), sectionOrder = listOf("STOCKS", "CRYPTO")),
    )

  @Test
  fun `a watchlist restore whose save failed is completed by restoring again`() = runBlocking {
    val phone = phone()
    val dao = FlakyAssetDao(phone.database.assets())
    val store = WatchlistStore(dao, DbWriter(CoroutineScope(Dispatchers.IO), Dispatchers.IO))
    val importer = Importer(store, phone.settingsStore, phone.balance, phone.balanceUpdater, phone.repository)
    val plan = importer.plan(watchlistBackup)

    dao.failing = true
    val failure = runCatching { importer.apply(plan) }.exceptionOrNull()
    assertTrue("reported as partly done", (failure as RestoreException).partly)
    assertTrue(phone.database.assets().all().isEmpty())

    dao.failing = false
    importer.apply(importer.plan(watchlistBackup))
    assertEquals(listOf(Assets.bitcoin.id), phone.database.assets().all().map { it.id })
  }

  @Test
  fun `a section order whose save failed is completed by restoring again`() = runBlocking {
    val dir = folder.newFolder()
    // A folder where the settings file belongs: the file cannot be written.
    val blocker = File(dir, "settings.json").apply { mkdirs() }
    File(blocker, "in-the-way").writeText("x")
    val phone = phone(dir)

    val failure = runCatching { phone.importer.apply(phone.importer.plan(watchlistBackup)) }.exceptionOrNull()
    assertTrue("the order shows, so this is not 'nothing changed'", (failure as RestoreException).partly)
    assertTrue("the watchlist waits for the order", phone.watchlistStore.assets.value.isEmpty())

    blocker.deleteRecursively()
    phone.importer.apply(phone.importer.plan(watchlistBackup))
    assertEquals(listOf(Assets.bitcoin.id), phone.database.assets().all().map { it.id })
    assertTrue(File(dir, "settings.json").readText().contains("STOCKS"))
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
