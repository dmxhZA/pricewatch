package app.pricewatch.data.store

import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.QuoteDao
import app.pricewatch.data.db.QuoteRow
import app.pricewatch.data.model.Quote
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The latest quote of every asset, by asset id, kept in memory and in the `quotes` table so the app
 * opens with the last known prices. Each new quote writes one row.
 */
class QuoteStore(private val dao: QuoteDao, private val writer: DbWriter) {

  private val _quotes = MutableStateFlow(dao.all().associate { it.assetId to it.toQuote() })
  val quotes: StateFlow<Map<String, Quote>> = _quotes.asStateFlow()

  fun put(assetId: String, quote: Quote) {
    synchronized(this) {
      _quotes.update { it + (assetId to quote) }
      writer.submit { dao.upsert(listOf(QuoteRow.of(assetId, quote))) }
    }
  }

  fun retainOnly(assetIds: Set<String>) {
    synchronized(this) {
      if (_quotes.value.keys.all { it in assetIds }) return
      _quotes.update { it.filterKeys(assetIds::contains) }
      writer.submit { dao.retainOnly(assetIds) }
    }
  }
}
