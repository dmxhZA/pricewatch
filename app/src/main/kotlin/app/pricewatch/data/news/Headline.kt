package app.pricewatch.data.news

import kotlinx.serialization.Serializable

/** One news headline about an asset, as a feed lists it. */
data class Headline(
  val title: String,
  /** The article; opened in the browser. */
  val link: String,
  /** Who wrote it, for example "Reuters"; null if the feed does not say. */
  val publisher: String?,
  /** When it was published; null if the feed gives no readable time. */
  val publishedMillis: Long?,
  /** A short plain-text summary, if the feed has one. */
  val summary: String? = null,
)

/** Where headlines come from. Only one is used at a time; the user picks it in Settings. */
@Serializable
enum class NewsSource(val label: String) {
  YAHOO("Yahoo Finance"),
  GOOGLE("Google News"),
  OFF("Don't show news"),
}
