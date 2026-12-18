package app.pricewatch.data.news

import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.source.HttpResponse
import app.pricewatch.testing.Assets
import app.pricewatch.testing.FakeHttp
import app.pricewatch.testing.fixture
import app.pricewatch.testing.ok
import java.time.ZonedDateTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric provides Android's XML parser.
@RunWith(RobolectricTestRunner::class)
class NewsTest {

  private val http =
    FakeHttp { request ->
      when (request.url) {
        YahooNews.URL -> ok(fixture("yahoo_news_aapl.xml"))
        GoogleNews.URL -> ok(fixture("google_news_apple.xml"))
        else -> HttpResponse(404, "")
      }
    }

  private fun millis(text: String) = ZonedDateTime.parse(text).toInstant().toEpochMilli()

  @Test
  fun `yahoo headlines are read with publisher, time and summary`() = runTest {
    val headlines = YahooNews(http).headlines(Assets.apple)

    assertEquals(12, headlines.size)
    val first = headlines.first()
    assertEquals("CNBC’s Scott Wapner Says the Nasdaq Just Did Something It Hasn’t Done Since 2008", first.title)
    assertTrue(first.link.startsWith("https://247wallst.com/investing/2026/12/17/"))
    assertEquals("the publisher is the link's site", "247wallst.com", first.publisher)
    assertEquals(millis("2026-12-18T00:07:50Z"), first.publishedMillis)
    assertTrue(first.summary!!.startsWith("Three straight days of morning rallies"))

    val request = http.requests.single()
    assertEquals("AAPL", request.query["s"])
  }

  @Test
  fun `google headlines lose the publisher suffix and their repeated summary`() = runTest {
    val headlines = GoogleNews(http).headlines(Assets.apple)

    assertEquals(6, headlines.size)
    val first = headlines.first()
    assertEquals("Apple Stock Is Up 20% in 2026. Why MoffettNathanson Is Worried About 2027", first.title)
    assertEquals("TipRanks", first.publisher)
    assertEquals(millis("2026-12-17T19:11:31Z"), first.publishedMillis)
    assertNull(first.summary)
    assertTrue(first.link.startsWith("https://news.google.com/rss/articles/"))

    assertEquals("\"Apple Inc.\" AAPL stock", http.requests.single().query["q"])
  }

  @Test
  fun `each asset gets yahoo's own ticker`() {
    assertEquals("AAPL", YahooNews.symbol(Assets.apple))
    assertEquals("EURUSD=X", YahooNews.symbol(Assets.euro))
    assertEquals("BTC-USD", YahooNews.symbol(Assets.bitcoin))
    assertEquals("ETH-USD", YahooNews.symbol(Asset(Provider.TWELVE_DATA, "ETH/USD", "Ethereum", AssetType.CRYPTO)))
  }

  @Test
  fun `an error answer or a page that is not a feed is reported`() = runTest {
    for (response in listOf(HttpResponse(503, "busy"), ok("<html><body>not a feed"))) {
      try {
        YahooNews(FakeHttp { response }).headlines(Assets.apple)
        fail("expected an error for $response")
      } catch (e: DataException) {
        assertEquals(ErrorKind.SERVER, e.kind)
      }
    }
  }

  @Test
  fun `headlines whose link cannot be opened are left out`() = runTest {
    val feed =
      """<rss version="2.0"><channel><title>t</title>
        <item><title>Spaced link</title><link>https://example.com/a b</link></item>
        <item><title>Spaced link, named source</title><link>https://example.com/c d</link><source>Example</source></item>
        <item><title>Not a web page</title><link>ftp://example.com/file</link></item>
        <item><title>Good link</title><link>https://www.example.com/a%20b</link></item>
      </channel></rss>"""

    val headlines = YahooNews(FakeHttp { ok(feed) }).headlines(Assets.apple)

    assertEquals(listOf("Good link"), headlines.map { it.title })
    assertEquals("example.com", headlines.single().publisher)
  }

  @Test
  fun `the repository asks only the chosen source and reuses its answer for a while`() = runTest {
    var now = 0L
    var source = NewsSource.YAHOO
    val news = NewsRepository(listOf(YahooNews(http), GoogleNews(http)), { source }, { now })
    fun requested() = http.requests.map { it.url }

    assertEquals(NewsSource.YAHOO, news.headlines(Assets.apple)!!.source)
    news.headlines(Assets.apple)
    assertEquals(listOf(YahooNews.URL), requested())

    source = NewsSource.GOOGLE
    assertEquals("TipRanks", news.headlines(Assets.apple)!!.headlines.first().publisher)
    assertEquals(listOf(YahooNews.URL, GoogleNews.URL), requested())

    now += NewsRepository.MAX_AGE_MILLIS
    news.headlines(Assets.apple)
    news.headlines(Assets.apple, force = true)
    assertEquals(listOf(YahooNews.URL, GoogleNews.URL, GoogleNews.URL, GoogleNews.URL), requested())

    source = NewsSource.OFF
    assertNull(news.headlines(Assets.apple))
    assertEquals("nothing is fetched while news is off", 4, http.requests.size)
  }

  @Test
  fun `headlines come newest first, without duplicates, at most thirty`() = runTest {
    val many =
      (1..40).map { Headline("Story $it", "https://example.com/$it", "Example", publishedMillis = it * 1000L) } +
        Headline("Story 40 again", "https://example.com/40", "Example", publishedMillis = 1L) +
        Headline("Undated", "https://example.com/undated", null, publishedMillis = null)
    val feed =
      object : NewsFeed {
        override val source = NewsSource.YAHOO

        override suspend fun headlines(asset: Asset) = many
      }

    val headlines = NewsRepository(listOf(feed), { NewsSource.YAHOO }, { 0L }).headlines(Assets.apple)!!.headlines

    assertEquals(NewsRepository.MAX_HEADLINES, headlines.size)
    assertEquals((40 downTo 11).map { "Story $it" }, headlines.map { it.title })
  }
}
