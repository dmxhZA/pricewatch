package app.pricewatch.data.balance

import app.pricewatch.data.db.BalanceDao
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.HeldAssetRow
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.db.HoldingDao
import app.pricewatch.data.db.HoldingRow
import app.pricewatch.data.model.Asset
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One day's balance: the sum of every holding's value, in the history's currency. */
data class BalancePoint(val date: LocalDate, val total: Double)

/**
 * What the user owns and what it was worth day by day. Holdings, their dated changes and the
 * assets they concern are kept in memory and in the database, like the watchlist; the daily values
 * are written by [BalanceUpdater].
 */
class BalanceRepository(
  private val holdingDao: HoldingDao,
  private val balanceDao: BalanceDao,
  private val writer: DbWriter,
  private val clock: () -> Long = System::currentTimeMillis,
  private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
  private val _holdings = MutableStateFlow(holdingDao.all().associate { it.assetId to it.quantity })

  /** Amount owned now, by asset id; assets not owned are absent. */
  val holdings: StateFlow<Map<String, Double>> = _holdings.asStateFlow()

  private val _changes = MutableStateFlow(holdingDao.changes())

  /** Every change to a holding, oldest first. */
  val changes: StateFlow<List<HoldingChangeRow>> = _changes.asStateFlow()

  private val _heldAssets = MutableStateFlow(holdingDao.heldAssets().associate { it.id to it.toAsset() })

  /** Every asset ever owned, by id, whether or not it is still on the watchlist. */
  val heldAssets: StateFlow<Map<String, Asset>> = _heldAssets.asStateFlow()

  private val _days = MutableStateFlow(balanceDao.all())

  /** Every recorded day of every holding, oldest first. */
  val days: StateFlow<List<BalanceDayRow>> = _days.asStateFlow()

  /** Changes not saved yet, by asset and date; a failed save keeps them here for the next one. */
  private val unsaved = LinkedHashMap<Pair<String, String>, Pending<HoldingChangeRow>>()
  private val unsavedAssets = LinkedHashMap<String, Pending<HeldAssetRow>>()

  /**
   * One submission waiting to be saved. Compared by identity, so a later submission of the same
   * values is still a different one: it is not taken for an earlier one that was saved or dropped.
   */
  private class Pending<T>(
    val value: T,
    /** Replacements queued when it was made: it belongs to the portfolio after that many. */
    val epoch: Int,
  )

  /** Portfolio replacements queued, and run (or failed), so far; guarded by this. */
  private var replacementsQueued = 0
  private var replacementsRun = 0

  /**
   * The currency the recorded history is in: the balance currency when it was recorded or last
   * converted. [chosen] when nothing is recorded yet.
   */
  fun historyCurrency(chosen: String): String = _days.value.firstOrNull()?.valueCurrency ?: chosen

  /** The balance day by day. Days with a holding whose value is unknown count only what is known. */
  val history: List<BalancePoint>
    get() = totals(_days.value)

  fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate()

  /** Records that the user owns [quantity] of [asset] from today on; zero or less means none. */
  fun setHolding(asset: Asset, quantity: Double) {
    val amount = quantity.takeIf { it > 0 && it.isFinite() } ?: 0.0
    synchronized(this) {
      val pending = unsaved.keys.any { it.first == asset.id }
      if ((_holdings.value[asset.id] ?: 0.0) == amount && !pending) return
      val change = HoldingChangeRow(asset.id, today().toString(), amount)
      _holdings.update { if (amount == 0.0) it - asset.id else it + (asset.id to amount) }
      // A second change on the same day replaces the first.
      _changes.update { list -> list.filterNot { it.assetId == asset.id && it.effectiveDate == change.effectiveDate } + change }
      _heldAssets.update { it + (asset.id to asset) }
      unsaved[asset.id to change.effectiveDate] = Pending(change, replacementsQueued)
      unsavedAssets[asset.id] = Pending(HeldAssetRow.of(asset), replacementsQueued)
      // Queued under the lock: a replacement queued meanwhile either sees this change and runs
      // after its save, or does not see it and runs before it.
      writer.submit(::saveUnsaved)
    }
  }

  /** Saves every change not saved yet, including ones an earlier failed save left behind. */
  private fun saveUnsaved() {
    // Only changes for the portfolio as it is now: one made after a replacement was queued waits
    // for that replacement, or it would be saved before it and wiped by it.
    val (changes, assets, run) =
      synchronized(this) {
        val changes = unsaved.filterValues { it.epoch <= replacementsRun }
        // Each change is saved with its asset's row, even one submitted after a replacement was
        // queued (the asset changed again, say after midnight): the row describes the asset.
        val needed = changes.values.mapTo(HashSet()) { it.value.assetId }
        Triple(changes, unsavedAssets.filter { (id, row) -> row.epoch <= replacementsRun || id in needed }, replacementsRun)
      }
    if (changes.isEmpty()) return
    holdingDao.save(assets.values.map { it.value }, changes.values.map { it.value })
    synchronized(this) {
      // Only what was saved; a newer change made meanwhile stays for the next save.
      changes.forEach { (key, change) -> if (unsaved[key] === change) unsaved.remove(key) }
      // A row of a later epoch stays pending too: the replacement it waits for will wipe it.
      assets.forEach { (id, row) -> if (unsavedAssets[id] === row && row.epoch <= run) unsavedAssets.remove(id) }
    }
  }

  /**
   * Replaces everything owned and recorded, for restoring a backup: saved in one transaction after
   * the writes already queued, then shown. Throws the database's exception if it cannot be saved;
   * nothing changes then.
   */
  suspend fun replaceAll(
    assets: List<Asset>,
    holdings: Map<String, Double>,
    changes: List<HoldingChangeRow>,
    days: List<BalanceDayRow>,
  ) {
    val replaced =
      synchronized(this) {
        // The changes unsaved when the replacement is queued belong to the portfolio it replaces;
        // their saves, if still to run, run before it. A change made after it is queued is saved
        // after it, on the restored portfolio. The superseded ones are dropped only if the
        // replacement succeeds, so a failed one leaves them for the next save.
        val superseded = unsaved.toMap() to unsavedAssets.toMap()
        replacementsQueued++
        writer.enqueue {
          try {
            replace(superseded, assets, holdings, changes, days)
          } finally {
            // Done either way: changes made after it was queued may be saved now.
            synchronized(this) { replacementsRun++ }
          }
        }
      }
    replaced.await()
  }

  private fun replace(
    superseded: Pair<Map<Pair<String, String>, Pending<HoldingChangeRow>>, Map<String, Pending<HeldAssetRow>>>,
    assets: List<Asset>,
    holdings: Map<String, Double>,
    changes: List<HoldingChangeRow>,
    days: List<BalanceDayRow>,
  ) {
    run {
      holdingDao.replacePortfolio(
        assets.map { HeldAssetRow.of(it) },
        holdings.map { (id, quantity) -> HoldingRow(id, quantity) },
        changes,
        days,
      )
      synchronized(this) {
        superseded.first.forEach { (key, change) -> if (unsaved[key] === change) unsaved.remove(key) }
        // An asset stays while a newer change of it is still to be saved: that save needs its row.
        superseded.second.forEach { (id, row) ->
          if (unsavedAssets[id] === row && unsaved.keys.none { it.first == id }) unsavedAssets.remove(id)
        }
        // Changes made while the replacement ran are saved by their own queued write; they show
        // on top of the restored portfolio meanwhile.
        val newer = unsaved.values.map { it.value }
        _holdings.value = newer.fold(holdings) { owned, c -> if (c.quantity == 0.0) owned - c.assetId else owned + (c.assetId to c.quantity) }
        _changes.value =
          (changes.filterNot { old -> newer.any { it.assetId == old.assetId && it.effectiveDate == old.effectiveDate } } + newer).sortedBy { it.effectiveDate }
        _heldAssets.value = assets.associateBy { it.id } + unsavedAssets.mapValues { (_, row) -> row.value.toAsset() }
        _days.value = days.sortedBy { it.date }
      }
    }
  }

  /** Everything owned and recorded at one moment, for a backup. */
  data class Snapshot(
    val holdings: Map<String, Double>,
    val changes: List<HoldingChangeRow>,
    val heldAssets: Map<String, Asset>,
    val days: List<BalanceDayRow>,
  )

  /**
   * The portfolio as one consistent whole: taken under the same lock as holding changes and
   * replacements, so a backup never has holdings without the assets they belong to.
   */
  fun snapshot(): Snapshot = synchronized(this) { Snapshot(_holdings.value, _changes.value, _heldAssets.value, _days.value) }

  /** Called by [BalanceUpdater] after writing new days; blocking. */
  internal fun reloadDays() {
    val days = balanceDao.all()
    synchronized(this) { _days.value = days }
  }

  companion object {
    fun totals(rows: List<BalanceDayRow>): List<BalancePoint> =
      rows
        .groupBy { it.date }
        .map { (date, dayRows) -> BalancePoint(LocalDate.parse(date), dayRows.sumOf { it.value ?: 0.0 }) }
        .sortedBy { it.date }
  }
}
