package app.pricewatch.data.store

import app.pricewatch.data.db.AssetDao
import app.pricewatch.data.db.AssetRow
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.model.Asset
import app.pricewatch.data.model.AssetGroup
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The user's ordered list of assets, kept in memory and in the database's `assets` table.
 *
 * The list keeps entries of the same [AssetGroup] next to each other, in the user's own order
 * within each group. The order the groups are shown in is a setting
 * ([app.pricewatch.data.store.Settings.sectionOrder]), applied by the watchlist screen.
 */
class WatchlistStore(private val dao: AssetDao, private val writer: DbWriter) {

  private val _assets = MutableStateFlow(dao.all().map { it.toAsset() })
  val assets: StateFlow<List<Asset>> = _assets.asStateFlow()

  init {
    // Should the stored order ever not be the display order, sort it once.
    if (_assets.value != _assets.value.inDisplayOrder()) update { it }
  }

  /**
   * Adds [asset] at the end of its group, or puts it at [index] (used to undo a removal). Ignored if
   * already listed.
   */
  fun add(asset: Asset, index: Int? = null) = update { list ->
    if (list.any { it.id == asset.id }) list
    else list.toMutableList().apply { add((index ?: size).coerceIn(0, size), asset) }
  }

  fun remove(assetId: String) = update { list -> list.filterNot { it.id == assetId } }

  /**
   * Replaces the whole list, for restoring a backup: each asset once, in the given order. The whole
   * list is written, even if it equals the one in memory (whose save may have failed), and saved
   * before returning; throws the database's exception if it cannot be.
   */
  suspend fun replaceAll(assets: List<Asset>) {
    val saved =
      synchronized(this) {
        val list = assets.distinctBy { it.id }.inDisplayOrder()
        _assets.value = list
        // Queued under the lock, so a later change of the list is written after this one.
        writer.enqueue {
          try {
            dao.replaceAll(list.mapIndexed { i, a -> AssetRow.of(a, i) })
            needsFullWrite.set(false)
          } catch (e: Exception) {
            needsFullWrite.set(true)
            throw e
          }
        }
      }
    saved.await()
  }

  /** Moves the entry up (negative [offset]) or down within its group; stops at either end. */
  fun move(assetId: String, offset: Int) = update { list ->
    val asset = list.firstOrNull { it.id == assetId } ?: return@update list
    val siblings = list.filter { it.group == asset.group }
    val from = siblings.indexOf(asset)
    val to = (from + offset).coerceIn(0, siblings.lastIndex)
    if (from == to) return@update list
    val target = siblings[to]
    list.toMutableList().apply {
      remove(asset)
      add(indexOf(target) + if (offset > 0) 1 else 0, asset)
    }
  }

  /** Moves the entry to the end of [group]. */
  fun setGroup(assetId: String, group: AssetGroup) = update { list ->
    val asset = list.firstOrNull { it.id == assetId }
    if (asset == null || asset.group == group) list else list.filterNot { it.id == assetId } + asset.copy(group = group)
  }

  /** Sets the user's own name for the entry; blank restores the provider's name. */
  fun rename(assetId: String, label: String) = update { list ->
    list.map { if (it.id == assetId) it.copy(label = label.trim().ifEmpty { null }) else it }
  }

  /** Set by a failed write; the next write then saves the whole list instead of the changes. */
  private val needsFullWrite = AtomicBoolean(false)

  /** Applies [transform] in memory, then saves only the rows that changed. */
  private fun update(transform: (List<Asset>) -> List<Asset>) {
    // Updates come from the UI and from background work; the lock keeps the saved changes in the
    // same order as the in-memory ones.
    synchronized(this) {
      val old = _assets.value
      val new = transform(old).inDisplayOrder()
      if (new == old) return
      _assets.value = new
      val newIds = new.mapTo(HashSet()) { it.id }
      val deletes = old.map { it.id }.filter { it !in newIds }
      val upserts = new.mapIndexedNotNull { i, asset -> if (old.getOrNull(i) == asset) null else AssetRow.of(asset, i) }
      writer.submit {
        try {
          // Writes run in order, so the list captured here is the newest one written so far.
          if (needsFullWrite.get()) dao.replaceAll(new.mapIndexed { i, a -> AssetRow.of(a, i) })
          else dao.apply(upserts, deletes)
          needsFullWrite.set(false)
        } catch (e: Exception) {
          needsFullWrite.set(true)
          throw e
        }
      }
    }
  }

  private companion object {
    /** Stable, so the user's order within each group is kept. */
    fun List<Asset>.inDisplayOrder(): List<Asset> = sortedBy { it.group.ordinal }
  }
}
