package app.pricewatch.data.balance

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import app.pricewatch.TestApplication
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = TestApplication::class)
class BalanceWorkerTest {

  private val app: TestApplication = ApplicationProvider.getApplicationContext()

  @Test
  fun `the worker runs an update and succeeds`() = runBlocking {
    val worker = TestListenableWorkerBuilder<BalanceWorker>(app).build()
    assertEquals(ListenableWorker.Result.success(), worker.doWork())
  }

  @Test
  fun `scheduling again replaces the earlier schedule`() {
    WorkManagerTestInitHelper.initializeTestWorkManager(app)
    BalanceWorker.schedule(app, 24)
    BalanceWorker.schedule(app, 6)

    val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork("balance-update").get()
    val scheduled = work.single { it.state == WorkInfo.State.ENQUEUED }
    assertEquals(TimeUnit.HOURS.toMillis(6), scheduled.periodicityInfo!!.repeatIntervalMillis)
  }
}
