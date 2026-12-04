package app.pricewatch.data.secret

import android.util.Log
import app.pricewatch.data.db.SecretDao
import app.pricewatch.data.db.SecretRow

/** Secrets kept encrypted in the database. Blocking: call at start-up or through the database writer. */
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

  /** The row that stores [value]; it is written with the change it belongs to, in one transaction. */
  fun encrypted(name: String, value: String) = SecretRow(name, cipher.encrypt(name, value))

  companion object {
    const val TWELVE_DATA_API_KEY = "twelvedata_api_key"
    private const val TAG = "SecretStore"
  }
}
