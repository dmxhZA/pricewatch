package app.pricewatch.ui.backup

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pricewatch.data.export.BackupArchive
import app.pricewatch.data.export.BackupPasswordException
import app.pricewatch.data.export.BackupScope
import app.pricewatch.data.export.ExportFormatException
import app.pricewatch.data.export.Exporter
import app.pricewatch.data.export.ImportPlan
import app.pricewatch.data.export.Importer
import app.pricewatch.data.export.RestoreException
import app.pricewatch.data.store.SettingsStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where backups are written and read: documents the user picked with the system file picker. */
interface BackupFiles {
  fun openOutput(uri: Uri): OutputStream

  fun openInput(uri: Uri): InputStream
}

enum class BackupWork { SAVING, OPENING, RESTORING }

sealed interface RestoreStep {
  /** The backup is protected; [wrong] after a password that did not open it. */
  data class NeedsPassword(val wrong: Boolean = false) : RestoreStep

  /** Read and ready to apply, after the user confirms. */
  data class Ready(val plan: ImportPlan) : RestoreStep
}

data class BackupUiState(
  val scope: BackupScope = BackupScope.WATCHLIST,
  val protect: Boolean = false,
  val work: BackupWork? = null,
  val restore: RestoreStep? = null,
  /** A one-off note for a snackbar; cleared by [BackupViewModel.messageShown]. */
  val message: String? = null,
)

