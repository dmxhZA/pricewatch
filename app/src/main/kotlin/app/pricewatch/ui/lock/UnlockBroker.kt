package app.pricewatch.ui.lock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unlock prompts in progress and their outcomes, kept for the whole app rather than by a screen.
 * Turning the phone rebuilds the screen that asked, but the prompt carries on; its outcome is kept
 * here under the request's name until the rebuilt screen takes it. A request already in progress is
 * not asked again, so turning the phone never opens a second prompt.
 */
class UnlockBroker {
  data class Outcome(val purpose: String, val result: UnlockResult)

  private val _outcomes = MutableStateFlow<List<Outcome>>(emptyList())
  val outcomes: StateFlow<List<Outcome>> = _outcomes.asStateFlow()

  private val asking = HashSet<String>()

  /** Requests already answered: an automatic ask does not open them again (after Cancel). */
  private val answered = HashSet<String>()

  /**
   * Marks [purpose] as being asked. False, so no prompt opens, if it is being asked already (the
   * phone turned) or was answered (closed with Cancel), unless the user asked [again] themselves.
   */
  @Synchronized
  fun begin(purpose: String, again: Boolean = false): Boolean {
    if (!again && (purpose in asking || purpose in answered)) return false
    asking.add(purpose)
    return true
  }

  @Synchronized
  fun deliver(purpose: String, result: UnlockResult) {
    asking.remove(purpose)
    answered.add(purpose)
    _outcomes.update { list -> list.filterNot { it.purpose == purpose } + Outcome(purpose, result) }
  }

  /** The outcome for [purpose], once: taking it removes it. */
  @Synchronized
  fun take(purpose: String): UnlockResult? {
    val outcome = _outcomes.value.firstOrNull { it.purpose == purpose } ?: return null
    _outcomes.update { list -> list - outcome }
    return outcome.result
  }

  @Synchronized
  fun isAsking(purpose: String): Boolean = purpose in asking
}
