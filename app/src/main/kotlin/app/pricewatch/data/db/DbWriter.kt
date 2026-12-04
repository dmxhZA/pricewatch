package app.pricewatch.data.db

import android.database.SQLException
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Runs database writes in the background, one at a time, in the order they were submitted. The
 * stores update their in-memory value first, so the UI never waits for the disk.
 */
class DbWriter(scope: CoroutineScope, ioDispatcher: CoroutineDispatcher) {
  private val queue = Channel<() -> Unit>(Channel.UNLIMITED)

  init {
    scope.launch(ioDispatcher) {
      for (write in queue) {
        try {
          write()
        } catch (e: SQLException) {
          // Storage full or unavailable: the in-memory value stays correct for this session.
          Log.w(TAG, "Database write failed", e)
        }
      }
    }
  }

  fun submit(write: () -> Unit) {
    queue.trySend(write)
  }

  private companion object {
    const val TAG = "DbWriter"
  }
}
