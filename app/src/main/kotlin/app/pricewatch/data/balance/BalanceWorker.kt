package app.pricewatch.data.balance

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pricewatch.PriceWatchApplication
import app.pricewatch.data.model.DataException
import java.util.concurrent.TimeUnit

/** Updates the balance in the background, on the schedule chosen in Settings. */
class BalanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

  override suspend fun doWork(): Result {
    val app = applicationContext as? PriceWatchApplication ?: return Result.failure()
    return try {
      val update = app.container.balanceUpdater.update()
      if (update.failed.isNotEmpty()) Log.w(TAG, "Could not update ${update.failed.map { it.symbol }}; next run retries")
      Result.success()
    } catch (e: DataException) {
      // The results could not be saved; WorkManager tries again later, with back-off.
      Log.w(TAG, "Balance update failed", e)
      Result.retry()
    }
  }

  companion object {
    private const val TAG = "BalanceWorker"
    private const val NAME = "balance-update"

    /** (Re)schedules the update every [hours]; only while a network connection is available. */
    fun schedule(context: Context, hours: Int) {
      val request =
        PeriodicWorkRequestBuilder<BalanceWorker>(hours.toLong(), TimeUnit.HOURS)
          .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
          .build()
      WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
  }
}
