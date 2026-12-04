package app.pricewatch.data.secret

import app.pricewatch.data.db.SecretDao
import app.pricewatch.data.db.SecretRow

/** Secrets kept encrypted in the database. Blocking: call [put] through the database writer. */
class SecretStore(private val dao: SecretDao, private val cipher: SecretCipher) {

  /**
   * The secret, or null if there is none. A stored value that no longer decrypts (for example
   * because the Keystore key was lost) is deleted, so the user is simply asked for it again.
   */
  fun get(name: String): String? {
    val row = dao.get(name) ?: return null
    return cipher.decrypt(name, row.value) ?: run {
      dao.delete(name)
      null
    }
  }

  /** Stores [value], or deletes the secret when it is blank. */
  fun put(name: String, value: String) {
    if (value.isBlank()) dao.delete(name) else dao.put(SecretRow(name, cipher.encrypt(name, value)))
  }

  companion object {
    const val TWELVE_DATA_API_KEY = "twelvedata_api_key"
  }
}
