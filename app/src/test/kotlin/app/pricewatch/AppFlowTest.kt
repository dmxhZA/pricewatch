package app.pricewatch

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.source.HttpResponse
import android.content.Intent
import app.pricewatch.data.balance.ExchangeRates
import app.pricewatch.data.news.GoogleNews
import app.pricewatch.data.news.YahooNews
import app.pricewatch.testing.FakeCipher
import app.pricewatch.testing.FakeHttp
import app.pricewatch.testing.FakeUnlocker
import app.pricewatch.testing.Request
import app.pricewatch.testing.fixture
import app.pricewatch.testing.ok
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import app.pricewatch.data.security.PortfolioLock
import androidx.compose.ui.test.isHeading
import app.pricewatch.testing.Assets
import app.pricewatch.ui.lock.UnlockResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The app with the network replaced by responses recorded from the real services. */
class TestApplication : PriceWatchApplication() {
  val http = FakeHttp(::recordedBackend)

  /** Stands in for the phone's fingerprint and PIN prompt. */
  val unlocker = FakeUnlocker()

  val storageDir: java.io.File = Files.createTempDirectory("pricewatch-test").toFile()

  /** The app's clock; starts at the recordings' time, and tests move it forward. */
  @Volatile var now = RECORDED_AT

  override val container: AppContainer by lazy {
    AppContainer(
      context = this,
      storageDir = storageDir,
      http = http,
      cipher = FakeCipher(),
      unlocker = unlocker,
      // The recorded answers are from mid-November 2026; stored history is read relative to now.
      clock = { now },
    )
  }
}

/** Just after the newest recorded Coinbase candle. */
private val RECORDED_AT = java.time.Instant.parse("2026-11-14T06:00:00Z").toEpochMilli()

/** Candles like Coinbase's for the asked window and granularity (newest first), for the finer tiers. */
private fun syntheticCandles(request: Request): String {
  val step = request.query.getValue("granularity").toLong()
  val start = java.time.Instant.parse(request.query.getValue("start")).epochSecond
  val end = java.time.Instant.parse(request.query.getValue("end")).epochSecond
  val times = generateSequence(end / step * step) { it - step }.takeWhile { it >= start }.toList()
  return times.joinToString(",", "[", "]") { t ->
    val price = 2400 + 30 * kotlin.math.sin(t / 7200.0)
    "[$t,${price - 2},${price + 2},$price,$price,10]"
  }
}

private fun recordedBackend(request: Request): HttpResponse =
  when {
    request.url.startsWith("https://api.exchange.coinbase.com/") ->
      when {
        request.path == "products" -> ok(fixture("cb_products.json"))
        request.path == "currencies" -> ok(fixture("cb_currencies.json"))
        request.path.endsWith("/stats") -> ok(fixture("cb_stats.json"))
        request.path.endsWith("/candles") ->
          if (request.query["granularity"] == "86400") ok(fixture("cb_candles.json")) else ok(syntheticCandles(request))
        else -> HttpResponse(404, fixture("cb_bad.json"))
      }
    request.url.startsWith(ExchangeRates.URL) ->
      when (request.query["base"]) {
        "EUR" -> ok("""{"base":"EUR","rates":{"2026-12-18":{"USD":1.25}}}""")
        else -> ok("""{"base":"USD","rates":{"2026-12-18":{"EUR":0.8}}}""")
      }
    request.url == YahooNews.URL -> ok(fixture("yahoo_news_aapl.xml"))
    request.url == GoogleNews.URL -> ok(fixture("google_news_apple.xml"))
    request.query["apikey"] != "valid-key" -> HttpResponse(401, fixture("td_badkey.json"))
    request.path == "symbol_search" -> ok(fixture("td_search_aapl.json"))
    request.path == "quote" -> ok(fixture("td_quote_aapl.json"))
    request.path == "time_series" ->
      ok(fixture(if (request.query["interval"] == "5min") "td_ts_aapl_5min.json" else "td_ts_aapl.json"))
    request.path == "api_usage" ->
      ok("""{"current_usage":1,"plan_limit":8,"daily_usage":12,"plan_daily_limit":800,"plan_category":"basic"}""")
    else -> HttpResponse(404, """{"code":404,"message":"not found","status":"error"}""")
  }

