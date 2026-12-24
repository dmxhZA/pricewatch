package app.pricewatch.data.export

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A backup file: a zip, written and read with `java.util.zip`.
 *
 * Without a password it holds `manifest.json` and the data files, readable with any unzip tool.
 * With one it holds `manifest.json` and `data.enc`: a zip of the same data files, compressed and
 * then sealed by [BackupCrypto], with the manifest's bytes authenticated alongside.
 */
object BackupArchive {
  const val SEALED = "data.enc"

  /**
   * Uncompressed size limits, so a hostile file cannot fill the memory (a zip bomb). The writer
   * keeps to them too, so every backup saved can be restored. Ten years of a 20-asset portfolio
   * come to about 15 MB.
   */
  internal class Limits(val entryBytes: Int = 32 * 1024 * 1024, val totalBytes: Long = 64L * 1024 * 1024, val entries: Int = 64)

  private val DEFAULT_LIMITS = Limits()

  /** Names read from a zip; anything else, a path with folders in it say, is skipped. */
  private val DATA_FILE = Regex("[a-z0-9_-]{1,64}\\.json")

  /**
   * Writes [file] to [out], sealed with [password] if one is given. [password] is cleared
   * afterwards. Blocking, and slow with a password: run it off the main thread.
   */
  fun write(out: OutputStream, file: ExportFile, password: CharArray?, iterations: Int = BackupCrypto.ITERATIONS) =
    write(out, file, password, iterations, DEFAULT_LIMITS)

  internal fun write(out: OutputStream, file: ExportFile, password: CharArray?, iterations: Int, limits: Limits) {
    // Everything is built and checked against the reader's limits before a byte is written: a
    // backup the reader would refuse is not saved, and the output stays untouched.
    val entries: Map<String, ByteArray> =
      try {
        val contents = ExportCodec.encodeContents(file)
        if (password == null) {
          val manifest = ExportCodec.encodeManifest(ExportCodec.manifestOf(file, contents.keys, encryption = null))
          mapOf(ExportCodec.MANIFEST to manifest) + contents
        } else {
          // The inner zip is read with the same limits.
          checkFits(contents, limits)
          val parameters = BackupCrypto.newParameters(iterations)
          val manifest = ExportCodec.encodeManifest(ExportCodec.manifestOf(file, contents.keys, parameters))
          // Compressed first: encrypted bytes do not compress.
          val sealed = BackupCrypto.seal(zipOf(contents), password, parameters, associated = manifest)
          mapOf(ExportCodec.MANIFEST to manifest, SEALED to sealed)
        }
      } finally {
        password?.fill('\u0000')
      }
    checkFits(entries, limits)
    ZipOutputStream(out).use { zip -> entries.forEach { (name, bytes) -> zip.add(name, bytes, compress = name != SEALED) } }
  }

  private fun checkFits(entries: Map<String, ByteArray>, limits: Limits) {
    if (entries.size > limits.entries || entries.values.any { it.size > limits.entryBytes } || entries.values.sumOf { it.size.toLong() } > limits.totalBytes) {
      throw ExportFormatException("The backup would be too large to restore")
    }
  }

  /**
   * Reads a backup's manifest and files; [Opened.read] then gives its data. Throws
   * [ExportFormatException].
   */
  fun open(input: InputStream): Opened = open(input, DEFAULT_LIMITS)

  internal fun open(input: InputStream, limits: Limits): Opened {
    val entries = readZip(input, allowSealed = true, limits)
    val manifestBytes = entries[ExportCodec.MANIFEST] ?: throw ExportFormatException("Not a PriceWatch backup")
    val manifest = ExportCodec.decodeManifest(manifestBytes)
    if (manifest.encryption != null && SEALED !in entries) throw ExportFormatException("The backup is damaged")
    return Opened(manifest, manifestBytes, entries, limits)
  }

