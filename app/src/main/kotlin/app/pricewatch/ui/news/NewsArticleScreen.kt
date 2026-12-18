package app.pricewatch.ui.news

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.pricewatch.NewsArticle
import app.pricewatch.ui.common.openInBrowser
import app.pricewatch.ui.format.Formatters
import app.pricewatch.ui.preview.PreviewData
import app.pricewatch.ui.theme.PriceWatchTheme

@Composable
fun NewsArticleRoute(article: NewsArticle, onBack: () -> Unit) {
  val context = LocalContext.current
  NewsArticleScreen(article, onOpenArticle = { context.openInBrowser(article.link) }, onBack = onBack)
}

/** A news story's overview: headline, who wrote it and when, and the feed's summary. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewsArticleScreen(article: NewsArticle, onOpenArticle: () -> Unit, onBack: () -> Unit) {
  Scaffold(
    topBar = {
      TopAppBar(
        navigationIcon = {
          IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
        },
        title = { Text("${article.symbol} news") },
      )
    }
  ) { innerPadding ->
    Column(
      Modifier.padding(innerPadding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      val byline =
        listOfNotNull(article.publisher, article.publishedMillis?.let { Formatters.moment(it) }).joinToString(" · ")
      if (byline.isNotEmpty()) {
        Text(byline, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      Text(article.title, style = MaterialTheme.typography.headlineSmall)
      Text(
        article.summary ?: "${article.source} gave no summary for this story.",
        style = MaterialTheme.typography.bodyLarge,
        color = if (article.summary == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
      )
      Button(onClick = onOpenArticle, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text("Read the full article")
      }
      Text(
        listOfNotNull(
            article.summary?.let { "Summary from ${article.source}." },
            "The full article" + (article.publisher?.let { " from $it" } ?: "") + " opens in your browser.",
          )
          .joinToString(" "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Preview(showBackground = true)
@Composable
private fun NewsArticlePreview() {
  PriceWatchTheme { NewsArticleScreen(PreviewData.newsArticle, {}, {}) }
}

@Preview(showBackground = true)
@Composable
private fun NewsArticleDarkPreview() {
  PriceWatchTheme(darkTheme = true) { NewsArticleScreen(PreviewData.newsArticle.copy(summary = null), {}, {}) }
}
