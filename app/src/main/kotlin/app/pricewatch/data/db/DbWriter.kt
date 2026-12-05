package app.pricewatch.data.db

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Runs database writes in the background, one at a time, in the order they were submitted. The
 * stores update their in-memory value first, so the UI never waits for the disk. A write that throws
 * is logged and skipped; a store that must not lose changes retries in its next write (see
 * WatchlistStore).
 */
class DbWriter(scope: CoroutineScope, ioDispatcher: CoroutineDispatcher) {
  private val queue = Channel<() -> Unit>(Channel.UNLIMITED)

  init {
    scope.launch(ioDispatcher) {
      for (write in queue) {
        try {
          write()
        } catch (e: Exception) {
          // Storage full or unavailable, or encryption failed. The in-memory value stays correct for
          // this session, and one failed write must not stop the ones after it.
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
