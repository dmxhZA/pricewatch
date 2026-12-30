package app.pricewatch.data.store

import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class JsonStoreTest {
  @get:Rule val folder = TemporaryFolder()

  @Serializable data class Prefs(val lock: String = "ON", val other: Int = 0)

  @Test
  fun `a failed checked save is undone before a background write queued meanwhile runs`() = runTest {
    val file = File(folder.root, "prefs.json")
    // A folder where the file belongs: the checked save cannot write.
    File(file, "in-the-way").apply { parentFile.mkdirs() }.writeText("x")
    val store = JsonStore(file, Prefs.serializer(), Prefs(), backgroundScope, StandardTestDispatcher(testScheduler))

    val save =
      async {
        runCatching {
          store.save(
            rollback = { prefs ->
              // Storage works again from here on, before the queued write gets its turn.
              file.deleteRecursively()
              prefs.copy(lock = "ON")
            }
          ) { prefs ->
            // Another change comes in while the checked save holds the file: its write is queued.
            store.update { it.copy(other = 7) }
            prefs.copy(lock = "OFF")
          }
        }
      }
    runCurrent()
    assertTrue("the failed save is reported", save.await().exceptionOrNull() is IOException)
    runCurrent()

    val written = file.readText()
    assertTrue(written, written.contains("\"other\": 7"))
    assertFalse("the failed change never reaches the disk: $written", written.contains("OFF"))
    assertEquals(Prefs(lock = "ON", other = 7), store.value.value)
  }

  @Test
  fun `a background write taken over by a failed checked save still happens`() = runTest {
    val file = File(folder.root, "prefs.json")
    // Background writes wait a moment, so a burst of changes is written once.
    val store = JsonStore(file, Prefs.serializer(), Prefs(), backgroundScope, StandardTestDispatcher(testScheduler), writeDelayMillis = 500)
    // Another setting changed: its write is waiting.
    store.update { it.copy(other = 5) }
    // The checked save takes it over, then cannot write.
    File(file, "in-the-way").apply { parentFile.mkdirs() }.writeText("x")

    val save =
      async {
        runCatching {
          store.save(
            rollback = { prefs ->
              file.deleteRecursively() // storage works again
              prefs.copy(lock = "ON")
            }
          ) { it.copy(lock = "OFF") }
        }
      }
    runCurrent()
    assertTrue(save.await().exceptionOrNull() is IOException)
    // Past the background write's delay; it runs in the background scope.
    advanceTimeBy(1_000)
    runCurrent()

    val written = file.readText()
    assertTrue("the other change is on disk: $written", written.contains("\"other\": 5"))
    assertFalse(written, written.contains("OFF"))
  }

  @Test
  fun `with a lock, the change is committed before anyone else holding that lock looks`() = runTest {
    val file = File(folder.root, "prefs.json")
    val store = JsonStore(file, Prefs.serializer(), Prefs(), backgroundScope, StandardTestDispatcher(testScheduler))
    val lock = Any()
    var seen: Prefs? = null
    val looker = Thread { synchronized(lock) { seen = store.value.value } }

    val save =
      async {
        store.save(lock = lock) { prefs ->
          // Someone else wants the lock while the change is being made: they must see it done.
          looker.start()
          Thread.sleep(100)
          prefs.copy(other = 9)
        }
      }
    runCurrent()
    save.await()
    looker.join(5_000)

    assertEquals(9, seen?.other)
  }
}
