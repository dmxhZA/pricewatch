package app.pricewatch.data.balance

import app.pricewatch.data.model.Asset
import app.pricewatch.data.store.WatchlistStore

/**
 * Taking an asset off the watchlist, from whichever screen: the user owns none of it from today
 * on, and its history stays. Undo puts both back.
 */
class AssetRemoval(private val watchlist: WatchlistStore, private val balance: BalanceRepository) {

  /** What [remove] took away, so that [restore] can put it back. */
  data class Removed(val index: Int, val amount: Double?)

  fun remove(asset: Asset): Removed {
    val index = watchlist.assets.value.indexOfFirst { it.id == asset.id }
    val amount = balance.holdings.value[asset.id]
    watchlist.remove(asset.id)
    if (amount != null) balance.setHolding(asset, 0.0)
    return Removed(index, amount)
  }

  fun restore(asset: Asset, removed: Removed) {
    watchlist.add(asset, removed.index.coerceAtLeast(0))
    removed.amount?.let { balance.setHolding(asset, it) }
  }
}
