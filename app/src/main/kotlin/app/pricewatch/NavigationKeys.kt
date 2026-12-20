package app.pricewatch

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/** The list of followed assets; the app's home. */
@Serializable data object Watchlist : NavKey

/** Finding assets and adding them to the watchlist. */
@Serializable data object Search : NavKey

/** One asset's price, statistics and chart. */
@Serializable data class Detail(val assetId: String) : NavKey

@Serializable data object AppSettings : NavKey

/** What the user owns and how its value has grown. */
@Serializable data object Balance : NavKey

/** One news story's overview: what the feed says about it, with a link to the full article. */
@Serializable
data class NewsArticle(
  /** The asset whose news this is, for example `AAPL`. */
  val symbol: String,
  val title: String,
  val link: String,
  val publisher: String? = null,
  val publishedMillis: Long? = null,
  val summary: String? = null,
  /** The name of the feed it came from, for example "Yahoo Finance". */
  val source: String,
) : NavKey
