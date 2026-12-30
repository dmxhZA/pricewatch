package app.pricewatch.data.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** When the Portfolio tab asks for the phone's lock (fingerprint, face or PIN) again. */
enum class PortfolioLock(
  val label: String,
  /** How long the app may be away before Portfolio locks; null when leaving does not decide it. */
  val graceMillis: Long?,
) {
  OFF("Off", null),
  ON_LEAVE("When you leave the app", 0),
  AFTER_1_MIN("1 minute after you leave the app", 60_000),
  AFTER_5_MIN("5 minutes after you leave the app", 5 * 60_000),
  /** Also when switching to Watchlist and back. */
  EVERY_TIME("Every time you open Portfolio", 0);

  val enabled: Boolean
    get() = this != OFF
}

/**
 * Whether Portfolio is unlocked right now. Kept in memory only: a new start of the app is locked.
 * It is a lock on the screen, not on the data: the background update keeps recording the balance.
 */
class PortfolioGuard(
  private val mode: () -> PortfolioLock,
  /**
   * Time that only moves forward and counts sleep (`SystemClock.elapsedRealtime`), not the wall
   * clock: setting the phone's time back must not shorten the grace time.
   */
  private val clock: () -> Long,
) {
  private val _unlocked = MutableStateFlow(false)

  /** True once unlocked, until the next lock. Only meaningful while the lock is [PortfolioLock.enabled]. */
  val unlocked: StateFlow<Boolean> = _unlocked.asStateFlow()

  private val _locks = MutableStateFlow(0)

  /** Goes up each time Portfolio locks, so the screen knows to ask again. */
  val locks: StateFlow<Int> = _locks.asStateFlow()

  /** When the app last went out of sight; null while it is in sight. */
  private var hiddenAtMillis: Long? = null

  /** Unlocked since the app last went out of sight (the phone's PIN screen hides the app). */
  private var unlockedWhileHidden = false

  fun isLocked(): Boolean = mode().enabled && !_unlocked.value

  /** After the phone's lock was entered. */
  fun unlock() {
    if (hiddenAtMillis != null) unlockedWhileHidden = true
    _unlocked.value = true
  }

  fun lock() {
    if (_unlocked.value) _locks.update { it + 1 }
    _unlocked.value = false
  }

  /** The app went out of sight: home, another app, or the screen turned off. */
  fun onAppHidden() {
    hiddenAtMillis = clock()
    unlockedWhileHidden = false
    if (mode().graceMillis == 0L) lock()
  }

  /** The app is in sight again: lock if it was away longer than the chosen time. */
  fun onAppShown() {
    val hiddenAt = hiddenAtMillis ?: return
    hiddenAtMillis = null
    val grace = mode().graceMillis ?: return
    // Unlocked while away: the phone's PIN screen is another app, so entering it hides this one.
    if (unlockedWhileHidden) return
    if (clock() - hiddenAt >= grace) lock()
  }

  /** The Portfolio tab closed (another tab, or a screen opened over it). */
  fun onPortfolioClosed() {
    if (mode() == PortfolioLock.EVERY_TIME) lock()
  }
}
