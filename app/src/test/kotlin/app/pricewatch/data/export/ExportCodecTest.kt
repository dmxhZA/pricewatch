package app.pricewatch.data.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExportCodecTest {

  private fun resource(name: String) =
    checkNotNull(javaClass.getResource("/export/$name")) { "missing $name" }.readText()

  /** Every golden file from earlier releases must keep importing. */
  @Test
  fun `every golden export file reads`() {
    val file = ExportCodec.decode(resource("v1-app1.6.json"))

    assertEquals(1, file.formatVersion)
    assertEquals(listOf("BTC-USD", "AAPL"), file.watchlist.map { it.symbol })
    assertEquals("Mine", file.watchlist[1].label)
    assertEquals(listOf("STOCKS", "CRYPTO", "INDICES", "OTHER"), file.sectionOrder)
    assertEquals("EUR", file.settings.balanceCurrency)
    assertEquals(0.25, file.holdings.single().quantity, 0.0)
    assertEquals("EUR", file.balanceDays.single().valueCurrency)
  }

  @Test
  fun `a file survives writing and reading`() {
    val original = ExportCodec.decode(resource("v1-app1.6.json")).copy(exportedAt = "2026-12-23T00:00:00Z")
    assertEquals(original, ExportCodec.decode(ExportCodec.encode(original)))
  }

  @Test
  fun `values a newer app may add read as plain text`() {
    val text =
      resource("v1-app1.6.json").replace("\"provider\": \"COINBASE\"", "\"provider\": \"SOME_FUTURE_EXCHANGE\"")
    assertTrue(ExportCodec.decode(text).watchlist.any { it.provider == "SOME_FUTURE_EXCHANGE" })
  }

  @Test
  fun `newer, foreign and damaged files are refused with a reason`() {
    fun refused(text: String): String =
      try {
        ExportCodec.decode(text)
        fail("expected a refusal")
        ""
      } catch (e: ExportFormatException) {
        e.message.orEmpty()
      }

    assertTrue(refused("""{"format":"pricewatch","formatVersion":99}""").contains("newer version"))
    assertTrue(refused("""{"format":"something-else","formatVersion":1}""").contains("Not a PriceWatch"))
    assertTrue(refused("not json at all").contains("Not a PriceWatch"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":1,"holdings":[{"oops":1}]}""").contains("damaged"))
    // A header of the wrong type, or a version below the first.
    assertTrue(refused("""{"format":{},"formatVersion":1}""").contains("Not a PriceWatch"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":[]}""").contains("no format version"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":0}""").contains("invalid format version"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":${Int.MIN_VALUE}}""").contains("invalid format version"))
  }
}
