package app.pricewatch.ui.lock

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

enum class UnlockResult {
  UNLOCKED,
  /** The user closed the prompt, or it was interrupted. */
  CANCELLED,
  /** The phone has no screen lock (PIN, pattern or password), so there is nothing to ask for. */
  UNAVAILABLE,
}

/** Asks for the phone's own lock. An interface, so tests can answer without a real prompt. */
interface Unlocker {
  /**
   * Whether the phone has a screen lock (PIN, pattern or password; a fingerprint or face needs one
   * too). Only then is there something to ask for; a prompt that fails for any other reason is
   * a refusal, never a way around the lock.
   */
  fun isAvailable(context: Context): Boolean

  fun unlock(activity: FragmentActivity, title: String, subtitle: String, onResult: (UnlockResult) -> Unit)
}

/**
 * Android's standard prompt: fingerprint or face, or the phone's PIN, pattern or password. This is
 * a lock on the screen, not a key for encryption, so face unlock counts too (class 2, "weak"); with
 * the device credential allowed, it works on every Android version the app supports.
 */
class BiometricUnlocker : Unlocker {
  private val authenticators = BIOMETRIC_WEAK or DEVICE_CREDENTIAL

  // Not BiometricManager.canAuthenticate: it also fails when the fingerprint service has a hiccup,
  // which must not read as "no screen lock".
  override fun isAvailable(context: Context): Boolean = hasScreenLock(context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure)

  override fun unlock(activity: FragmentActivity, title: String, subtitle: String, onResult: (UnlockResult) -> Unit) {
    if (!isAvailable(activity)) return onResult(UnlockResult.UNAVAILABLE)
    val prompt =
      BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
          override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onResult(UnlockResult.UNLOCKED)

          // Closed, cancelled, too many tries: the user can try again from the screen.
          override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onResult(UnlockResult.CANCELLED)

          // A finger not recognised: the prompt stays open for another try.
          override fun onAuthenticationFailed() {}
        },
      )
    prompt.authenticate(
      BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(subtitle).setAllowedAuthenticators(authenticators).build()
    )
  }
}

/**
 * Whether there is a screen lock to ask for, from `KeyguardManager.isDeviceSecure`. Only a clear
 * "no" counts as none: without an answer (the service could not be reached) a lock may well exist,
 * so the prompt is tried, and if it fails that is a refusal, never a way around the lock.
 */
internal fun hasScreenLock(isDeviceSecure: Boolean?): Boolean = isDeviceSecure != false

/** The activity of type [A] behind a Compose context, if there is one. */
inline fun <reified A : Activity> Context.findActivity(): A? {
  var context: Context? = this
  while (context != null) {
    if (context is A) return context
    context = (context as? ContextWrapper)?.baseContext
  }
  return null
}
