package app.pricewatch.data.balance

import app.pricewatch.data.db.BalanceDao
import app.pricewatch.data.db.BalanceDayRow
import app.pricewatch.data.db.DbWriter
import app.pricewatch.data.db.HoldingChangeRow
import app.pricewatch.data.db.HoldingDao
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One day's balance: the sum of every holding's value, in the balance currency. */
data class BalancePoint(val date: LocalDate, val total: Double)

/**
 * What the user owns and what it was worth day by day. Holdings and their dated changes are kept in
 * memory and in the database, like the watchlist; the daily values are written by [BalanceUpdater].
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

  private val _days = MutableStateFlow(balanceDao.all())

  /** Every recorded day of every holding, oldest first. */
  val days: StateFlow<List<BalanceDayRow>> = _days.asStateFlow()

  /** The balance day by day. Days with a holding whose value is unknown count only what is known. */
  val history: List<BalancePoint>
    get() = totals(_days.value)

  fun today(): LocalDate = Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate()

  /** Records that the user owns [quantity] of the asset from today on; zero or less means none. */
  fun setHolding(assetId: String, quantity: Double) {
    val amount = quantity.takeIf { it > 0 && it.isFinite() } ?: 0.0
    synchronized(this) {
      if ((_holdings.value[assetId] ?: 0.0) == amount) return
      val change = HoldingChangeRow(assetId, today().toString(), amount)
      _holdings.update { if (amount == 0.0) it - assetId else it + (assetId to amount) }
      // A second change on the same day replaces the first.
      _changes.update { list -> list.filterNot { it.assetId == assetId && it.effectiveDate == change.effectiveDate } + change }
      writer.submit { holdingDao.set(change) }
    }
  }

  /** Called by [BalanceUpdater] after writing new days; blocking. */
  internal fun reloadDays() {
    _days.value = balanceDao.all()
  }

  companion object {
    fun totals(rows: List<BalanceDayRow>): List<BalancePoint> =
      rows
        .groupBy { it.date }
        .map { (date, dayRows) -> BalancePoint(LocalDate.parse(date), dayRows.sumOf { it.value ?: 0.0 }) }
        .sortedBy { it.date }
  }
}
