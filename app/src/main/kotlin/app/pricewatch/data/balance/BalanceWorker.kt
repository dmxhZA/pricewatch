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

/**
 * The background job, on the schedule chosen in Settings: brings every watchlist asset's daily
 * history up to date, records the portfolio's balance, and trims old fine-grained bars. Finer tiers
 * are only fetched when a chart is opened, to keep requests to the free sources down.
 */
class BalanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

  override suspend fun doWork(): Result {
    val app = applicationContext as? PriceWatchApplication ?: return Result.failure()
    val container = app.container
    return try {
      // The balance first: it brings held assets' daily history up to date, so the sync of the
      // whole watchlist after it finds those fresh and does not ask for them again.
      val update = container.balanceUpdater.update()
      container.syncDailyHistory()
      container.priceHistory.trim()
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