class BackupViewModel(
  private val exporter: Exporter,
  private val importer: Importer,
  private val settings: SettingsStore,
  private val files: BackupFiles,
  /** For the zip and the key derivation, which take a moment. */
  private val work: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
  private val state =
    MutableStateFlow(BackupUiState(scope = settings.settings.value.backupScope, protect = settings.settings.value.backupProtected))
  val uiState: StateFlow<BackupUiState> = state.asStateFlow()

  /**
   * The backup about to be saved, as chosen when Save was tapped, kept while the file picker is
   * open: later changes on the screen do not apply to it.
   */
  private var pending: PendingSave? = null

  private class PendingSave(val scope: BackupScope, val protect: Boolean, val password: CharArray?)

  /** Opening, unlocking or restoring; cancelled when the user cancels the restore. */
  private var restoreJob: Job? = null

  /** The backup being restored, once its manifest is read. */
  private var opened: BackupArchive.Opened? = null

  fun setScope(scope: BackupScope) {
    state.update { it.copy(scope = scope) }
    settings.setBackupChoice(scope, state.value.protect)
  }

  fun setProtect(protect: Boolean) {
    state.update { it.copy(protect = protect) }
    settings.setBackupChoice(state.value.scope, protect)
  }

  /** For the backup about to be saved, as chosen when Save was tapped. */
  fun suggestedFileName(): String = exporter.fileName(pending?.scope ?: state.value.scope)

  /**
   * Keeps the current choices and [password] (null for none) for [save], which follows once the
   * user picks where.
   */
  fun prepareSave(password: CharArray?) {
    pending?.password?.fill('\u0000')
    val protect = state.value.protect
    pending = PendingSave(state.value.scope, protect, password.takeIf { protect })
    if (!protect) password?.fill('\u0000')
  }

  /** Writes the backup to [uri]; null when the user closed the file picker. */
  fun save(uri: Uri?) {
    val choice = pending
    pending = null
    if (uri == null) {
      choice?.password?.fill('\u0000')
      return
    }
    if (choice == null || (choice.protect && choice.password == null)) {
      // The screen was recreated while the picker was open and the password is gone, on purpose.
      state.update { it.copy(message = "Enter the password again, then save") }
      return
    }
    val password = choice.password
    state.update { it.copy(work = BackupWork.SAVING) }
    viewModelScope.launch {
      val message =
        try {
          withContext(work) {
            // Built and checked in memory first: the chosen file, perhaps an older backup being
            // replaced, is opened (and emptied) only once there is a complete backup to put in it.
            val bytes = ByteArrayOutputStream().also { BackupArchive.write(it, exporter.snapshot(choice.scope), password) }
            files.openOutput(uri).use { bytes.writeTo(it) }
          }
          when (choice.scope) {
            BackupScope.WATCHLIST -> "Watchlist saved"
            BackupScope.ALL -> "Backup saved"
          }
        } catch (e: ExportFormatException) {
          Log.w(TAG, "Backup refused", e)
          "Could not save the backup: ${e.message}"
        } catch (e: IOException) {
          Log.w(TAG, "Could not save the backup", e)
          "Could not save the backup. Try another place."
        } catch (e: SecurityException) {
          Log.w(TAG, "Could not save the backup", e)
          "Could not save the backup. Try another place."
        } finally {
          password?.fill('\u0000')
        }
      state.update { it.copy(work = null, message = message) }
    }
  }

  /** Reads the backup at [uri]; null when the user closed the file picker. */
  fun open(uri: Uri?) {
    if (uri == null) return
    restoreJob?.cancel()
    opened = null
    state.update { it.copy(work = BackupWork.OPENING, restore = null) }
    restoreJob = viewModelScope.launch {
      try {
        val backup = withContext(work) { files.openInput(uri).use(BackupArchive::open) }
        opened = backup
        if (backup.needsPassword) {
          state.update { it.copy(work = null, restore = RestoreStep.NeedsPassword()) }
        } else {
          val plan = withContext(work) { importer.plan(backup.read(null)) }
          state.update { it.copy(work = null, restore = RestoreStep.Ready(plan)) }
        }
      } catch (e: ExportFormatException) {
        ensureActive()
        fail(e.message ?: "This file can't be restored")
      } catch (e: IOException) {
        Log.w(TAG, "Could not read the backup", e)
        ensureActive()
        fail("Could not read the file")
      } catch (e: SecurityException) {
        Log.w(TAG, "Could not read the backup", e)
        ensureActive()
        fail("Could not read the file")
      }
    }
  }

  /** Opens the protected backup with [password], which is cleared afterwards. */
  fun unlock(password: CharArray) {
    val backup = opened ?: return password.fill('\u0000')
    restoreJob?.cancel()
    state.update { it.copy(work = BackupWork.OPENING) }
    restoreJob = viewModelScope.launch {
      try {
        val plan = withContext(work) { importer.plan(backup.read(password)) }
        state.update { it.copy(work = null, restore = RestoreStep.Ready(plan)) }
      } catch (_: BackupPasswordException) {
        // A failure can arrive after Cancel; it must not bring the restore back.
        ensureActive()
        state.update { it.copy(work = null, restore = RestoreStep.NeedsPassword(wrong = true)) }
      } catch (e: ExportFormatException) {
        ensureActive()
        fail(e.message ?: "This file can't be restored")
      }
    }
    // Cancelled before the password check began, the check never clears it; this does, once the
    // job has ended, so never while the check may still be using it.
    restoreJob?.invokeOnCompletion { password.fill('\u0000') }
  }

  /** Applies the backup the user has seen the preview of; not while saving or opening another. */
  fun restore() {
    if (state.value.work != null) return
    val plan = (state.value.restore as? RestoreStep.Ready)?.plan ?: return
    state.update { it.copy(work = BackupWork.RESTORING) }
    // Not cancelled by Cancel: once confirmed, a restore runs to the end (see Importer.apply).
    viewModelScope.launch {
      val message =
        try {
          val added = importer.apply(plan)
          when (plan.scope) {
            BackupScope.WATCHLIST ->
              when (added) {
                0 -> "Everything in the backup is already on your watchlist"
                1 -> "Added 1 asset to your watchlist"
                else -> "Added $added assets to your watchlist"
              }
            BackupScope.ALL -> "Backup restored"
          }
        } catch (e: RestoreException) {
          Log.w(TAG, "Could not restore the backup", e)
          if (e.partly) "Only part of the backup was restored. Restore it again to finish."
          else "Could not restore the backup. Nothing was changed."
        }
      opened = null
      state.update { it.copy(work = null, restore = null, message = message) }
    }
  }

  /** Closes the restore; an open or unlock still running is dropped. A confirmed restore is not. */
  fun cancelRestore() {
    if (state.value.work == BackupWork.RESTORING) return
    restoreJob?.cancel()
    restoreJob = null
    opened = null
    // Only the restore's own work stops; a save in progress stays busy until it is done.
    state.update { it.copy(work = it.work.takeUnless { work -> work == BackupWork.OPENING }, restore = null) }
  }

  fun messageShown() = state.update { it.copy(message = null) }

  private fun fail(message: String) {
    opened = null
    state.update { it.copy(work = null, restore = null, message = message) }
  }

  override fun onCleared() {
    pending?.password?.fill('\u0000')
  }

  private companion object {
    const val TAG = "Backup"
  }
}
