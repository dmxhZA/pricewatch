package app.pricewatch.ui.lock

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import app.pricewatch.data.security.PortfolioGuard
import app.pricewatch.ui.common.appContainer
import app.pricewatch.ui.theme.PriceWatchTheme

/**
 * Asks for the phone's lock from a screen. Outcomes come back through [UnlockOutcome] under the same
 * purpose, never to a callback: the screen that asked may be rebuilt (the phone turned) before the
 * answer. [available] is checked again whenever the app resumes.
 */
class UnlockRequest internal constructor(
  private val activity: FragmentActivity?,
  private val unlocker: Unlocker,
  private val guard: PortfolioGuard,
  private val broker: UnlockBroker,
  val available: Boolean,
) {
  /**
   * Opens the prompt for [purpose], unless it is already open (after the phone turned). With
   * [again], opens it anyway: the user asked from a button.
   */
  fun ask(purpose: String, title: String = UNLOCK_TITLE, subtitle: String = UNLOCK_SUBTITLE, again: Boolean = false) {
    if (!broker.begin(purpose, again)) return
    // Nowhere to show the prompt: a refusal, never a way around the lock.
    val activity = activity ?: return broker.deliver(purpose, UnlockResult.CANCELLED)
    // Portfolio locks counted when the prompt opened: an answer only opens the lock it was asked for.
    val lockAtAsk = guard.locks.value
    unlocker.unlock(activity, title, subtitle) { result ->
      // Whoever asked, the person is now known: Portfolio opens too. Done here, once, so no screen
      // can forget it. This may run while the phone's PIN screen still hides the app; that is no
      // new lock, as Portfolio is locked already while the prompt shows. An answer that comes
      // after Portfolio locked again does not open it: the new lock asks for its own.
      if (result == UnlockResult.UNLOCKED && guard.locks.value == lockAtAsk) guard.unlock()
      broker.deliver(purpose, result)
    }
  }
}

@Composable
fun rememberUnlockRequest(): UnlockRequest {
  val context = LocalContext.current
  val container = appContainer()
  val unlocker = container.unlocker
  // The screen lock can be set up or removed while the app is away.
  var available by remember { mutableStateOf(unlocker.isAvailable(context)) }
  LifecycleResumeEffect(unlocker) {
    available = unlocker.isAvailable(context)
    onPauseOrDispose {}
  }
  return remember(context, unlocker, available) {
    UnlockRequest(context.findActivity<FragmentActivity>(), unlocker, container.portfolioGuard, container.unlockBroker, available)
  }
}

/** Runs [onResult] with the outcome of the request named [purpose], when it arrives, on the current screen. */
@Composable
fun UnlockOutcome(purpose: String, onResult: (UnlockResult) -> Unit) {
  val broker = appContainer().unlockBroker
  val outcomes by broker.outcomes.collectAsState()
  val current by rememberUpdatedState(onResult)
  LaunchedEffect(outcomes, purpose) { broker.take(purpose)?.let { current(it) } }
}

/**
 * A name for this screen's requests that survives the phone turning but not leaving the screen, so
 * an outcome for an earlier visit is never taken for a new request.
 */
@Composable
fun rememberRequestName(what: String): String {
  val id = rememberSaveable { java.util.UUID.randomUUID().toString() }
  return "$what#$id"
}

/** The Portfolio tab's own requests, one per lock; see PortfolioGate. */
private const val PORTFOLIO = "portfolio"

const val UNLOCK_TITLE = "Unlock Portfolio"
const val UNLOCK_SUBTITLE = "Your holdings are protected with your phone's lock"

/**
 * Shows [content] only while Portfolio is unlocked, when the lock is on. Asks for the phone's lock
 * on its own each time Portfolio locks, once the app is in front; after Cancel, a button asks again.
 * While the lock is on, the window is kept out of screenshots and the recent-apps preview.
 */
@Composable
fun PortfolioGate(contentWindowInsets: WindowInsets, content: @Composable () -> Unit) {
  val container = appContainer()
  val settings by container.settingsStore.settings.collectAsStateWithLifecycle()
  if (!settings.portfolioLock.enabled) {
    content()
  } else {
    val guard = container.portfolioGuard
    SecureWindow()
    val activity = LocalContext.current.findActivity<Activity>()
    // Turning the phone rebuilds the screen: that is not closing Portfolio.
    DisposableEffect(guard) { onDispose { if (activity?.isChangingConfigurations != true) guard.onPortfolioClosed() } }
    val unlocked by guard.unlocked.collectAsState()
    if (unlocked) {
      content()
    } else {
      val unlock = rememberUnlockRequest()
      val locks by guard.locks.collectAsState()
      // One name per lock: an answer given before Portfolio locked again (say a second prompt from a
      // quick tap) can never open it afterwards. The guard is unlocked by the request itself.
      val request = "$PORTFOLIO#$locks"
      UnlockOutcome(request) {}
      val lifecycle = LocalLifecycleOwner.current.lifecycle
      // Only once the app is in front: a prompt cannot open behind the lock screen or another app.
      // Asked once per lock; after Cancel only the button asks again, also after the phone turns.
      LaunchedEffect(request, unlock.available) { if (unlock.available) lifecycle.withResumed { unlock.ask(request) } }
      val context = LocalContext.current
      LockedScreen(
        unlock.available,
        onUnlock = { unlock.ask(request, again = true) },
        onOpenPhoneSettings = { context.openSecuritySettings() },
        Modifier.windowInsetsPadding(contentWindowInsets),
      )
    }
  }
}

@Composable
fun LockedScreen(available: Boolean, onUnlock: () -> Unit, onOpenPhoneSettings: () -> Unit, modifier: Modifier = Modifier) {
  Column(
    modifier.fillMaxSize().padding(32.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
    Text("Portfolio is locked", style = MaterialTheme.typography.titleLarge)
    if (available) {
      Text(
        "Use your fingerprint, face or phone PIN to see your holdings.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      Button(onClick = onUnlock) { Text("Unlock") }
    } else {
      Text(
        "Your phone has no screen lock to unlock with. Set a PIN, pattern, password or fingerprint in the phone's settings, or turn the lock off under Settings → Portfolio.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      OutlinedButton(onClick = onOpenPhoneSettings) { Text("Open phone settings") }
    }
  }
}

/** Keeps the window out of screenshots and the recent-apps preview while it is shown. */
@Composable
fun SecureWindow() {
  val activity = LocalContext.current.findActivity<Activity>() ?: return
  DisposableEffect(activity) {
    activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
  }
}


private fun Context.openSecuritySettings() {
  try {
    startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (_: ActivityNotFoundException) {
    // No such settings screen on this phone; the text says where to go.
  }
}

@Preview(showBackground = true)
@Composable
private fun LockedPreview() {
  PriceWatchTheme { LockedScreen(available = true, onUnlock = {}, onOpenPhoneSettings = {}) }
}

@Preview(showBackground = true)
@Composable
private fun NoScreenLockPreview() {
  PriceWatchTheme { LockedScreen(available = false, onUnlock = {}, onOpenPhoneSettings = {}) }
}