  /** A backup whose manifest has been read. */
  class Opened internal constructor(
    val manifest: ExportManifest,
    private val manifestBytes: ByteArray,
    private val entries: Map<String, ByteArray>,
    private val limits: Limits,
  ) {
    val needsPassword: Boolean
      get() = manifest.encryption != null

    /**
     * The backup's data. Throws [BackupPasswordException] for a missing or wrong password,
     * [ExportFormatException] for a damaged file. [password] is cleared afterwards. Slow with a
     * password: run it off the main thread.
     */
    fun read(password: CharArray?): ExportFile {
      try {
        val encryption = manifest.encryption ?: return ExportCodec.decodeContents(manifest, entries - ExportCodec.MANIFEST - SEALED)
        if (password == null) throw BackupPasswordException()
        val plain = BackupCrypto.open(entries.getValue(SEALED), password, encryption, associated = manifestBytes)
        return ExportCodec.decodeContents(manifest, readZip(ByteArrayInputStream(plain), allowSealed = false, limits))
      } finally {
        password?.fill('\u0000')
      }
    }
  }

  private fun ZipOutputStream.add(name: String, bytes: ByteArray, compress: Boolean = true) {
    val entry = ZipEntry(name)
    if (!compress) {
      entry.method = ZipEntry.STORED
      entry.size = bytes.size.toLong()
      entry.compressedSize = bytes.size.toLong()
      entry.crc = java.util.zip.CRC32().apply { update(bytes) }.value
    }
    putNextEntry(entry)
    write(bytes)
    closeEntry()
  }

  private fun zipOf(contents: Map<String, ByteArray>): ByteArray =
    ByteArrayOutputStream().also { bytes -> ZipOutputStream(bytes).use { zip -> contents.forEach { (name, data) -> zip.add(name, data) } } }.toByteArray()

  /** The known entries of a zip, by name. Refuses duplicates and oversized files. */
  private fun readZip(input: InputStream, allowSealed: Boolean, limits: Limits): Map<String, ByteArray> {
    val entries = LinkedHashMap<String, ByteArray>()
    var total = 0L
    var count = 0
    try {
      ZipInputStream(input).use { zip ->
        while (true) {
          val entry = zip.nextEntry ?: break
          if (++count > limits.entries) throw ExportFormatException("The backup is damaged: too many files")
          val name = entry.name
          val known = !entry.isDirectory && (DATA_FILE.matches(name) || (allowSealed && name == SEALED))
          if (known && name in entries) throw ExportFormatException("The backup is damaged: $name appears twice")
          // Skipped entries are read through too, within the same limits: skipping one still
          // decompresses it.
          val read = zip.readLimited(limits.entryBytes, keep = known)
          total += read.size
          if (total > limits.totalBytes) throw ExportFormatException("The backup is too large")
          if (known) entries[name] = read.bytes()
        }
      }
    } catch (e: ZipException) {
      throw ExportFormatException("Not a PriceWatch backup", e)
    } catch (e: IllegalArgumentException) {
      // An entry name that is not valid UTF-8.
      throw ExportFormatException("Not a PriceWatch backup", e)
    } catch (e: IOException) {
      throw ExportFormatException("Could not read the backup", e)
    }
    if (count == 0) throw ExportFormatException("Not a PriceWatch backup")
    return entries
  }

  /** What [readLimited] read: its size, and its bytes when they were kept. */
  private class Read(val size: Long, private val out: ByteArrayOutputStream?) {
    fun bytes(): ByteArray = checkNotNull(out).toByteArray()
  }

  private fun InputStream.readLimited(limit: Int, keep: Boolean): Read {
    val out = if (keep) ByteArrayOutputStream() else null
    val buffer = ByteArray(16 * 1024)
    var size = 0L
    while (true) {
      val read = read(buffer)
      if (read < 0) break
      size += read
      if (size > limit) throw ExportFormatException("The backup is too large")
      out?.write(buffer, 0, read)
    }
    return Read(size, out)
  }
}
