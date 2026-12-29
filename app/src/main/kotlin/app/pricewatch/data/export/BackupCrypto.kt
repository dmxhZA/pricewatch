package app.pricewatch.data.export

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password protection for backups: AES-256-GCM with a key derived from the password by
 * PBKDF2-HMAC-SHA256. Both are part of Android (from API 26) and of the JVM, so no library is
 * needed. The parameters are stored in the manifest, so the rounds can be raised later and old
 * backups still open.
 */
object BackupCrypto {
  const val CIPHER = "AES-256-GCM"
  const val KDF = "PBKDF2-HMAC-SHA256"

  /** OWASP's recommendation for PBKDF2-HMAC-SHA256; about half a second on a phone. */
  const val ITERATIONS = 600_000

  /** What a reader accepts; more would only make opening a file hang. */
  private val ITERATION_RANGE = 1..10_000_000

  private const val SALT_BYTES = 16
  private const val NONCE_BYTES = 12
  private const val TAG_BITS = 128
  private const val KEY_BITS = 256

  private val random = SecureRandom()

  /** Fresh parameters for one backup: a new salt and nonce every time. */
  fun newParameters(iterations: Int = ITERATIONS): ExportEncryption =
    ExportEncryption(CIPHER, KDF, iterations, encode(randomBytes(SALT_BYTES)), encode(randomBytes(NONCE_BYTES)))

  /** Encrypts [plain]; [associated] (the manifest) is authenticated too, so it cannot be changed. */
  fun seal(plain: ByteArray, password: CharArray, parameters: ExportEncryption, associated: ByteArray): ByteArray =
    try {
      cipher(Cipher.ENCRYPT_MODE, password, parameters, associated).doFinal(plain)
    } catch (e: GeneralSecurityException) {
      // A phone without AES-GCM or PBKDF2-SHA256: reported, not a crash.
      throw ExportFormatException("This phone could not encrypt the backup", e)
    }

  /** Throws [BackupPasswordException] for a wrong password or changed bytes, [ExportFormatException] otherwise. */
  fun open(sealed: ByteArray, password: CharArray, parameters: ExportEncryption, associated: ByteArray): ByteArray =
    try {
      cipher(Cipher.DECRYPT_MODE, password, parameters, associated).doFinal(sealed)
    } catch (e: AEADBadTagException) {
      throw BackupPasswordException(e)
    } catch (e: GeneralSecurityException) {
      throw ExportFormatException("The backup is damaged", e)
    }

  private fun cipher(mode: Int, password: CharArray, parameters: ExportEncryption, associated: ByteArray): Cipher {
    if (parameters.cipher != CIPHER || parameters.kdf != KDF) {
      throw ExportFormatException("The backup is protected in a way this version of PriceWatch does not know; update the app")
    }
    if (parameters.iterations !in ITERATION_RANGE) throw ExportFormatException("The backup is damaged")
    val salt = decode(parameters.salt)
    val nonce = decode(parameters.nonce)
    if (salt.size < SALT_BYTES || nonce.size != NONCE_BYTES) throw ExportFormatException("The backup is damaged")
    val key = deriveKey(password, salt, parameters.iterations)
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
      init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
      updateAAD(associated)
      key.fill(0)
    }
  }

  private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
    val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
      spec.clearPassword()
    }
  }

  private fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

  private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

  private fun decode(text: String): ByteArray =
    try {
      Base64.getDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
      throw ExportFormatException("The backup is damaged", e)
    }
}
