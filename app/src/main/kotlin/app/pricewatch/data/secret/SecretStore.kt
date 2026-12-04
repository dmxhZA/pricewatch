package app.pricewatch.data.secret

import android.util.Log
import app.pricewatch.data.db.SecretDao
import app.pricewatch.data.db.SecretRow

/** Secrets kept encrypted in the database. Blocking: call [put] through the database writer. */
class SecretStore(private val dao: SecretDao, private val cipher: SecretCipher) {

  /**
   * The secret, or null if there is none or it cannot be read right now.
   *
   * A stored value that can never decrypt (for example because the Keystore key was lost) is
   * deleted, so the user is simply asked for it again. A failure that may pass, or a database that
   * cannot be read, keeps the stored value for the next start.
   */
  fun get(name: String): String? =
    try {
      val row = dao.get(name)
      if (row == null) null
      else
        cipher.decrypt(name, row.value)
          ?: run {
            dao.delete(name)
            null
          }
    } catch (e: Exception) {
      Log.w(TAG, "Could not read secret $name; keeping it", e)
      null
    }

  /** Stores [value], or deletes the secret when it is blank. Throws if it cannot be saved. */
  fun put(name: String, value: String) {
    if (value.isBlank()) dao.delete(name) else dao.put(encrypted(name, value))
  }

  /** The row that stores [value], for writing together with other changes in one transaction. */
  fun encrypted(name: String, value: String) = SecretRow(name, cipher.encrypt(name, value))

  companion object {
    const val TWELVE_DATA_API_KEY = "twelvedata_api_key"
    private const val TAG = "SecretStore"
  }
}
