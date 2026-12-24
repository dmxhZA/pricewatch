package app.pricewatch.data.export

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ExportCodecTest {

  private fun resource(name: String): ByteArray =
    checkNotNull(javaClass.getResource("/export/$name")) { "missing $name" }.readBytes()

  /** Low, so the tests run fast; the golden files use the real number. */
  private val fastRounds = 1_000

  private fun sample(scope: BackupScope = BackupScope.ALL): ExportFile =
    BackupArchive.open(ByteArrayInputStream(resource("v1-app1.6/backup-all.zip"))).read(null).let {
      if (scope == BackupScope.ALL) it else it.copy(scope = scope, settings = null, portfolio = null)
    }

  private fun written(file: ExportFile, password: String? = null): ByteArray =
    ByteArrayOutputStream().also { BackupArchive.write(it, file, password?.toCharArray(), fastRounds) }.toByteArray()

  private fun opened(bytes: ByteArray) = BackupArchive.open(ByteArrayInputStream(bytes))

  private fun entries(zip: ByteArray): Map<String, ByteArray> =
    buildMap {
      ZipInputStream(ByteArrayInputStream(zip)).use { input ->
        while (true) {
          val entry = input.nextEntry ?: break
          put(entry.name, input.readBytes())
        }
      }
    }

  private fun zipOf(entries: Map<String, ByteArray>): ByteArray =
    ByteArrayOutputStream()
      .also { out ->
        ZipOutputStream(out).use { zip ->
          entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
          }
        }
      }
      .toByteArray()

  private inline fun refusal(block: () -> Unit): ExportFormatException {
    try {
      block()
    } catch (e: ExportFormatException) {
      return e
    }
    fail("expected a refusal")
    error("unreachable")
  }

  /** Every golden backup from earlier releases must keep restoring. */
  @Test
  fun `the golden backup without a password reads, skipping what it does not know`() {
    val file = sample()

    assertEquals(BackupScope.ALL, file.scope)
    assertEquals("1.6", file.appVersion)
    assertEquals(listOf("BTC-USD", "AAPL"), file.watchlist.assets.map { it.symbol })
    assertEquals("Mine", file.watchlist.assets[1].label)
    assertEquals(listOf("STOCKS", "CRYPTO", "INDICES", "OTHER"), file.watchlist.sectionOrder)
    assertEquals("EUR", file.settings!!.balanceCurrency)
    assertEquals(0.25, file.portfolio!!.holdings.single().quantity, 0.0)
    assertEquals(listOf(false, true), file.portfolio!!.balanceDays.map { it.provisional })
  }

  @Test
  fun `the golden protected backup opens with its password`() {
    val backup = opened(resource("v1-app1.6/backup-protected.zip"))
    assertTrue(backup.needsPassword)
    assertEquals(600_000, backup.manifest.encryption!!.iterations)

    assertEquals(sample(), backup.read("correct horse battery staple".toCharArray()))
  }

  @Test
  fun `a backup survives writing and reading, in both scopes, with and without a password`() {
    for (scope in BackupScope.entries) {
      val file = sample(scope).copy(exportedAt = "2026-12-24T08:00:00Z")
      assertEquals(file, opened(written(file)).read(null))
      assertEquals(file, opened(written(file, "a long passphrase")).read("a long passphrase".toCharArray()))
    }
  }

  @Test
  fun `a backup without a password is a zip of readable files, one with a password shows nothing`() {
    val plain = entries(written(sample()))
    assertEquals(listOf("manifest.json", "watchlist.json", "settings.json", "portfolio.json"), plain.keys.toList())
    assertTrue(plain.getValue("watchlist.json").decodeToString().contains("BTC-USD"))

    val bytes = written(sample(), "a long passphrase")
    val sealed = entries(bytes)
    assertEquals(listOf("manifest.json", "data.enc"), sealed.keys.toList())
    assertFalse(bytes.toString(Charsets.ISO_8859_1).contains("BTC-USD"))
    assertFalse(sealed.getValue("manifest.json").decodeToString().contains("BTC-USD"))
  }

  @Test
  fun `a watchlist backup is tiny`() {
    assertTrue(written(sample(BackupScope.WATCHLIST)).size < 1_500)
  }

  @Test
  fun `a wrong or missing password is refused, and so is a changed manifest or sealed part`() {
    val bytes = written(sample(), "a long passphrase")
    assertTrue(refusal { opened(bytes).read("guess".toCharArray()) } is BackupPasswordException)
    assertTrue(refusal { opened(bytes).read(null) } is BackupPasswordException)

    // The manifest is authenticated: saying the backup holds only the watchlist breaks it.
    val files = entries(bytes)
    val manifest = files.getValue("manifest.json").decodeToString().replace("\"all\"", "\"watchlist\"").encodeToByteArray()
    val relabelled = zipOf(files + ("manifest.json" to manifest))
    assertTrue(refusal { opened(relabelled).read("a long passphrase".toCharArray()) } is BackupPasswordException)

    val sealed = files.getValue("data.enc").copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
    val changed = zipOf(files + ("data.enc" to sealed))
    assertTrue(refusal { opened(changed).read("a long passphrase".toCharArray()) } is BackupPasswordException)
  }

  @Test
  fun `the password is cleared once used`() {
    val password = "a long passphrase".toCharArray()
    val bytes = ByteArrayOutputStream().also { BackupArchive.write(it, sample(), password, fastRounds) }.toByteArray()
    assertArrayEquals(CharArray(password.size), password)

    val again = "a long passphrase".toCharArray()
    opened(bytes).read(again)
    assertArrayEquals(CharArray(again.size), again)
  }

  @Test
  fun `damaged, foreign, oversized and duplicated files are refused with a reason`() {
    assertTrue(refusal { opened("not a zip at all".encodeToByteArray()) }.message!!.contains("Not a PriceWatch"))
    assertTrue(refusal { opened(zipOf(mapOf("photo.json" to "{}".encodeToByteArray()))) }.message!!.contains("Not a PriceWatch"))
    assertTrue(refusal { opened(resource("bad-duplicate.zip")) }.message!!.contains("appears twice"))

    // A zip bomb: 33 MB of zeros packs into a few kilobytes.
    val bomb = zipOf(mapOf("manifest.json" to written(sample()).let(::entries).getValue("manifest.json"), "watchlist.json" to ByteArray(33 * 1024 * 1024)))
    assertTrue(bomb.size < 100_000)
    assertTrue(refusal { opened(bomb) }.message!!.contains("too large"))

    // A backup without its watchlist.
    val files = entries(written(sample()))
    assertTrue(refusal { opened(zipOf(files - "watchlist.json")).read(null) }.message!!.contains("no watchlist"))
    assertTrue(refusal { opened(zipOf(files + ("portfolio.json" to "{\"holdings\":[{\"oops\":1}]}".encodeToByteArray()))).read(null) }.message!!.contains("damaged"))
  }

  @Test
  fun `skipped entries count toward the size limits too`() {
    val files = entries(written(sample()))
    // Skipping an entry still decompresses it; 40 MB of zeros packs into a few kilobytes.
    val bomb = zipOf(files + ("ignored.bin" to ByteArray(40 * 1024 * 1024)))
    assertTrue(refusal { opened(bomb) }.message!!.contains("too large"))
  }

  @Test
  fun `an entry name that is not valid UTF-8 is refused, not a crash`() {
    val bytes =
      ByteArrayOutputStream()
        .also { out ->
          ZipOutputStream(out, Charsets.ISO_8859_1).use { zip ->
            zip.putNextEntry(ZipEntry("caf\u00e9\u00ff.json"))
            zip.write("{}".encodeToByteArray())
            zip.closeEntry()
          }
        }
        .toByteArray()
    assertTrue(refusal { opened(bytes) }.message!!.contains("Not a PriceWatch"))
  }

  @Test
  fun `an unknown file is skipped unread, even if it is not valid JSON`() {
    val files = entries(written(sample()))
    val withFuture = zipOf(files + ("future.json" to "{ not json".encodeToByteArray()))
    assertEquals(sample().watchlist, opened(withFuture).read(null).watchlist)
  }

  @Test
  fun `a full backup missing its portfolio or settings is refused, so restoring cannot wipe them`() {
    val files = entries(written(sample()))
    assertTrue(refusal { opened(zipOf(files - "portfolio.json")).read(null) }.message!!.contains("portfolio.json"))
    assertTrue(refusal { opened(zipOf(files - "settings.json")).read(null) }.message!!.contains("settings.json"))
  }

  @Test
  fun `the writer counts the manifest toward the total, as the reader does`() {
    val file = sample()
    val plain = entries(written(file))
    val exact = plain.values.sumOf { it.size.toLong() }
    // Room for every file but not the manifest: refused, and nothing written.
    val tooSmall = BackupArchive.Limits(totalBytes = exact - 1)
    val out = ByteArrayOutputStream()
    assertTrue(refusal { BackupArchive.write(out, file, null, fastRounds, tooSmall) }.message!!.contains("too large"))
    assertEquals(0, out.size())
    // Exactly enough: written, and the reader with the same limits restores it.
    val fits = BackupArchive.Limits(totalBytes = exact)
    val bytes = ByteArrayOutputStream().also { BackupArchive.write(it, file, null, fastRounds, fits) }.toByteArray()
    assertEquals(file, BackupArchive.open(ByteArrayInputStream(bytes), fits).read(null))
  }

  @Test
  fun `a sealed part too large to restore leaves the output untouched`() {
    // Random names do not compress, so the sealed zip is about as large as all files together.
    val random = java.util.Random(7)
    fun noise() = (1..3_000).map { "0123456789abcdef"[random.nextInt(16)] }.joinToString("")
    val file =
      sample().let {
        it.copy(
          watchlist = it.watchlist.copy(assets = listOf(ExportAsset("COINBASE", noise(), "a", "CRYPTO"))),
          portfolio = it.portfolio!!.copy(heldAssets = listOf(ExportAsset("COINBASE", noise(), "b", "CRYPTO"))),
        )
      }
    val largestFile = ExportCodec.encodeContents(file).values.maxOf { it.size }
    // Each data file fits, the sealed zip of all of them does not.
    val limits = BackupArchive.Limits(entryBytes = largestFile + 10)
    val out = ByteArrayOutputStream()
    assertTrue(refusal { BackupArchive.write(out, file, "a long passphrase".toCharArray(), fastRounds, limits) }.message!!.contains("too large"))
    assertEquals(0, out.size())
  }

  @Test
  fun `a backup too large to restore is not written`() {
    val day = ExportBalanceDay("2026-12-01", "COINBASE|BTC-USD|Coinbase", 0.25, 71249.6, "USD", 17812.4, "USD")
    val huge = sample().let { it.copy(portfolio = it.portfolio!!.copy(balanceDays = List(200_000) { day })) }
    val out = ByteArrayOutputStream()
    assertTrue(refusal { BackupArchive.write(out, huge, null, fastRounds) }.message!!.contains("too large"))
    assertEquals("nothing written", 0, out.size())
  }

  @Test
  fun `manifests that are newer, foreign or damaged are refused with a reason`() {
    fun refused(text: String): String = refusal { ExportCodec.decodeManifest(text.encodeToByteArray()) }.message.orEmpty()

    assertTrue(refused("""{"format":"pricewatch","formatVersion":99,"scope":"all"}""").contains("newer version"))
    assertTrue(refused("""{"format":"something-else","formatVersion":1,"scope":"all"}""").contains("Not a PriceWatch"))
    assertTrue(refused("not json at all").contains("Not a PriceWatch"))
    assertTrue(refused("[1, 2]").contains("Not a PriceWatch"))
    // A header of the wrong type, or a version below the first.
    assertTrue(refused("""{"format":{},"formatVersion":1}""").contains("Not a PriceWatch"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":[]}""").contains("no format version"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":0}""").contains("invalid format version"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":${Int.MIN_VALUE}}""").contains("invalid format version"))
    assertTrue(refused("""{"format":"pricewatch","formatVersion":1}""").contains("damaged"))
  }

  @Test
  fun `values and scopes a newer app may add still read`() {
    val manifest = ExportCodec.decodeManifest("""{"format":"pricewatch","formatVersion":1,"scope":"portfolio-only"}""".encodeToByteArray())
    val watchlist = """{"assets":[{"provider":"SOME_FUTURE_EXCHANGE","symbol":"X","name":"X","type":"CRYPTO"}]}"""
    val file = ExportCodec.decodeContents(manifest, mapOf("watchlist.json" to watchlist.encodeToByteArray()))

    assertEquals(BackupScope.WATCHLIST, file.scope)
    assertEquals("SOME_FUTURE_EXCHANGE", file.watchlist.assets.single().provider)
    assertNull(file.portfolio)
  }
}
