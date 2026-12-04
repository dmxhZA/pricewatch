package app.pricewatch.data.secret

/**
 * Encrypts small secrets, such as API keys, before they are stored. [name] identifies the secret
 * and is bound into the result, so a value cannot be moved to another secret's row and still
 * decrypt.
 */
interface SecretCipher {
  fun encrypt(name: String, plain: String): ByteArray

  /**
   * The secret, or null if [blob] can never be decrypted: damaged, tampered with, or its key is
   * gone for good. Throws if decryption failed for a reason that may pass, such as the Keystore
   * being temporarily unavailable; the stored value must then be kept.
   */
  fun decrypt(name: String, blob: ByteArray): String?
}
