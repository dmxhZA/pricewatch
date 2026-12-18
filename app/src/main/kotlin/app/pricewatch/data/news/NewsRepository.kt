package app.pricewatch.data.news

import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind

/** Headlines from one source, as last fetched. */
data class News(val source: NewsSource, val headlines: List<Headline>, val fetchedAtMillis: Long)

/**
 * Headlines about an asset from the source chosen in Settings, and only that one. Answers are
 * reused for a while, kept in memory only: news is cheap to fetch again after a restart.
 */
class NewsRepository(
  feeds: List<NewsFeed>,
  private val source: () -> NewsSource,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val feeds = feeds.associateBy { it.source }
  private val cache = LinkedHashMap<Pair<String, NewsSource>, News>()

  /** Null when news is turned off. Throws [DataException] when the source cannot be read. */
  suspend fun headlines(asset: Asset, force: Boolean = false): News? {
    val chosen = source()
    if (chosen == NewsSource.OFF) return null
    val key = asset.id to chosen
    if (!force) {
      synchronized(cache) { cache[key]?.takeIf { clock() - it.fetchedAtMillis in 0 until MAX_AGE_MILLIS } }
        ?.let { return it }
    }
    val feed = feeds[chosen] ?: throw DataException(ErrorKind.SERVER, "No feed for ${chosen.label}")
    val headlines =
      feed
        .headlines(asset)
        .distinctBy { it.link }
        .sortedByDescending { it.publishedMillis ?: Long.MIN_VALUE }
        .take(MAX_HEADLINES)
    val news = News(chosen, headlines, clock())
    synchronized(cache) {
      cache.remove(key)
      cache[key] = news
      while (cache.size > MAX_CACHED) cache.remove(cache.keys.first())
    }
    return news
  }

  companion object {
    const val MAX_AGE_MILLIS = 30 * 60_000L
    const val MAX_HEADLINES = 30
    private const val MAX_CACHED = 50
  }
}
