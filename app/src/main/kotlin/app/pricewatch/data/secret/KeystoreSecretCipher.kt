package app.pricewatch.data.secret

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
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
    return try {
      val key = existingKey() ?: return null
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, blob, 1, IV_BYTES))
      cipher.updateAAD(aad(name))
      String(cipher.doFinal(blob, 1 + IV_BYTES, blob.size - 1 - IV_BYTES), Charsets.UTF_8)
    } catch (e: GeneralSecurityException) {
      Log.w(TAG, "Could not decrypt secret $name", e)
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