/**
 * Drives the real screens, navigation, view models and storage end to end on the JVM. Only the
 * HTTP layer is replaced.
 */
@RunWith(AndroidJUnit4::class)
// Keep Robolectric's default screen size. With a larger one set through `qualifiers`, a text field
// inside a dialog (the rename dialog) never lets Compose report idle and the test times out.
@Config(application = TestApplication::class)
class AppFlowTest {

  @get:Rule val compose = createAndroidComposeRule<MainActivity>()

  private val app: TestApplication
    get() = compose.activity.application as TestApplication

  /**
   * View models wait in their own time (typing pause, rate limit), which idling the main looper
   * moves on; the database and the writer work on real threads, which need real time. The limit is
   * in real time, so a slow machine (CI) gets as long as a fast one.
   */
  private fun waitFor(description: String, condition: () -> Boolean) {
    // Up to 30 s: a first download of the 5-minute tier takes several requests.
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (true) {
      compose.waitForIdle()
      if (condition()) return
      if (System.nanoTime() > deadline) fail("Timed out waiting for $description")
      ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
      Thread.sleep(10)
    }
  }

  private fun waitForText(text: String) =
    waitFor("text \"$text\"") { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

  private fun waitForDescription(text: String) =
    waitFor("\"$text\"") {
      compose.onAllNodes(hasContentDescription(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

  private fun exists(text: String, substring: Boolean = false) =
    compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

  /** Picks a tab in the bottom bar; its label is also the screen's title, so match the clickable one. */
  private fun openTab(label: String) {
    compose.onNode(hasText(label) and hasClickAction() and isSelectable()).performClick()
    compose.waitForIdle()
  }

  /** The watchlist tab is showing. */
  private fun onWatchlist() {
    compose.onNode(hasText("Watchlist") and isSelectable()).assertIsSelected()
  }

  private fun pressBack() {
    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    compose.waitForIdle()
  }

  /** Picks a watchlist section in the menu that adding a search result opens. */
  private fun chooseSection(label: String) {
    // The search screen has a "Crypto" heading too; only the menu item can be clicked.
    waitFor("the section menu") { compose.onAllNodes(hasText(label) and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
    compose.onNode(hasText(label) and hasClickAction()).performClick()
  }

  private fun addEtherFromSearch() {
    compose.onNodeWithText("Add an asset").performClick()
    // Before typing, Coinbase's suggestions are listed.
    waitForText("BTC-USD")

    compose.onNode(hasSetTextAction()).performTextInput("eth")
    waitForText("ETH-USD")
    compose.onNodeWithContentDescription("Add ETH-USD to watchlist").performClick()
    // Its type suggests the Crypto section.
    compose.onNodeWithText("Add ETH-USD to").assertIsDisplayed()
    compose.onNodeWithText("Suggested").assertIsDisplayed()
    chooseSection("Crypto")
    waitForDescription("Remove ETH-USD from watchlist")
    pressBack()
  }

  @Test
  fun `first run - add a crypto pair and see its price`() {
    compose.onNodeWithText("Nothing on your watchlist yet").assertIsDisplayed()

    addEtherFromSearch()

    waitForText("68,161.53")
    compose.onNodeWithText("Crypto").assertIsDisplayed()
    compose.onNodeWithText("ETH-USD").assertIsDisplayed()
    compose.onNodeWithText("Ether").assertIsDisplayed()
    compose.onNodeWithText("▼ 2,012.66 (2.87%)").assertIsDisplayed()
    assertEquals(listOf("ETH-USD"), app.container.watchlistStore.assets.value.map { it.symbol })
    assertEquals(AssetGroup.CRYPTO, app.container.watchlistStore.assets.value.single().group)
  }

  @Test
  fun `without an api key a search for a stock points to settings`() {
    compose.onNodeWithText("Add an asset").performClick()
    waitForText("BTC-USD")

    compose.onNode(hasSetTextAction()).performTextInput("aapl")

    waitForText("No crypto pair matches.")
    compose.onNodeWithText("Searching stocks, ETFs and forex needs a free Twelve Data API key.").assertIsDisplayed()
    assertTrue("no stock search goes out without a key", app.http.requests.none { it.path == "symbol_search" })
    compose.onNodeWithText("Add the key in Settings").performClick()
    waitForText("Get a free key")
  }

  @Test
  fun `detail shows statistics and a chart that follows the selected range`() {
    addEtherFromSearch()
    waitForText("68,161.53")

    compose.onNodeWithText("ETH-USD").performClick()

    waitForText("Price 24 hours ago")
    compose.onNodeWithText("▼ 2,012.66 (2.87%) in 24 hours").assertIsDisplayed()
    compose.onNodeWithText("70,174.19").performScrollTo().assertIsDisplayed()
    waitForDescription("Price chart, 1D")

    compose.onNodeWithText("1Y").performScrollTo().performClick()
    waitForDescription("Price chart, 1Y")
    compose.onNodeWithText("1Y").assertIsSelected()
    val candleRequests = app.http.requests.filter { it.path.endsWith("/candles") }
    // 1D fills the 5-minute tier, 1Y the daily one, each in pages of about 300 bars.
    assertEquals(setOf("300", "86400"), candleRequests.map { it.query["granularity"] }.toSet())

    // Scrubbing shows the price and date of the touched point instead of the range's change.
    assertTrue(exists("▼ 22,659.66 (24.95%) past year"))
    compose.onNode(hasContentDescription("Price chart, 1Y", substring = true)).performScrollTo().performTouchInput { swipeRight() }
    waitFor("the range change to return") { exists("▼ 22,659.66 (24.95%) past year") }

    compose.onNodeWithText("1D").performScrollTo().performClick()
    waitForDescription("Price chart, 1D")
    assertEquals(
      "a chart opened again soon after asks for nothing",
      candleRequests.size,
      app.http.requests.count { it.path.endsWith("/candles") },
    )

    pressBack()
    onWatchlist()
  }

  @Test
  fun `detail shows headlines from the source chosen in settings`() {
    addEtherFromSearch()
    waitForText("68,161.53")

    compose.onNodeWithText("ETH-USD").performClick()
    val yahooHeadline = "CNBC’s Scott Wapner Says the Nasdaq Just Did Something It Hasn’t Done Since 2008"
    waitForText(yahooHeadline)
    compose.onNodeWithText("Headlines from Yahoo Finance. Change the source in Settings.").performScrollTo().assertIsDisplayed()
    assertEquals("ETH-USD", app.http.requests.single { it.url == YahooNews.URL }.query["s"])

    // A Yahoo headline opens its overview, and from there the article.
    compose.onNodeWithText(yahooHeadline).performScrollTo().performClick()
    waitForText("ETH-USD news")
    compose.onNodeWithText(yahooHeadline).assertIsDisplayed()
    compose.onNode(hasText("Three straight days of morning rallies", substring = true)).assertIsDisplayed()
    compose.onNodeWithText("Summary from Yahoo Finance. The full article from 247wallst.com opens in your browser.")
      .assertIsDisplayed()
    assertNull("nothing opens before asked", Shadows.shadowOf(app).nextStartedActivity)
    compose.onNodeWithText("Read the full article").performClick()
    val opened = Shadows.shadowOf(app).nextStartedActivity
    assertEquals(Intent.ACTION_VIEW, opened.action)
    assertTrue(opened.dataString!!.startsWith("https://247wallst.com/"))
    pressBack()
    waitForText("Headlines from Yahoo Finance. Change the source in Settings.")

    // Only ten are listed until asked for more.
    assertTrue(exists("Show more"))
    compose.onNodeWithText("Show more").performScrollTo().performClick()
    compose.onNodeWithText("Show more").assertDoesNotExist()

    pressBack()
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Google News").performScrollTo().performClick()
    pressBack()
    compose.onNodeWithText("ETH-USD").performClick()
    val googleHeadline = "Apple Stock Is Up 20% in 2026. Why MoffettNathanson Is Worried About 2027"
    waitForText(googleHeadline)
    assertTrue(app.http.requests.any { it.url == GoogleNews.URL })
    // Google gives no summary, so its headlines go straight to the article.
    compose.onNodeWithText(googleHeadline).performScrollTo().performClick()
    assertTrue(Shadows.shadowOf(app).nextStartedActivity.dataString!!.startsWith("https://news.google.com/rss/articles/"))
    compose.onNodeWithText("ETH-USD news").assertDoesNotExist()

    pressBack()
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Don't show news").performScrollTo().performClick()
    pressBack()
    compose.onNodeWithText("ETH-USD").performClick()
    waitForText("Price 24 hours ago")
    compose.onNodeWithText("News").assertDoesNotExist()
  }

  @Test
  fun `edit mode renames, moves to another section, removes and restores an entry`() {
    addEtherFromSearch()
    waitForText("68,161.53")

    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNodeWithText("Edit watchlist").assertIsDisplayed()
    // A single entry cannot move anywhere.
    compose.onNodeWithContentDescription("Move ETH-USD up").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Move ETH-USD down").assertIsNotEnabled()

    compose.onNodeWithContentDescription("Edit ETH-USD").performClick()
    compose.onNode(hasSetTextAction()).performTextReplacement("Long-term stash")
    // On the test's small screen the dialog scrolls, and "Other" is its last choice.
    compose.onNodeWithText("Other").performScrollTo().performClick().assertIsSelected()
    compose.onNodeWithText("Save").performClick()
    waitForText("Long-term stash")
    val edited = app.container.watchlistStore.assets.value.single()
    assertEquals("Long-term stash", edited.label)
    assertEquals(AssetGroup.OTHER, edited.group)
    compose.onNodeWithText("Other").assertIsDisplayed()
    assertTrue("the empty Crypto section is gone", !exists("Crypto"))

    compose.onNodeWithContentDescription("Remove ETH-USD").performClick()
    waitForText("Removed ETH-USD")
    assertTrue(app.container.watchlistStore.assets.value.isEmpty())

    compose.onNodeWithText("Undo").performClick()
    waitForText("Long-term stash")
    assertEquals(listOf("ETH-USD"), app.container.watchlistStore.assets.value.map { it.symbol })
  }

  @Test
  fun `edit mode moves whole sections`() {
    addEtherFromSearch()
    // Bitcoin goes to Other, so the list has two sections.
    compose.onNodeWithContentDescription("Add asset").performClick()
    waitForText("BTC-USD")
    compose.onNodeWithContentDescription("Add BTC-USD to watchlist").performClick()
    chooseSection("Other")
    waitForDescription("Remove BTC-USD from watchlist")
    pressBack()
    waitForText("BTC-USD")
    fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
    assertTrue("Crypto comes first", top("Crypto") < top("Other"))

    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNodeWithContentDescription("Move Crypto section up").assertIsNotEnabled()
    compose.onNodeWithContentDescription("Move Other section up").performClick()
    compose.waitForIdle()

    assertTrue("Other is now on top", top("Other") < top("Crypto"))
    compose.onNodeWithContentDescription("Move Other section up").assertIsNotEnabled()
    assertEquals(AssetGroup.OTHER, app.container.settingsStore.settings.value.sectionOrder.first())
    // Leaving edit mode keeps the order, and the arrows go away.
    compose.onNodeWithContentDescription("Done editing").performClick()
    assertTrue(top("Other") < top("Crypto"))
    compose.onNodeWithContentDescription("Move Other section down").assertDoesNotExist()
  }

  @Test
  fun `my balance takes amounts, values them and records the day`() {
    addEtherFromSearch()
    waitForText("68,161.53")

    openTab("Portfolio")
    waitForText("Enter how much you own of each asset below to see your balance.")
    compose.onNode(hasSetTextAction()).performTextInput("2,5")

    // 2.5 × 68,161.53 USD
    waitForText("170,403.83")
    assertEquals(2.5, app.container.balance.holdings.value.values.single(), 0.0)

    compose.onNodeWithText("Update now").performScrollTo().performClick()
    waitFor("the day to be recorded") { app.container.balance.days.value.isNotEmpty() }
    waitFor("the update to finish") { exists("Update now") && !exists("Updating…") }
    assertTrue("the update time is recorded", app.container.settingsStore.balanceUpdatedAtMillis != null)
    assertTrue(app.http.requests.any { it.path.endsWith("/candles") && it.query["granularity"] == "86400" })

    // Removing the asset means owning none of it from today on.
    openTab("Watchlist")
    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNodeWithContentDescription("Remove ETH-USD").performClick()
    waitFor("the holding to go") { app.container.balance.holdings.value.isEmpty() }
  }

  @Test
  fun `removing an owned asset from search also ends the holding`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    val ether = app.container.watchlistStore.assets.value.single()
    app.container.balance.setHolding(ether, 1.0)

    compose.onNodeWithContentDescription("Add asset").performClick()
    waitForDescription("Remove ETH-USD from watchlist")
    compose.onNodeWithContentDescription("Remove ETH-USD from watchlist").performClick()

    waitFor("the holding to end") { app.container.balance.holdings.value.isEmpty() }
    assertTrue(app.container.watchlistStore.assets.value.isEmpty())
  }

  @Test
  fun `the tabs switch between watchlist and portfolio, and about shows the app's facts`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    onWatchlist()
    compose.onNodeWithContentDescription("Add asset").assertIsDisplayed()

    openTab("Portfolio")
    waitForText("Enter how much you own of each asset below to see your balance.")
    // Adding and editing belong to the watchlist.
    compose.onNodeWithContentDescription("Add asset").assertDoesNotExist()
    compose.onNodeWithContentDescription("Edit watchlist").assertDoesNotExist()
    // No update times on the main screens any more.
    assertTrue(!exists("Updated", substring = true))

    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("About PriceWatch").performScrollTo().performClick()
    waitForText("Last updates")
    compose.onNodeWithText("Prices").assertIsDisplayed()
    compose.onNodeWithText("Not recorded yet").assertIsDisplayed()
    compose.onNodeWithText("twelvedata.com").performScrollTo().performClick()
    assertEquals("https://twelvedata.com", Shadows.shadowOf(app).nextStartedActivity.dataString)

    // Back through Settings to the tab that was open.
    pressBack()
    pressBack()
    compose.onNode(hasText("Portfolio") and isSelectable()).assertIsSelected()
    openTab("Watchlist")
    waitForText("68,161.53")
  }

  @Test
  fun `a locked portfolio shows nothing until the phone's lock is entered`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    openTab("Portfolio")
    compose.onNode(hasSetTextAction()).performTextInput("2.5")
    waitForText("170,403.83")

    // Turning the lock on asks for the phone's lock once.
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("When you leave the app").performScrollTo().performClick()
    assertEquals(1, app.unlocker.asked)
    // Counted once the file is saved.
    waitFor("the setting saved") { app.container.settingsStore.settings.value.portfolioLock == PortfolioLock.ON_LEAVE }
    pressBack()
    waitForText("170,403.83") // just unlocked: no second prompt
    assertEquals(1, app.unlocker.asked)

    // Leaving the app locks it; coming back asks on its own. Cancelled: nothing shows.
    app.unlocker.answers += UnlockResult.CANCELLED
    compose.runOnUiThread { app.container.portfolioGuard.onAppHidden() }
    waitForText("Portfolio is locked")
    assertEquals(2, app.unlocker.asked)
    assertTrue(!exists("170,403.83"))

    // The button asks again.
    compose.onNodeWithText("Unlock").performClick()
    waitForText("170,403.83")
    assertEquals(3, app.unlocker.asked)
  }

  @Test
  fun `the lock cannot be turned on without a screen lock on the phone`() {
    app.unlocker.available = false
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Every time you open Portfolio").performScrollTo().performClick()

    waitForText("Set a screen lock on your phone first: a PIN, pattern, password or fingerprint.")
    assertEquals(PortfolioLock.OFF, app.container.settingsStore.settings.value.portfolioLock)
    assertEquals(0, app.unlocker.asked)
  }

  @Test
  fun `a full backup asks for the lock while the portfolio is locked`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.ON_LEAVE) }
    app.unlocker.answers += UnlockResult.CANCELLED
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Back up & restore").performScrollTo().performClick()
    compose.onNodeWithText("Everything").performClick()
    compose.onNodeWithText("Save backup").performClick()

    assertEquals("asked before the file picker", 1, app.unlocker.asked)
    assertEquals(null, Shadows.shadowOf(app).nextStartedActivity)
  }

