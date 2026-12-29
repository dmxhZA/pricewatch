package app.pricewatch.data.source

import app.pricewatch.data.history.Bars
import app.pricewatch.data.history.Resolution
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.Provider
import app.pricewatch.data.model.Quote
import app.pricewatch.data.model.SearchResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One source of market data. All failures surface as
 * [app.pricewatch.data.model.DataException] so the UI can explain them.
 */
interface MarketDataSource {
  val provider: Provider

  /**
   * Set while a request is held back by the provider's rate limit: the time (epoch millis) at which
   * it will go out. Null when nothing is waiting.
   */
  val waitingUntil: StateFlow<Long?>
    get() = NOT_WAITING

  /** Instruments matching [query]. A blank query returns a few suggestions, or nothing. */
  suspend fun search(query: String): SearchResult

  /**
   * Fetches a quote for each asset. Results arrive as they become available, so a rate-limited
   * provider can deliver a long list in several batches. Every asset gets exactly one result.
   */
  fun quotes(assets: List<Asset>): Flow<Pair<Asset, Result<Quote>>>

  /**
   * Bars of [resolution] from [fromMillis] to now, oldest first. Daily bars are stamped at 00:00
   * UTC of their date. Empty when the provider has none for the span.
   */
  suspend fun bars(asset: Asset, resolution: Resolution, fromMillis: Long): Bars

  private companion object {
    val NOT_WAITING: StateFlow<Long?> = MutableStateFlow(null)
  }
}
