package app.pricewatch.ui.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.news.Headline
import app.pricewatch.data.news.NewsSource
import app.pricewatch.ui.format.Formatters
import app.pricewatch.ui.preview.PreviewData
import app.pricewatch.ui.theme.PriceWatchTheme
import kotlinx.coroutines.delay

/** Headlines about the asset from the source chosen in Settings; nothing when news is off. */
@Composable
internal fun NewsSection(
  symbol: String,
  news: NewsUiState,
  onRetry: () -> Unit,
  onOpen: (String) -> Unit,
) {
  if (news.source == NewsSource.OFF) return
  val nowMillis = currentTime()
  var showAll by rememberSaveable(symbol) { mutableStateOf(false) }
  Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
    Text(
      "News",
      style = MaterialTheme.typography.titleMedium,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    when {
      news.headlines.isNotEmpty() -> {
        val shown = if (showAll) news.headlines else news.headlines.take(COLLAPSED)
        shown.forEach { headline ->
          HorizontalDivider(Modifier.padding(horizontal = 16.dp))
          HeadlineRow(headline, nowMillis, onOpen)
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        if (!showAll && news.headlines.size > COLLAPSED) {
          TextButton(onClick = { showAll = true }, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text("Show more")
          }
        }
        if (news.error != null) Note("Could not refresh: ${news.error.message()}")
      }
      news.loading -> {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
          Text("Loading headlines…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp))
        }
      }
      news.error != null -> {
        Note("Could not load headlines: ${news.error.message()}")
        TextButton(onClick = onRetry, modifier = Modifier.padding(horizontal = 4.dp)) { Text("Try again") }
      }
      else -> Note("No recent news for $symbol.")
    }
    Note("Headlines from ${news.source.label}. Change the source in Settings.")
  }
}

/** The time, updated once a minute while the screen is visible, so headline ages keep moving. */
@Composable
private fun currentTime(): Long {
  val lifecycleOwner = LocalLifecycleOwner.current
  val now by
    produceState(System.currentTimeMillis(), lifecycleOwner) {
      lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
          value = System.currentTimeMillis()
          delay(60_000)
        }
      }
    }
  return now
}

@Composable
private fun HeadlineRow(headline: Headline, nowMillis: Long, onOpen: (String) -> Unit) {
  Column(
    Modifier.fillMaxWidth()
      .heightIn(min = 48.dp)
      .clickable(role = Role.Button, onClickLabel = "Open article") { onOpen(headline.link) }
      .padding(horizontal = 16.dp, vertical = 10.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Text(
      headline.title,
      style = MaterialTheme.typography.bodyLarge,
      fontWeight = FontWeight.Medium,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    val byline = listOfNotNull(headline.publisher, headline.publishedMillis?.let { Formatters.age(it, nowMillis) })
    if (byline.isNotEmpty()) {
      Text(
        byline.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun Note(text: String) {
  Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
  )
}

private fun ErrorKind.message(): String =
  when (this) {
    ErrorKind.NETWORK -> "no connection."
    else -> "the news source did not answer properly."
  }

private const val COLLAPSED = 10

@Preview(showBackground = true)
@Composable
private fun NewsSectionPreview() {
  PriceWatchTheme { NewsSection("AAPL", PreviewData.appleNews, {}, {}) }
}

@Preview(showBackground = true)
@Composable
private fun NewsSectionDarkPreview() {
  PriceWatchTheme(darkTheme = true) {
    Surface { NewsSection("AAPL", NewsUiState(source = NewsSource.GOOGLE, loading = false, error = ErrorKind.NETWORK), {}, {}) }
  }
}