  @Test
  fun `turning the phone while the lock is asked for a full backup opens the file picker once unlocked`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.ON_LEAVE) }
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Back up & restore").performScrollTo().performClick()
    compose.onNodeWithText("Everything").performClick()
    app.unlocker.hold = true
    compose.onNodeWithText("Save backup").performClick()
    assertEquals(1, app.unlocker.asked)

    compose.activityRule.scenario.recreate()
    compose.waitForIdle()
    assertEquals("no second prompt after turning", 1, app.unlocker.asked)

    compose.runOnUiThread { app.unlocker.held.single()(UnlockResult.UNLOCKED) }
    compose.waitForIdle()
    assertEquals(Intent.ACTION_CREATE_DOCUMENT, Shadows.shadowOf(app).nextStartedActivity?.action)
  }

  @Test
  fun `turning the phone with every-time locking keeps an unlocked portfolio open`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.EVERY_TIME) }
    openTab("Portfolio")
    compose.onNode(hasSetTextAction()).performTextInput("2.5")
    waitForText("170,403.83")
    val asked = app.unlocker.asked

    compose.activityRule.scenario.recreate()
    waitForText("170,403.83")
    assertEquals(asked, app.unlocker.asked)
  }

  @Test
  fun `after Cancel, turning the phone does not open the prompt again`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.ON_LEAVE) }
    app.unlocker.answers += UnlockResult.CANCELLED
    openTab("Portfolio")
    waitForText("Portfolio is locked")
    assertEquals(1, app.unlocker.asked)

    compose.activityRule.scenario.recreate()
    waitForText("Portfolio is locked")
    assertEquals(1, app.unlocker.asked)
  }

  @Test
  fun `a second prompt's answer cannot open Portfolio after it locks again`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.ON_LEAVE) }
    app.unlocker.hold = true
    openTab("Portfolio")
    waitForText("Portfolio is locked")
    // A quick tap on Unlock while the automatic prompt is still opening: two prompts.
    compose.onNodeWithText("Unlock").performClick()
    assertEquals(2, app.unlocker.asked)
    compose.runOnUiThread { app.unlocker.held[0](UnlockResult.UNLOCKED) }
    compose.waitForIdle()
    assertTrue(!exists("Portfolio is locked"))

    // Locked again; only then does the second prompt's answer come. It was for the earlier lock.
    compose.runOnUiThread { app.container.portfolioGuard.onAppHidden() }
    waitForText("Portfolio is locked")
    compose.runOnUiThread { app.unlocker.held[1](UnlockResult.UNLOCKED) }
    compose.waitForIdle()
    assertTrue(exists("Portfolio is locked"))
    assertEquals("the new lock asks for its own", 3, app.unlocker.asked)
  }

  @Test
  fun `a screen lock removed while a lock change is asked is explained`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.OFF) }
    compose.onNodeWithContentDescription("Settings").performClick()
    // Removed after the screen checked; the prompt then finds none.
    app.unlocker.available = false
    compose.onNodeWithText("When you leave the app").performScrollTo().performClick()

    waitForText("Set a screen lock on your phone first: a PIN, pattern, password or fingerprint.")
    assertEquals(PortfolioLock.OFF, app.container.settingsStore.settings.value.portfolioLock)
  }

  @Test
  fun `the lock is not loosened when its prompt is closed`() {
    runBlocking { app.container.settingsStore.setPortfolioLock(PortfolioLock.ON_LEAVE) }
    app.unlocker.answers += UnlockResult.CANCELLED
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Off").performScrollTo().performClick()

    assertEquals(1, app.unlocker.asked)
    assertEquals(PortfolioLock.ON_LEAVE, app.container.settingsStore.settings.value.portfolioLock)
  }

  @Test
  fun `a lock setting that cannot be saved is reported and stays as it was`() {
    // A folder where the settings file belongs: it cannot be written.
    app.container.settingsStore.settings.value
    val file = java.io.File(app.storageDir, "settings.json")
    file.delete()
    file.mkdirs()
    java.io.File(file, "in-the-way").writeText("x")

    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("When you leave the app").performScrollTo().performClick()

    waitForText("Couldn't save the setting, so it stays as it was. Try again.")
    assertEquals(PortfolioLock.OFF, app.container.settingsStore.settings.value.portfolioLock)
  }

  @Test
  fun `the portfolio lists holdings by the watchlist's sections, in its order`() {
    compose.runOnUiThread {
      app.container.watchlistStore.add(Assets.bitcoin)
      app.container.watchlistStore.add(Assets.apple)
    }
    app.container.settingsStore.moveSection(AssetGroup.STOCKS, -1, shown = listOf(AssetGroup.CRYPTO, AssetGroup.STOCKS))
    openTab("Portfolio")
    waitForText("Stocks")

    // Unclipped positions: the list reaches below the screen.
    fun top(text: String) = compose.onNode(hasText(text) and isHeading()).fetchSemanticsNode().positionInRoot.y
    fun topOf(symbol: String) = compose.onNodeWithText(symbol).fetchSemanticsNode().positionInRoot.y
    assertTrue("Stocks first, as on the watchlist", top("Stocks") < top("Crypto"))
    assertTrue(top("Stocks") < topOf("AAPL") && topOf("AAPL") < top("Crypto") && top("Crypto") < topOf("BTC-USD"))
  }

  @Test
  fun `a half-typed amount stays with its asset when the sections change order`() {
    compose.runOnUiThread {
      app.container.watchlistStore.add(Assets.bitcoin)
      app.container.watchlistStore.add(Assets.apple)
    }
    openTab("Portfolio")
    waitForText("BTC-USD")
    // Crypto comes first: the first amount field is Bitcoin's.
    compose.onAllNodes(hasSetTextAction())[0].performTextInput("1.2.3")
    waitForText("Not a number")

    // Stocks moved to the top while Portfolio stays open.
    app.container.settingsStore.moveSection(AssetGroup.STOCKS, -1, shown = listOf(AssetGroup.CRYPTO, AssetGroup.STOCKS))
    compose.waitForIdle()

    fun y(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y
    assertTrue("Stocks now first", y("AAPL") < y("BTC-USD"))
    // The fields in screen order: Apple's is empty, Bitcoin's keeps the draft.
    val fields =
      compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().sortedBy { it.positionInRoot.y }.map {
        it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.EditableText) { androidx.compose.ui.text.AnnotatedString("") }.text
      }
    assertEquals(listOf("", "1.2.3"), fields)
  }

  @Test
  fun `edit mode hides the tabs`() {
    addEtherFromSearch()
    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNode(hasText("Portfolio") and isSelectable()).assertDoesNotExist()
    compose.onNodeWithContentDescription("Done editing").performClick()
    compose.onNode(hasText("Portfolio") and isSelectable()).assertExists()
  }

  @Test
  fun `the portfolio follows a change of currency made while it stays open`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    openTab("Portfolio")
    compose.onNode(hasSetTextAction()).performTextInput("2.5")
    waitForText("170,403.83")

    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("Currency: USD").performScrollTo().performClick()
    compose.onNodeWithText("EUR").performClick()
    pressBack()

    // 2.5 × 68,161.53 USD at 1.25 USD per EUR, labelled EUR; never the dollar amount as euros.
    waitForText("136,323.06")
    compose.onNodeWithText(" EUR").assertExists()
    assertTrue(!exists("170,403.83"))
  }

  @Test
  fun `an amount field forgets a holding that ended while it was away`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    openTab("Portfolio")
    compose.onNode(hasSetTextAction()).performTextInput("2.5")
    waitFor("the holding") { app.container.balance.holdings.value.isNotEmpty() }

    // Removed and added again on the watchlist, without Undo.
    openTab("Watchlist")
    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNodeWithContentDescription("Remove ETH-USD").performClick()
    waitFor("the list to empty") { app.container.watchlistStore.assets.value.isEmpty() }
    compose.onNodeWithContentDescription("Settings").performClick()
    compose.onNodeWithText("About PriceWatch").performScrollTo().performClick()
    waitForText("Not downloaded yet")
    pressBack()
    pressBack()
    addEtherFromSearch()

    openTab("Portfolio")
    waitForText("Enter how much you own of each asset below to see your balance.")
    assertTrue("the old 2.5 is gone", !exists("2.5"))
  }

  @Test
  fun `offline, charts and prices come from what is stored`() {
    addEtherFromSearch()
    waitForText("68,161.53")
    compose.onNodeWithText("ETH-USD").performClick()
    waitForDescription("Price chart, 1D")
    pressBack()

    app.http.offline = true
    compose.onNodeWithText("ETH-USD").performClick()
    compose.onNodeWithText("1Y").performScrollTo().performClick() // not stored yet: an error
    waitForText("No connection. The chart could not be loaded.")
    compose.onNodeWithText("1D").performScrollTo().performClick() // stored: shown
    waitForDescription("Price chart, 1D")

    // A minute later, still offline, the watchlist refreshes as it comes back: the stored prices
    // stay, with a note.
    app.now += 60_000
    pressBack()
    waitFor("the offline note") { exists("Offline · prices from", substring = true) }
    compose.onNodeWithText("68,161.53").assertIsDisplayed()
  }

  @Test
  fun `back leaves edit mode before it leaves the app`() {
    addEtherFromSearch()
    compose.onNodeWithContentDescription("Edit watchlist").performClick()
    compose.onNodeWithText("Edit watchlist").assertIsDisplayed()

    pressBack()

    onWatchlist()
    assertTrue(!compose.activity.isFinishing)
  }

  @Test
  fun `with an api key stocks can be found, added and priced`() {
    compose.onNodeWithText("Open Settings").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("valid-key")
    compose.onNodeWithText("Check key").performClick()
    waitForText("The key works. 1 of 8 requests used this minute, 12 of 800 today.")
    assertEquals("valid-key", app.container.settingsStore.settings.value.twelveDataApiKey)
    pressBack()

    compose.onNodeWithText("Add an asset").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("AAPL")
    // The stock search goes out once typing has paused.
    waitForText("NASDAQ · Stock · USD")
    // Apple is listed on several exchanges the free plan covers; its home listing comes first.
    compose.onAllNodesWithContentDescription("Add AAPL to watchlist").onFirst().performClick()
    chooseSection("Stocks")
    waitForDescription("Remove AAPL from watchlist")
    pressBack()

    waitForText("356.27")
    compose.onNodeWithText("Stocks").assertIsDisplayed()
    compose.onNodeWithText("Apple Inc.").assertIsDisplayed()
    compose.onNodeWithText("▲ 1.39 (0.39%)").assertIsDisplayed()

    compose.onNodeWithText("AAPL").performClick()
    waitForText("Previous close")
    compose.onNodeWithText("▲ 1.39 (0.39%) since previous close").assertIsDisplayed()
    waitForDescription("Price chart, 1D")
    assertTrue(exists("As of Nov 13, 8:59 PM · Market closed") || exists("As of Nov 13, 8:59 PM · Market closed"))
  }

  @Test
  fun `a wrong api key is explained in settings and in search`() {
    compose.onNodeWithText("Open Settings").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("wrong-key")
    compose.onNodeWithText("Check key").performClick()
    waitForText("Twelve Data does not accept this key. Check that it was copied completely.")
    pressBack()

    compose.onNodeWithText("Add an asset").performClick()
    compose.onNode(hasSetTextAction()).performTextInput("AAPL")
    waitForText("API key rejected. Could not search Stocks, ETFs, forex.")
  }
}
