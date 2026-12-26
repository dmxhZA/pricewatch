package app.pricewatch.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortfolioGuardTest {

  private var now = 1_000_000L
  private var mode = PortfolioLock.ON_LEAVE
  private val guard = PortfolioGuard({ mode }, { now })

  @Test
  fun `off never locks, and a new start is locked when on`() {
    mode = PortfolioLock.OFF
    assertFalse(guard.isLocked())
    mode = PortfolioLock.ON_LEAVE
    assertTrue("nothing unlocked yet in this run", guard.isLocked())
  }

  @Test
  fun `when you leave the app it locks at once`() {
    guard.unlock()
    guard.onAppHidden()
    assertTrue(guard.isLocked())
  }

  @Test
  fun `with a minute's grace, a short absence keeps it open and a longer one locks`() {
    mode = PortfolioLock.AFTER_1_MIN
    guard.unlock()
    guard.onAppHidden()
    now += 30_000
    guard.onAppShown()
    assertFalse(guard.isLocked())

    guard.onAppHidden()
    now += 60_000
    guard.onAppShown()
    assertTrue(guard.isLocked())
  }

  @Test
  fun `every time locks on leaving the tab, the others do not`() {
    guard.unlock()
    guard.onPortfolioClosed()
    assertFalse("switching tabs is not leaving the app", guard.isLocked())

    mode = PortfolioLock.EVERY_TIME
    guard.onPortfolioClosed()
    assertTrue(guard.isLocked())
  }

  @Test
  fun `entering the phone PIN, which hides the app, does not lock it again on return`() {
    // The PIN screen is another app: this one is hidden while it shows, and unlocked meanwhile.
    guard.onAppHidden()
    now += 5_000
    guard.unlock()
    now += 100
    guard.onAppShown()
    assertFalse(guard.isLocked())
  }

  @Test
  fun `an unlock just before leaving, in the same millisecond, still lets the grace time run out`() {
    mode = PortfolioLock.AFTER_1_MIN
    guard.unlock()
    guard.onAppHidden() // same clock reading as the unlock
    now += 60_000
    guard.onAppShown()
    assertTrue(guard.isLocked())
  }

  @Test
  fun `each lock is counted, so the screen asks again`() {
    assertEquals(0, guard.locks.value)
    guard.unlock()
    guard.lock()
    guard.lock() // already locked: not counted again
    assertEquals(1, guard.locks.value)
  }
}
