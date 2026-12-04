package app.pricewatch.testing

import androidx.test.core.app.ApplicationProvider
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.secret.SecretCipher
import java.io.File
import java.security.ProviderException

/** Opens (or reopens, to simulate a restart) the app's database file in [dir]. Needs Robolectric. */
fun openDatabase(dir: File): PriceDatabase =
  PriceDatabase.open(ApplicationProvider.getApplicationContext(), File(dir, PriceDatabase.FILE_NAME))

/**
 * Stands in for the Android Keystore, which Robolectric does not have. Not real encryption, but it
 * keeps the plain text out of the stored bytes and, like AES-GCM, rejects values that were changed
 * or moved to another name.
 */
class FakeCipher : SecretCipher {
  /** While true, every call fails the way a Keystore that is temporarily unavailable does. */
  var unavailable = false

  override fun encrypt(name: String, plain: String): ByteArray {
    if (unavailable) throw ProviderException("Keystore unavailable")
    return "$name|$plain".toByteArray().map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
  }

  override fun decrypt(name: String, blob: ByteArray): String? {
    if (unavailable) throw ProviderException("Keystore unavailable")
    val text = String(blob.map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
    return if (text.startsWith("$name|")) text.removePrefix("$name|") else null
  }
}
