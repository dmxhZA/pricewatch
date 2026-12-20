package app.pricewatch.ui.preview

import app.pricewatch.data.balance.BalancePoint
import app.pricewatch.ui.balance.BalanceRow
import app.pricewatch.ui.balance.BalanceUiState
import app.pricewatch.NewsArticle
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetGroup
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.Candle
import app.pricewatch.data.model.ChangeBasis
import app.pricewatch.data.model.ChartRange
import app.pricewatch.data.model.Provider
import app.pricewatch.data.model.Quote
import app.pricewatch.ui.detail.ChartUiState
import app.pricewatch.ui.detail.DetailUiState
import app.pricewatch.ui.detail.NewsUiState
import app.pricewatch.data.news.Headline
import app.pricewatch.data.news.NewsSource
import app.pricewatch.ui.search.SearchUiState
import app.pricewatch.ui.search.SectionState
import app.pricewatch.ui.watchlist.WatchlistRow
import app.pricewatch.ui.watchlist.WatchlistUiState
import kotlin.math.sin

/** Made-up but realistic values for the screens' design-time previews. */
internal object PreviewData {
  private const val NOW = 1_794_603_540_000L // 2026-11-13 20:59 UTC

  val apple = Asset(Provider.TWELVE_DATA, "AAPL", "Apple Inc.", AssetType.STOCK, "NASDAQ", "USD")
  val sp500 = Asset(Provider.TWELVE_DATA, "SPY", "SPDR S&P 500 ETF Trust", AssetType.ETF, "NYSE", "USD")
  val euro = Asset(Provider.TWELVE_DATA, "EUR/USD", "Euro / US Dollar", AssetType.FOREX, currency = "USD")
  val bitcoin = Asset(Provider.COINBASE, "BTC-USD", "Bitcoin", AssetType.CRYPTO, "Coinbase", "USD")
  val ether = Asset(Provider.COINBASE, "ETH-USD", "Ethereum", AssetType.CRYPTO, "Coinbase", "USD", label = "Ether (long-term)")

  private val appleQuote =
    Quote(
      price = 356.27,
      change = 1.39,
      changePercent = 0.39,
      changeBasis = ChangeBasis.PREVIOUS_CLOSE,
      open = 357.97,
      high = 360.83,
      low = 355.76,
      previousClose = 354.88,
      volume = 39_099_985.0,
      yearLow = 243.42,
      yearHigh = 360.83,
      currency = "USD",
      marketOpen = false,
      asOfMillis = NOW,
      fetchedAtMillis = NOW,
    )

  private val bitcoinQuote =
    Quote(
      price = 68_161.53,
      change = -2_012.66,
      changePercent = -2.87,
      changeBasis = ChangeBasis.ROLLING_24H,
      open = 70_174.19,
      high = 70_245.69,
      low = 67_555.0,
      volume = 15_141.07,
      currency = "USD",
      marketOpen = true,
      asOfMillis = NOW,
      fetchedAtMillis = NOW,
    )

  val watchlist =
    WatchlistUiState(
      rows =
        listOf(
          // In display order, as the store keeps them.
          WatchlistRow(bitcoin, bitcoinQuote),
          WatchlistRow(ether, bitcoinQuote.copy(price = 2_412.9, change = 0.0, changePercent = 0.0)),
          WatchlistRow(apple, appleQuote),
          WatchlistRow(sp500, appleQuote.copy(price = 688.12, change = -3.05, changePercent = -0.44)),
          WatchlistRow(euro, appleQuote.copy(price = 1.10214, change = -0.00033, changePercent = -0.03, marketOpen = true)),
        ),
      updatedAtMillis = NOW,
    )

  val search =
    SearchUiState(
      query = "a",
      crypto = SectionState.Results(listOf(bitcoin, ether.copy(label = null))),
      market = SectionState.Results(listOf(apple, sp500, euro), hiddenCount = 4),
      added = mapOf(apple.id to AssetGroup.STOCKS, bitcoin.id to AssetGroup.CRYPTO),
    )

  private fun candles(count: Int, start: Double, stepMillis: Long): List<Candle> =
    List(count) { i ->
      // A gentle upward drift with two overlaid waves, so the line looks like a market.
      val close = start * (1 + 0.012 * sin(i / 9.0) + 0.006 * sin(i / 2.3) + 0.0003 * i)
      Candle(NOW - (count - 1 - i) * stepMillis, open = close, high = close, low = close, close = close)
    }

  /** Ages are shown against the real clock, so these are dated relative to it. */
  private fun ago(minutes: Long) = System.currentTimeMillis() - minutes * 60_000L

  val appleNews =
    NewsUiState(
      source = NewsSource.YAHOO,
      loading = false,
      headlines =
        listOf(
          Headline("Apple expands chip partnership to build modems in Virginia", "https://example.com/1", "Reuters", ago(25)),
          Headline("What analysts expect from Apple's next quarter", "https://example.com/2", "fool.com", ago(3 * 60)),
          Headline("Tech stocks rebound as memory makers rally", "https://example.com/3", "investors.com", ago(26 * 60)),
        ),
    )

  val newsArticle =
    NewsArticle(
      symbol = "AAPL",
      title = "Apple expands chip partnership to build modems in Virginia",
      link = "https://example.com/1",
      publisher = "Reuters",
      publishedMillis = ago(25),
      summary =
        "Micron Technology announced an expanded partnership with Apple to produce memory for Apple's in-house " +
          "5G modems at its Manassas, Virginia facility, backed by about \$8.5 billion in purchase commitments " +
          "and targeted production starting in 2028.",
      source = "Yahoo Finance",
    )

  val balance =
    BalanceUiState(
      currency = "USD",
      rows =
        listOf(
          BalanceRow(bitcoin, 0.25, 17_812.40),
          BalanceRow(apple, 12.0, 4_275.24),
          BalanceRow(sp500, null, null),
        ),
      total = 22_087.64,
      hasHoldings = true,
      recordedDays = 30,
      history =
        (0 until 30).map { i ->
          BalancePoint(
            java.time.LocalDate.of(2026, 11, 20).plusDays(i.toLong()),
            19_500.0 + i * 85.0 + 400 * kotlin.math.sin(i / 3.0),
          )
        },
      lastUpdatedMillis = NOW,
    )

  val detail =
    DetailUiState(
      asset = apple,
      quote = appleQuote,
      selectedRange = ChartRange.DAY,
      chart = ChartUiState(candles(78, 352.0, 5 * 60_000L), ChartRange.DAY, loading = false),
      news = appleNews,
    )

  val detailCrypto =
    DetailUiState(
      asset = bitcoin,
      quote = bitcoinQuote,
      selectedRange = ChartRange.MONTH,
      chart = ChartUiState(candles(120, 71_000.0, 6 * 3_600_000L), ChartRange.MONTH, loading = false),
    )
}
