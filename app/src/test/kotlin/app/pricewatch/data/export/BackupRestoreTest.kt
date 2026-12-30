package app.pricewatch.data.export

import androidx.test.core.app.ApplicationProvider
import app.pricewatch.AppContainer
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.news.NewsSource
import app.pricewatch.data.source.HttpResponse
import app.pricewatch.testing.Assets
import app.pricewatch.testing.FakeCipher
import app.pricewatch.testing.FakeHttp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Backups from one installation restored into another, through the real stores and database. */
@RunWith(RobolectricTestRunner::class)
class BackupRestoreTest {

  @get:Rule val folder = TemporaryFolder()

  private val apiKey = "key-that-never-leaves-the-phone"

  private fun phone() =
    AppContainer(
      context = ApplicationProvider.getApplicationContext(),
      storageDir = folder.newFolder(),
      // Offline: a backup needs no network.
      http = FakeHttp { HttpResponse(503, "") },
      cipher = FakeCipher(),
    )

  /** A phone with a watchlist, settings, a key and a portfolio with some history. */
  private fun usedPhone(): AppContainer = runBlocking {
    phone().apply {
      watchlistStore.add(Assets.bitcoin)
      watchlistStore.add(Assets.apple)
      watchlistStore.rename(Assets.apple.id, "Mine")
      settingsStore.setTwelveDataApiKey(apiKey)
      settingsStore.setNewsSource(NewsSource.GOOGLE)
      settingsStore.setBalanceCurrency("EUR")
      settingsStore.setSectionOrder(listOf(AssetGroup.STOCKS, AssetGroup.CRYPTO))
      balance.replaceAll(
        listOf(Assets.bitcoin),
        mapOf(Assets.bitcoin.id to 0.5),
        listOf(HoldingChangeRow(Assets.bitcoin.id, "2026-12-01", 0.5)),
        listOf(
          BalanceDayRow("2026-12-01", Assets.bitcoin.id, 0.5, 70000.0, "USD", 28000.0, "EUR"),
          BalanceDayRow("2026-12-02", Assets.bitcoin.id, 0.5, 72000.0, "USD", 28800.0, "EUR", provisional = true),
        ),
      )
    }
  }

  private fun backup(from: AppContainer, scope: BackupScope, password: String? = null): ByteArray =
    ByteArrayOutputStream().also { BackupArchive.write(it, from.exporter.snapshot(scope), password?.toCharArray(), 1_000) }.toByteArray()

  @Test
  fun `the count of assets added is what was still missing when restoring, not when opening`() {
    val bytes = backup(usedPhone(), BackupScope.WATCHLIST)
    val other = phone()
    val plan = other.importer.plan(BackupArchive.open(ByteArrayInputStream(bytes)).read(null))
    assertEquals(2, plan.newAssets.size)

    // One of them is added by hand before the restore is confirmed.
    other.watchlistStore.add(Assets.bitcoin)
    val added = runBlocking { other.importer.apply(plan) }

    assertEquals(1, added)
    assertEquals(2, other.watchlistStore.assets.value.size)
  }

  @Test
  fun `an asset removed after the preview is added back by the restore`() {
    val bytes = backup(usedPhone(), BackupScope.WATCHLIST)
    val other = phone().apply { watchlistStore.add(Assets.apple) }
    val plan = other.importer.plan(BackupArchive.open(ByteArrayInputStream(bytes)).read(null))
    assertEquals("Apple is listed at preview time", listOf(Assets.bitcoin.id), plan.newAssets.map { it.id })

    other.watchlistStore.remove(Assets.apple.id)
    val added = runBlocking { other.importer.apply(plan) }

    assertEquals(2, added)
    assertEquals(setOf(Assets.bitcoin.id, Assets.apple.id), other.watchlistStore.assets.value.mapTo(HashSet()) { it.id })
  }

  private fun restore(into: AppContainer, bytes: ByteArray, password: String? = null): ImportPlan = runBlocking {
    val plan = into.importer.plan(BackupArchive.open(ByteArrayInputStream(bytes)).read(password?.toCharArray()))
    into.importer.apply(plan)
    plan
  }

  @Test
  fun `a full backup restores everything on a new phone, except the API key`() {
    val old = usedPhone()
    val bytes = backup(old, BackupScope.ALL, password = "a long passphrase")

    val new = phone()
    val plan = restore(new, bytes, password = "a long passphrase")

    assertTrue(plan.skipped.isEmpty())
    assertEquals(old.watchlistStore.assets.value, new.watchlistStore.assets.value)
    assertEquals("Mine", new.watchlistStore.assets.value.single { it.id == Assets.apple.id }.label)
    val settings = new.settingsStore.settings.value
    assertEquals(NewsSource.GOOGLE, settings.newsSource)
    assertEquals("EUR", settings.balanceCurrency)
    assertEquals(AssetGroup.STOCKS, settings.sectionOrder.first())
    assertEquals("", settings.twelveDataApiKey)
    assertEquals(mapOf(Assets.bitcoin.id to 0.5), new.balance.holdings.value)
    assertEquals(old.balance.changes.value, new.balance.changes.value)
    assertEquals(old.balance.days.value, new.balance.days.value)
    assertEquals(mapOf("2026-12-01" to 28000.0, "2026-12-02" to 28800.0), new.balance.history.associate { it.date.toString() to it.total })
  }

  @Test
  fun `the API key is in no backup`() {
    val old = usedPhone()
    for (scope in BackupScope.entries) {
      val text = backup(old, scope).toString(Charsets.ISO_8859_1)
      // The zip compresses its files; the unpacked JSON is checked too.
      assertFalse(text.contains(apiKey))
      ExportCodec.encodeContents(old.exporter.snapshot(scope)).values.forEach { assertFalse(it.decodeToString().contains(apiKey)) }
    }
  }

