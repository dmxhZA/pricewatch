package app.pricewatch.data.balance

import app.pricewatch.data.history.PriceHistory
import app.pricewatch.data.model.Asset
import app.pricewatch.data.store.WatchlistStore

/**
 * Taking an asset off the watchlist, from whichever screen: the user owns none of it from today
 * on, its stored price history is deleted, and its portfolio history stays. Undo puts the asset and
 * the amount back; its prices are downloaded again.
 */
class AssetRemoval(
  private val watchlist: WatchlistStore,
  private val balance: BalanceRepository,
  private val history: PriceHistory,
) {

  /** What [remove] took away, so that [restore] can put it back. */
  data class Removed(val index: Int, val amount: Double?)

  fun remove(asset: Asset): Removed {
    val index = watchlist.assets.value.indexOfFirst { it.id == asset.id }
    val amount = balance.holdings.value[asset.id]
    watchlist.remove(asset.id)
    if (amount != null) balance.setHolding(asset, 0.0)
    // Its price history goes too; the portfolio's recorded days stay, they are past balances.
    history.forget(asset)
    return Removed(index, amount)
  }

  fun restore(asset: Asset, removed: Removed) {
    watchlist.add(asset, removed.index.coerceAtLeast(0))
    removed.amount?.let { balance.setHolding(asset, it) }
  }
}
