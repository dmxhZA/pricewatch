package app.pricewatch.data.news

import android.util.Xml
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.net.URISyntaxException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** Reads the `<item>`s of an RSS 2.0 feed, with Android's built-in XML parser. */
internal object RssParser {

  /** Throws [DataException] of kind SERVER when [xml] is not a readable feed. */
  fun parse(xml: String): List<Headline> =
    try {
      read(xml)
    } catch (e: XmlPullParserException) {
      throw DataException(ErrorKind.SERVER, "Unreadable news feed", e)
    } catch (e: IOException) {
      throw DataException(ErrorKind.SERVER, "Unreadable news feed", e)
    }

  private fun read(xml: String): List<Headline> {
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setInput(StringReader(xml))
    val headlines = mutableListOf<Headline>()
    var fields: MutableMap<String, String>? = null
    var isFeed = false
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      if (parser.eventType == XmlPullParser.START_TAG) {
        if (parser.name == "rss" || parser.name == "channel") isFeed = true
        when {
          parser.name == "item" -> fields = mutableMapOf()
          fields != null && parser.name in FIELDS -> fields[parser.name] = parser.nextText().trim()
        }
      } else if (parser.eventType == XmlPullParser.END_TAG && parser.name == "item") {
        fields?.let { toHeadline(it) }?.let(headlines::add)
        fields = null
      }
    }
    // A sign-in page of a public Wi-Fi, say, must not read as "no news".
    if (!isFeed) throw DataException(ErrorKind.SERVER, "Not a news feed")
    return headlines
  }

  private fun toHeadline(fields: Map<String, String>): Headline? {
    val title = fields["title"]?.takeIf { it.isNotEmpty() } ?: return null
    // A headline is only worth showing if its article can be opened.
    val link = fields["link"] ?: return null
    val site = webAddress(link) ?: return null
    return Headline(
      title = title,
      link = link,
      publisher = fields["source"]?.takeIf { it.isNotEmpty() } ?: site.removePrefix("www."),
      publishedMillis = fields["pubDate"]?.let(::parseDate),
      summary = fields["description"]?.let(::plainText)?.takeIf { it.isNotEmpty() },
    )
  }

  /** RSS dates look like "Fri, 18 Dec 2026 00:07:50 +0000" or "... GMT". */
  internal fun parseDate(text: String): Long? =
    try {
      ZonedDateTime.parse(text.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
      null
    }

  /** The site of a well-formed http(s) address, or null for anything else (a space in it, say). */
  private fun webAddress(link: String): String? =
    try {
      URI(link).takeIf { it.scheme == "https" || it.scheme == "http" }?.host
    } catch (_: URISyntaxException) {
      null
    }

  /** Drops any HTML the description carries and shortens it to a teaser. */
  private fun plainText(html: String): String {
    val text = html.replace(Regex("<[^>]*>"), " ").replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()
    return if (text.length <= MAX_SUMMARY) text else text.take(MAX_SUMMARY).substringBeforeLast(' ') + "…"
  }

  private val FIELDS = setOf("title", "link", "pubDate", "description", "source")
  /** Long enough for Yahoo's summaries (up to about 500 characters), short enough for one screen. */
  private const val MAX_SUMMARY = 1200
}