  @Test
  fun `a watchlist backup adds what is missing and changes nothing else`() {
    val bytes = backup(usedPhone(), BackupScope.WATCHLIST)
    val other =
      phone().apply {
        watchlistStore.add(Assets.ether)
        watchlistStore.add(Assets.apple)
      }

    val plan = restore(other, bytes)

    assertEquals(listOf(Assets.bitcoin.id), plan.newAssets.map { it.id })
    assertEquals(setOf(Assets.ether.id, Assets.apple.id, Assets.bitcoin.id), other.watchlistStore.assets.value.mapTo(HashSet()) { it.id })
    // Apple was listed already, under its own name; the backup's label does not replace it.
    assertEquals(null, other.watchlistStore.assets.value.single { it.id == Assets.apple.id }.label)
    // A watchlist that was not empty keeps its section order.
    assertEquals(AssetGroup.entries, other.settingsStore.settings.value.sectionOrder)
  }

  @Test
  fun `a watchlist backup on a new phone brings its section order`() {
    val new = phone()
    restore(new, backup(usedPhone(), BackupScope.WATCHLIST))

    assertEquals(listOf(Assets.bitcoin.id, Assets.apple.id).toSet(), new.watchlistStore.assets.value.mapTo(HashSet()) { it.id })
    assertEquals(AssetGroup.STOCKS, new.settingsStore.settings.value.sectionOrder.first())
    assertTrue(new.balance.holdings.value.isEmpty())
  }

  @Test
  fun `a full backup replaces the watchlist and portfolio that were there`() {
    val bytes = backup(usedPhone(), BackupScope.ALL)
    val other = phone()
    runBlocking {
      other.watchlistStore.add(Assets.ether)
      other.balance.replaceAll(listOf(Assets.ether), mapOf(Assets.ether.id to 3.0), listOf(HoldingChangeRow(Assets.ether.id, "2026-11-01", 3.0)), emptyList())
    }

    restore(other, bytes)

    assertEquals(setOf(Assets.bitcoin.id, Assets.apple.id), other.watchlistStore.assets.value.mapTo(HashSet()) { it.id })
    assertEquals(mapOf(Assets.bitcoin.id to 0.5), other.balance.holdings.value)
    assertEquals(setOf(Assets.bitcoin.id), other.balance.heldAssets.value.keys)
  }

  @Test
  fun `what a newer app wrote and this one does not know is skipped and reported`() {
    val file =
      ExportFile(
        BackupScope.ALL,
        watchlist =
          ExportWatchlist(
            listOf(
              ExportAsset("SOME_FUTURE_EXCHANGE", "XYZ", "Xyz", "STOCK"),
              ExportAsset("COINBASE", "BTC-USD", "Bitcoin", "CRYPTO", "Coinbase", "USD", group = "FAVOURITES"),
            ),
            sectionOrder = listOf("FAVOURITES", "CRYPTO"),
          ),
        settings = ExportSettings(newsSource = "SOME_FEED", balanceCurrency = "XXX", autoRefreshSeconds = 60),
        portfolio =
          ExportPortfolio(
            heldAssets = listOf(ExportAsset("SOME_FUTURE_EXCHANGE", "XYZ", "Xyz", "STOCK"), ExportAsset("COINBASE", "BTC-USD", "Bitcoin", "CRYPTO", "Coinbase", "USD")),
            holdings = listOf(ExportHolding("SOME_FUTURE_EXCHANGE|XYZ|", 2.0)),
            holdingChanges =
              listOf(
                ExportHoldingChange("COINBASE|BTC-USD|Coinbase", "-999999999-01-01", 1.0),
                ExportHoldingChange("SOME_FUTURE_EXCHANGE|XYZ|", "2026-12-01", 2.0),
              ),
            balanceDays =
              listOf(
                ExportBalanceDay("2026-12-01", "SOME_FUTURE_EXCHANGE|XYZ|", 2.0, 5.0, "USD", 10.0, "USD"),
                // Parses, but the updater would walk every day since.
                ExportBalanceDay("+999999999-12-31", "COINBASE|BTC-USD|Coinbase", 1.0, 5.0, "USD", 5.0, "USD"),
              ),
          ),
      )
    val new = phone()
    val plan = new.importer.plan(file)

    assertEquals(listOf(Assets.bitcoin.id), plan.assets.map { it.id })
    assertEquals("kept, in its usual section", AssetGroup.CRYPTO, plan.assets.single().group)
    assertEquals(listOf(AssetGroup.CRYPTO), plan.sectionOrder)
    assertEquals(NewsSource.YAHOO, plan.settings!!.newsSource)
    assertEquals("USD", plan.settings!!.balanceCurrency)
    assertEquals(60, plan.settings!!.autoRefreshSeconds)
    assertTrue(plan.portfolio!!.holdings.isEmpty())
    assertTrue("far-off dates are dropped", plan.portfolio!!.changes.isEmpty())
    assertEquals("a past value stays, a far-off one goes", listOf("2026-12-01"), plan.portfolio!!.days.map { it.date })
    val skipped = plan.skipped.joinToString()
    listOf("SOME_FUTURE_EXCHANGE", "FAVOURITES", "SOME_FEED", "XXX").forEach { assertTrue("$it in: $skipped", skipped.contains(it)) }
    // Each reason named as it is: an asset this version can't show, or a value that can't be right.
    assertTrue(skipped, plan.skipped.contains("2 holding entries of assets this version can't show"))
    assertTrue(skipped, plan.skipped.contains("1 damaged holding entry"))
    assertTrue(skipped, plan.skipped.contains("1 damaged portfolio day"))
  }
}
