package app.pricewatch.data.secret

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts with an AES-256 key that lives in the Android Keystore, in secure hardware where the
 * device has it. The key never leaves the Keystore, so the database alone, for example a copied
 * file, does not reveal the secrets in it.
 *
 * Stored format: `[version: 1 byte][IV: 12 bytes][ciphertext + 16-byte GCM tag]`. The secret's name
 * is authenticated data: changing a single bit, or moving the value to another name, makes it fail
 * to decrypt.
 *
 * The key does not require the user to unlock it with a fingerprint or PIN, because prices are
 * refreshed automatically while nobody is touching the phone.
 */
class KeystoreSecretCipher(private val alias: String = DEFAULT_ALIAS) : SecretCipher {

  override fun encrypt(name: String, plain: String): ByteArray {
    // The Keystore picks a fresh random IV for every encryption.
    val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
    cipher.updateAAD(aad(name))
    val iv = cipher.iv
    check(iv.size == IV_BYTES) { "unexpected IV length ${iv.size}" }
    return byteArrayOf(VERSION) + iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
  }

  override fun decrypt(name: String, blob: ByteArray): String? {
    if (blob.size < 1 + IV_BYTES + TAG_BYTES || blob[0] != VERSION) return null
    // Any other failure, such as a KeyStoreException or ProviderException from a Keystore that is
    // busy or not ready yet, is thrown: the value may decrypt next time.
    val key = existingKey() ?: return null.also { Log.w(TAG, "No Keystore key for secret $name") }
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, blob, 1, IV_BYTES))
      cipher.updateAAD(aad(name))
      String(cipher.doFinal(blob, 1 + IV_BYTES, blob.size - 1 - IV_BYTES), Charsets.UTF_8)
    } catch (e: AEADBadTagException) {
      // Changed, moved to another name, or encrypted with a key that no longer exists.
      Log.w(TAG, "Secret $name does not authenticate", e)
      null
    } catch (e: KeyPermanentlyInvalidatedException) {
      Log.w(TAG, "Key for secret $name was invalidated", e)
      null
    }
  }

  private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

  private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

  @Synchronized
  private fun key(): SecretKey =
    existingKey()
      ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        .apply {
          init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .setKeySize(256)
              .build()
          )
        }
        .generateKey()

  private fun aad(name: String) = "pricewatch.secret:$name".toByteArray(Charsets.UTF_8)

  private companion object {
    const val TAG = "KeystoreSecretCipher"
    const val KEYSTORE = "AndroidKeyStore"
    const val DEFAULT_ALIAS = "pricewatch.secrets.v1"
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val VERSION: Byte = 1
    const val IV_BYTES = 12
    const val TAG_BYTES = 16
  }
}
