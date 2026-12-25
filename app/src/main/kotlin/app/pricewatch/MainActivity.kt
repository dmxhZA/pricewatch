package app.pricewatch

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import app.pricewatch.ui.theme.PriceWatchTheme

/** A FragmentActivity, as the phone's fingerprint and PIN prompt needs. */
class MainActivity : FragmentActivity() {
  private val guard
    get() = (application as PriceWatchApplication).container.portfolioGuard

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    enableEdgeToEdge()
    setContent {
      PriceWatchTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { MainNavigation() }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    guard.onAppShown()
  }

  override fun onStop() {
    super.onStop()
    // Turning the phone is not leaving the app.
    if (!isChangingConfigurations) guard.onAppHidden()
  }
}
