package app.pricewatch.data.news

import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetType
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.model.Provider
import app.pricewatch.data.source.Http

/** One free news source. Asks for headlines about one asset; no key or account needed. */
interface NewsFeed {
  val source: NewsSource

  /** Throws [DataException] when the feed cannot be reached or read. */
  suspend fun headlines(asset: Asset): List<Headline>
}

private const val RSS = "application/rss+xml, application/xml;q=0.9, */*;q=0.1"

private suspend fun Http.feed(url: String, query: List<Pair<String, String>>): List<Headline> {
  val response = get(url, query, accept = RSS)
  if (response.code != 200) throw DataException(ErrorKind.SERVER, "News feed answered ${response.code}")
  return RssParser.parse(response.body)
}

/** Yahoo Finance's headline feed per ticker. */
class YahooNews(private val http: Http) : NewsFeed {
  override val source = NewsSource.YAHOO

  override suspend fun headlines(asset: Asset): List<Headline> =
    http.feed(URL, listOf("s" to symbol(asset), "region" to "US", "lang" to "en-US"))

  companion object {
    const val URL = "https://feeds.finance.yahoo.com/rss/2.0/headline"

    /** Yahoo's ticker for [asset]: `EUR/USD` is `EURUSD=X`, crypto pairs are `BTC-USD`. */
    internal fun symbol(asset: Asset): String =
      when {
        asset.provider == Provider.COINBASE -> asset.symbol
        '/' !in asset.symbol -> asset.symbol
        asset.type == AssetType.CRYPTO -> asset.symbol.replace('/', '-')
        else -> asset.symbol.replace("/", "") + "=X"
      }
  }
}

/** A Google News search for the asset's name. */
class GoogleNews(private val http: Http) : NewsFeed {
  override val source = NewsSource.GOOGLE

  override suspend fun headlines(asset: Asset): List<Headline> =
    http.feed(URL, listOf("q" to query(asset), "hl" to "en-US", "gl" to "US", "ceid" to "US:en")).map { headline ->
      // Google adds the publisher to each title, and its summary only repeats the title.
      val suffix = headline.publisher?.let { " - $it" }
      headline.copy(
        title = if (suffix != null && headline.title.endsWith(suffix)) headline.title.removeSuffix(suffix) else headline.title,
        summary = null,
      )
    }

  companion object {
    const val URL = "https://news.google.com/rss/search"

    internal fun query(asset: Asset): String =
      when (asset.type) {
        AssetType.STOCK -> "\"${asset.name}\" ${asset.symbol} stock"
        AssetType.ETF, AssetType.FUND, AssetType.INDEX -> "\"${asset.name}\" ${asset.symbol}"
        AssetType.CRYPTO -> "\"${asset.name}\" crypto"
        AssetType.FOREX -> "\"${asset.symbol}\" forex"
        else -> "\"${asset.name}\""
      }
  }
}
