package app.pricewatch.ui.balance

import app.pricewatch.data.model.AssetGroup
import app.pricewatch.testing.Assets
import org.junit.Assert.assertEquals
import org.junit.Test

class BalanceSectionsTest {
  private fun row(asset: app.pricewatch.data.model.Asset) = BalanceRow(asset, quantity = null, value = null)

  @Test
  fun `holdings follow the watchlist's sections, in the user's order, each in watchlist order`() {
    val state =
      BalanceUiState(
        rows = listOf(row(Assets.bitcoin), row(Assets.ether), row(Assets.apple), row(Assets.euro)),
        sectionOrder = listOf(AssetGroup.STOCKS, AssetGroup.OTHER, AssetGroup.CRYPTO, AssetGroup.INDICES),
      )

    assertEquals(listOf(AssetGroup.STOCKS, AssetGroup.OTHER, AssetGroup.CRYPTO), state.sections.map { it.group })
    assertEquals(listOf("BTC-USD", "ETH-USD"), state.sections.single { it.group == AssetGroup.CRYPTO }.rows.map { it.asset.symbol })
  }

  @Test
  fun `a section missing from a saved order still shows, at the end`() {
    val state = BalanceUiState(rows = listOf(row(Assets.apple), row(Assets.bitcoin)), sectionOrder = listOf(AssetGroup.CRYPTO))
    assertEquals(listOf(AssetGroup.CRYPTO, AssetGroup.STOCKS), state.sections.map { it.group })
  }
}
