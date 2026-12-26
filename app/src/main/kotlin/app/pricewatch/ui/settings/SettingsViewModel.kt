package app.pricewatch.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pricewatch.data.model.DataException
import app.pricewatch.data.model.ErrorKind
import app.pricewatch.data.news.NewsSource
import app.pricewatch.data.source.ApiUsage
import app.pricewatch.data.source.TwelveDataSource
import app.pricewatch.data.store.Settings
import app.pricewatch.data.security.PortfolioLock
import java.io.IOException
import app.pricewatch.data.store.SettingsStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable

/** Outcome of asking Twelve Data whether the entered key works. */
sealed interface KeyCheck {
  data object NotChecked : KeyCheck

  data object Checking : KeyCheck

  data class Valid(val usage: ApiUsage) : KeyCheck

  data class Failed(val kind: ErrorKind) : KeyCheck
}

data class SettingsUiState(val settings: Settings = Settings(), val keyCheck: KeyCheck = KeyCheck.NotChecked)

class SettingsViewModel(private val store: SettingsStore, private val twelveData: TwelveDataSource) : ViewModel() {

  private val keyCheck = MutableStateFlow<KeyCheck>(KeyCheck.NotChecked)
  private var checkJob: Job? = null

  val uiState: StateFlow<SettingsUiState> =
    combine(store.settings, keyCheck, ::SettingsUiState)
      .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState(store.settings.value))

  fun setApiKey(key: String) {
    store.setTwelveDataApiKey(key)
    // A result for the previous key says nothing about this one.
    checkJob?.cancel()
    keyCheck.value = KeyCheck.NotChecked
  }

  fun setAutoRefreshSeconds(seconds: Int) = store.setAutoRefreshSeconds(seconds)

  fun setNewsSource(source: NewsSource) = store.setNewsSource(source)

  fun setBalanceCurrency(currency: String) = store.setBalanceCurrency(currency)

  fun setBalanceUpdateHours(hours: Int) = store.setBalanceUpdateHours(hours)

  fun setBalanceParallelism(requests: Int) = store.setBalanceParallelism(requests)

  /**
   * Only after the phone's lock was entered; see SettingsRoute. Saved before it counts: a lock that
   * only looked on, and was off again after a restart, would be worse than an error.
   */
  fun setPortfolioLock(lock: PortfolioLock) {
    viewModelScope.launch {
      // Leaving Settings mid-save must not leave a lock that shows but was never written.
      withContext(NonCancellable) {
        try {
          store.setPortfolioLock(lock)
        } catch (_: IOException) {
          _portfolioLockNote.value = "Couldn't save the setting, so it stays as it was. Try again."
        }
      }
    }
  }

  private val _portfolioLockNote = MutableStateFlow<String?>(null)

  /** A note under the lock setting: why a choice was not taken. */
  val portfolioLockNote: StateFlow<String?> = _portfolioLockNote.asStateFlow()

  fun showPortfolioLockNote(note: String?) {
    _portfolioLockNote.value = note
  }

  fun checkKey() {
    checkJob?.cancel()
    checkJob =
      viewModelScope.launch {
        keyCheck.value = KeyCheck.Checking
        keyCheck.value =
          try {
            KeyCheck.Valid(twelveData.usage())
          } catch (e: DataException) {
            KeyCheck.Failed(e.kind)
          }
      }
  }
}
