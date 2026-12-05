package app.pricewatch.data.store

import android.database.SQLException
import app.pricewatch.data.db.CompletedImportRow
import app.pricewatch.data.db.ImportDao
import app.pricewatch.data.db.PriceDatabase
import app.pricewatch.data.secret.SecretStore

/**
 * The Twelve Data API key, encrypted in the database, and the key that version 1.1 kept in the
 * clear in `settings.json`.
 *
 * The 1.1 key is "settled" once it no longer needs moving: it was imported, or the user entered or
 * cleared a key since. Settling is recorded in the same transaction as the key it concerns, so the
 * 1.1 key can never be imported over a key the user chose, even if removing it from the file failed.
 *
 * Blocking: call at start-up or through the database writer.
 */
class ApiKeyStore(
  private val db: PriceDatabase,
  private val secrets: SecretStore,
  private val imports: ImportDao = db.imports(),
) {

  /** The stored key, or null if there is none or it cannot be read right now. */
  fun get(): String? = secrets.get(NAME)

  /**
   * Whether the 1.1 key is known to still need moving, so it may be used meanwhile. False when it
   * is settled, and also when the database cannot say: the user may have replaced or cleared it
   * since, and their choice must win.
   */
  fun legacyPending(): Boolean =
    try {
      !imports.isDone(LEGACY)
    } catch (_: SQLException) {
      false
    }

  /**
   * Moves the 1.1 key into the database, unless that is settled already. A key already stored is
   * kept. Throws if it cannot be saved, or if the database cannot say whether it is settled; it is
   * then retried at the next start.
   */
  fun importLegacy(key: String?) {
    if (imports.isDone(LEGACY)) return
    // Encrypted before the transaction: a Keystore failure leaves everything as it was.
    val row = key?.trim()?.takeIf { it.isNotEmpty() }?.let { secrets.encrypted(NAME, it) }
    db.runInTransaction {
      // Checked again in the transaction, so the decision and the write go together.
      if (imports.isDone(LEGACY)) return@runInTransaction
      if (row != null && db.secrets().get(NAME) == null) db.secrets().put(row)
      imports.markDone(CompletedImportRow(LEGACY))
    }
  }

  /**
   * Stores the user's key, or deletes it when blank, and settles the 1.1 key. Throws if it cannot
   * be saved, leaving everything as it was.
   */
  fun set(value: String) {
    val row = value.takeIf { it.isNotBlank() }?.let { secrets.encrypted(NAME, it) }
    db.runInTransaction {
      if (row != null) db.secrets().put(row) else db.secrets().delete(NAME)
      imports.markDone(CompletedImportRow(LEGACY))
    }
  }

  private companion object {
    const val NAME = SecretStore.TWELVE_DATA_API_KEY

    /** Same record name as before this class existed, so an import already done stays done. */
    const val LEGACY = "1.1/settings.json:twelveDataApiKey"
  }
}
