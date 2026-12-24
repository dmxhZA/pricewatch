package app.pricewatch

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/** The app's home: the watchlist and portfolio tabs. */
@Serializable data object Home : NavKey

/** Finding assets and adding them to the watchlist. */
@Serializable data object Search : NavKey

/** One asset's price, statistics and chart. */
@Serializable data class Detail(val assetId: String) : NavKey

@Serializable data object AppSettings : NavKey

/** Saving a backup to a file, and restoring one. */
@Serializable data object Backup : NavKey

/** Version, data sources, last updates and privacy. */
@Serializable data object About : NavKey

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
