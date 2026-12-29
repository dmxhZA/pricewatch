package app.pricewatch.ui.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnlockBrokerTest {
  private val broker = UnlockBroker()

  @Test
  fun `a request in progress is not asked again, unless the user asks`() {
    assertTrue(broker.begin("save#1"))
    assertFalse("the phone turned: same request, no second prompt", broker.begin("save#1"))
    assertTrue("from the Unlock button", broker.begin("save#1", again = true))
    assertTrue(broker.begin("restore#1"))
  }

  @Test
  fun `an answered request is not asked again on its own, only from the button`() {
    broker.begin("portfolio#1")
    broker.deliver("portfolio#1", UnlockResult.CANCELLED)
    assertFalse("after Cancel, turning the phone opens nothing", broker.begin("portfolio#1"))
    assertTrue(broker.begin("portfolio#1", again = true))
    assertTrue("the next lock is a new request", broker.begin("portfolio#2"))
  }

  @Test
  fun `an outcome waits for its screen and is taken once`() {
    broker.begin("save#1")
    broker.deliver("save#1", UnlockResult.UNLOCKED)
    assertFalse(broker.isAsking("save#1"))
    assertNull("another request's outcome", broker.take("save#2"))
    assertEquals(UnlockResult.UNLOCKED, broker.take("save#1"))
    assertNull(broker.take("save#1"))
  }

  @Test
  fun `only a clear no from the phone means there is no screen lock`() {
    assertFalse(hasScreenLock(isDeviceSecure = false))
    assertTrue(hasScreenLock(isDeviceSecure = true))
    assertTrue("the lock service could not be reached: a lock may exist, so the prompt is tried", hasScreenLock(isDeviceSecure = null))
  }
}
