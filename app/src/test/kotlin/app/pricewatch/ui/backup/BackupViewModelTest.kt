package app.pricewatch.ui.backup

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import app.pricewatch.AppContainer
import app.pricewatch.data.export.BackupScope
import app.pricewatch.data.source.HttpResponse
import app.pricewatch.testing.Assets
import app.pricewatch.testing.FakeCipher
import app.pricewatch.testing.FakeHttp
import app.pricewatch.data.db.BalanceDayRow
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The screen's steps: save a protected backup to a file, then open, unlock and restore it elsewhere. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class BackupViewModelTest {

  @get:Rule val folder = TemporaryFolder()

  private val dispatcher = UnconfinedTestDispatcher()

  @Before fun setUp() = Dispatchers.setMain(dispatcher)

  @After fun tearDown() = Dispatchers.resetMain()

  /** Documents are plain files here, named by their URI's last segment. */
  private inner class Files : BackupFiles {
    val dir: File = folder.newFolder()

    override fun openOutput(uri: Uri) = File(dir, uri.lastPathSegment!!).outputStream()

    override fun openInput(uri: Uri) = File(dir, uri.lastPathSegment!!).inputStream()
  }

  private fun phone() =
    AppContainer(ApplicationProvider.getApplicationContext(), folder.newFolder(), http = FakeHttp { HttpResponse(503, "") }, cipher = FakeCipher())

  private fun viewModel(phone: AppContainer, files: Files) =
    BackupViewModel(phone.exporter, phone.importer, phone.settingsStore, files, work = dispatcher)

  @Test
  fun `a protected watchlist backup goes from one phone to another`() {
    val files = Files()
    val uri = Uri.parse("content://documents/backup.zip")
    val old = phone().apply { watchlistStore.add(Assets.bitcoin) }
    val saving = viewModel(old, files)
    saving.setScope(BackupScope.WATCHLIST)
    saving.setProtect(true)
    assertTrue(saving.suggestedFileName().matches(Regex("pricewatch-watchlist-\\d{4}-\\d{2}-\\d{2}\\.zip")))

    saving.prepareSave("a long passphrase".toCharArray())
    saving.save(uri)
    assertEquals("Watchlist saved", saving.uiState.value.message)
    // The choice is offered again next time.
    assertEquals(true, old.settingsStore.settings.value.backupProtected)

    val new = phone()
    val restoring = viewModel(new, files)
    restoring.open(uri)
    assertEquals(RestoreStep.NeedsPassword(), restoring.uiState.value.restore)
    restoring.unlock("guess".toCharArray())
    assertEquals(RestoreStep.NeedsPassword(wrong = true), restoring.uiState.value.restore)
    restoring.unlock("a long passphrase".toCharArray())
    val ready = restoring.uiState.value.restore as RestoreStep.Ready
    assertEquals(listOf("Watchlist: 1 asset, 1 new"), ready.plan.summary())

    restoring.restore()
    // The restore waits for the database, which writes on its own thread.
    val deadline = System.currentTimeMillis() + 10_000
    while (restoring.uiState.value.message == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
    assertEquals("Added 1 asset to your watchlist", restoring.uiState.value.message)
    assertEquals(listOf(Assets.bitcoin.id), new.watchlistStore.assets.value.map { it.id })
  }

  @Test
  fun `the password choice made when saving holds, whatever the switch does while the picker is open`() {
    val files = Files()
    val uri = Uri.parse("content://documents/protected.zip")
    val vm = viewModel(phone().apply { watchlistStore.add(Assets.bitcoin) }, files)
    vm.setProtect(true)

    vm.prepareSave("a long passphrase".toCharArray())
    vm.setProtect(false)
    vm.save(uri)

    val check = viewModel(phone(), files)
    check.open(uri)
    assertEquals(RestoreStep.NeedsPassword(), check.uiState.value.restore)
  }

  @Test
  fun `cancelling while a password is checked does not bring the restore back`() {
    val files = Files()
    val uri = Uri.parse("content://documents/protected.zip")
    viewModel(phone().apply { watchlistStore.add(Assets.bitcoin) }, files).apply {
      setProtect(true)
      prepareSave("a long passphrase".toCharArray())
      save(uri)
    }
    val slow = StandardTestDispatcher(dispatcher.scheduler)
    val other = phone()
    val vm = BackupViewModel(other.exporter, other.importer, other.settingsStore, files, work = slow)
    vm.open(uri)
    dispatcher.scheduler.advanceUntilIdle()
    assertEquals(RestoreStep.NeedsPassword(), vm.uiState.value.restore)

    val password = "a long passphrase".toCharArray()
    vm.unlock(password)
    vm.cancelRestore()
    dispatcher.scheduler.advanceUntilIdle()

    assertEquals(null, vm.uiState.value.restore)
    assertEquals(null, vm.uiState.value.work)
    // The check never ran, so it never cleared the password; the cancelled job's end did.
    assertTrue(password.all { it == '\u0000' })
  }

  @Test
  fun `a wrong password found after Cancel does not bring the restore back`() {
    val files = Files()
    val uri = Uri.parse("content://documents/protected.zip")
    viewModel(phone().apply { watchlistStore.add(Assets.bitcoin) }, files).apply {
      setProtect(true)
      prepareSave("a long passphrase".toCharArray())
      save(uri)
    }
    // The password check runs on its own thread; the test watches that thread to cancel while the
    // key derivation is running, and a latch marks when the task, its outcome handled, has ended.
    var thread: Thread? = null
    val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r).also { thread = it } }
    val finished = java.util.concurrent.CountDownLatch(1)
    var watching = false
    val work =
      java.util.concurrent.Executor { task ->
        val watched = watching
        worker.execute {
          task.run()
          if (watched) finished.countDown()
        }
      }
    // Results are posted to the main thread, as on a phone, instead of resuming in place: that is
    // where an exception can overtake the cancellation.
    val main = StandardTestDispatcher()
    Dispatchers.setMain(main)
    fun waitOnMain(condition: () -> Boolean) = waitFor {
      main.scheduler.advanceUntilIdle()
      condition()
    }
    val other = phone()
    val vm = BackupViewModel(other.exporter, other.importer, other.settingsStore, files, work = work.asCoroutineDispatcher())
    try {
      vm.open(uri)
      waitOnMain { vm.uiState.value.restore == RestoreStep.NeedsPassword() }

      watching = true
      vm.unlock("guess".toCharArray())
      waitOnMain { thread?.stackTrace?.any { it.className.endsWith("BackupCrypto") } == true }
      vm.cancelRestore()
      assertTrue("the check failed", finished.await(30, java.util.concurrent.TimeUnit.SECONDS))
      main.scheduler.advanceUntilIdle() // its outcome reaches the main thread

      assertEquals(null, vm.uiState.value.restore)
      assertEquals(null, vm.uiState.value.work)
    } finally {
      worker.shutdown()
    }
  }

  /** Returns as soon as [condition] has been seen true once; it may turn false again later. */
  private fun waitFor(condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (System.currentTimeMillis() < deadline) {
      if (condition()) return
      Thread.sleep(10)
    }
    fail("timed out waiting")
  }

  @Test
  fun `a backup that cannot be saved leaves the file it would have replaced as it was`() {
    val files = Files()
    File(files.dir, "older.zip").writeText("an older backup")
    val phone = phone()
    // About 50 MB of history as JSON: more than a restore accepts, so the save is refused.
    val days = List(200_000) { i -> BalanceDayRow(LocalDate.of(1990, 1, 1).plusDays(i % 9_000L).toString(), "asset-${i / 9_000}", 1.0, 1.0, "USD", 1.0, "USD") }
    runBlocking { phone.balance.replaceAll(emptyList(), emptyMap(), emptyList(), days) }
    val vm = viewModel(phone, files)
    vm.setScope(BackupScope.ALL)

    vm.prepareSave(null)
    vm.save(Uri.parse("content://documents/older.zip"))

    assertTrue(vm.uiState.value.message!!.startsWith("Could not save the backup"))
    assertEquals("an older backup", File(files.dir, "older.zip").readText())
  }

  @Test
  fun `a restore waits until a save in progress is done`() {
    val files = Files()
    val backupUri = Uri.parse("content://documents/watchlist.zip")
    viewModel(phone().apply { watchlistStore.add(Assets.bitcoin) }, files).apply {
      prepareSave(null)
      save(backupUri)
    }
    val slow = StandardTestDispatcher(dispatcher.scheduler)
    val other = phone()
    val vm = BackupViewModel(other.exporter, other.importer, other.settingsStore, files, work = slow)
    vm.open(backupUri)
    dispatcher.scheduler.advanceUntilIdle()
    assertTrue(vm.uiState.value.restore is RestoreStep.Ready)

    // A save starts and is still running when Restore is tapped.
    vm.prepareSave(null)
    vm.save(Uri.parse("content://documents/other.zip"))
    assertEquals(BackupWork.SAVING, vm.uiState.value.work)
    vm.restore()

    assertEquals(BackupWork.SAVING, vm.uiState.value.work)
    // Cancelling the preview does not end the save's busy state.
    vm.cancelRestore()
    assertEquals(BackupWork.SAVING, vm.uiState.value.work)
    assertEquals(null, vm.uiState.value.restore)
    dispatcher.scheduler.advanceUntilIdle()
    assertTrue("not restored", other.watchlistStore.assets.value.isEmpty())
    assertEquals("the save ends its own busy state", null, vm.uiState.value.work)
  }

  @Test
  fun `a file that is not a backup is refused with a message`() {
    val files = Files()
    File(files.dir, "notes.zip").writeText("just some text")
    val vm = viewModel(phone(), files)

    vm.open(Uri.parse("content://documents/notes.zip"))

    assertEquals(null, vm.uiState.value.restore)
    assertEquals("Not a PriceWatch backup", vm.uiState.value.message)
  }
}
