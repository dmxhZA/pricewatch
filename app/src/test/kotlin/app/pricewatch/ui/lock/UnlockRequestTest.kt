package app.pricewatch.ui.lock

import app.pricewatch.data.security.PortfolioGuard
import app.pricewatch.data.security.PortfolioLock
import app.pricewatch.testing.FakeUnlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnlockRequestTest {
  private val guard = PortfolioGuard({ PortfolioLock.ON_LEAVE }, { 0L })
  private val broker = UnlockBroker()

  @Test
  fun `with nowhere to show the prompt, the answer is a refusal`() {
    val unlocker = FakeUnlocker()
    UnlockRequest(activity = null, unlocker, guard, broker, available = true).ask("save#1")

    assertEquals(UnlockResult.CANCELLED, broker.take("save#1"))
    assertEquals(0, unlocker.asked)
    assertTrue(guard.isLocked())
  }
}
