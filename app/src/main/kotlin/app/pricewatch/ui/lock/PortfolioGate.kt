package app.pricewatch.ui.lock

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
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

/** Asks for the phone's lock from a screen. [available] is checked again whenever the app resumes. */
class UnlockRequest internal constructor(private val activity: FragmentActivity?, private val unlocker: Unlocker, val available: Boolean) {
  fun request(title: String, subtitle: String, onResult: (UnlockResult) -> Unit) {
    val activity = activity ?: return onResult(UnlockResult.UNAVAILABLE)
    unlocker.unlock(activity, title, subtitle, onResult)
  }
}

@Composable
fun rememberUnlockRequest(): UnlockRequest {
  val context = LocalContext.current
  val unlocker = appContainer().unlocker
  // The screen lock can be set up or removed while the app is away.
  var available by remember { mutableStateOf(unlocker.isAvailable(context)) }
  LifecycleResumeEffect(unlocker) {
    available = unlocker.isAvailable(context)
    onPauseOrDispose {}
  }
  return remember(context, unlocker, available) { UnlockRequest(context.fragmentActivity(), unlocker, available) }
}

/**
 * Runs [action] once Portfolio is unlocked: at once if it is, or not locked at all; otherwise after
 * the phone's lock. A phone with no lock to ask for cannot keep anyone out, so [action] runs then
 * too, as turning the lock off would allow anyway. [onDenied] runs when the user closes the prompt.
 */
fun UnlockRequest.whenUnlocked(guard: PortfolioGuard, action: () -> Unit, onDenied: () -> Unit = {}) {
  if (!guard.isLocked()) return action()
  request(UNLOCK_TITLE, UNLOCK_SUBTITLE) { result ->
    when (result) {
      UnlockResult.UNLOCKED -> {
        guard.unlock()
        action()
      }
      UnlockResult.UNAVAILABLE -> action()
      UnlockResult.CANCELLED -> onDenied()
    }
  }
}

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
    DisposableEffect(guard) { onDispose { guard.onPortfolioClosed() } }
    val unlocked by guard.unlocked.collectAsState()
    if (unlocked) {
      content()
    } else {
      val unlock = rememberUnlockRequest()
      val locks by guard.locks.collectAsState()
      var asking by remember { mutableStateOf(false) }
      val ask = {
        if (!asking) {
          asking = true
          unlock.request(UNLOCK_TITLE, UNLOCK_SUBTITLE) { result ->
            asking = false
            if (result == UnlockResult.UNLOCKED) guard.unlock()
          }
        }
      }
      val lifecycle = LocalLifecycleOwner.current.lifecycle
      // Only once the app is in front: a prompt cannot open behind the lock screen or another app.
      LaunchedEffect(locks, unlock.available) { if (unlock.available) lifecycle.withResumed { ask() } }
      val context = LocalContext.current
      LockedScreen(unlock.available, onUnlock = ask, onOpenPhoneSettings = { context.openSecuritySettings() }, Modifier.windowInsetsPadding(contentWindowInsets))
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
  val activity = LocalContext.current.activity() ?: return
  DisposableEffect(activity) {
    activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
  }
}

private tailrec fun Context.activity(): Activity? =
  when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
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
