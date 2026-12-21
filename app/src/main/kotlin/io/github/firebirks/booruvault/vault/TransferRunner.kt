package io.github.firebirks.booruvault.vault

import io.github.firebirks.booruvault.util.toProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Progress of an import or export: [done] of [total]. */
data class Transfer(val importing: Boolean, val done: Int, val total: Int)

/** An import or export that is over, under a [key] of its own: two may end alike. */
data class EndedTransfer(val key: Long, val outcome: TransferOutcome)

/**
 * Runs imports and exports in the app's own scope, one after the other: a screen that closes, as
 * the one a lock finds in the background does, does not take them with it, and how each ended is
 * kept until a screen has shown it. They stop at a lock, as both need the vault's keys, and that
 * is an outcome too. One kept while the vault is locked keeps its counts and no names.
 */
class TransferRunner(private val vault: VaultManager, private val scope: CoroutineScope) {
    private val _running = MutableStateFlow<Transfer?>(null)
    val running: StateFlow<Transfer?> = _running.asStateFlow()

    private val _ended = MutableStateFlow<List<EndedTransfer>>(emptyList())

    /** What ended and has not been shown yet, oldest first. */
    val ended: StateFlow<List<EndedTransfer>> = _ended.asStateFlow()

    private val turn = Mutex()
    private val keys = AtomicLong()

    init {
        scope.launch { vault.state.collect { _ended.update(::keepable) } }
    }

    /** Runs [work], once those before it are over, on [total] files; it is handed what to tell its progress to. */
    fun start(importing: Boolean, total: Int, work: suspend (onProgress: (Int, Int) -> Unit) -> TransferOutcome): Deferred<TransferOutcome> =
        scope.async(Dispatchers.IO) {
            turn.withLock {
                _running.value = Transfer(importing, 0, total)
                val outcome = try {
                    work { done, of -> _running.value = Transfer(importing, done, of) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    TransferFailed(importing, e.toProblem())
                } finally {
                    _running.value = null
                }
                val ended = EndedTransfer(keys.incrementAndGet(), outcome)
                _ended.update { keepable(it + ended) }
                // Once more: a lock between the look at the state and the update found no outcome to take the names off.
                _ended.update(::keepable)
                outcome
            }
        }

    /** [transfer] has been shown, and is forgotten. */
    fun shown(transfer: EndedTransfer) {
        _ended.update { list -> list.filterNot { it.key == transfer.key } }
    }

    /** What of [list] is kept with the vault as it is now: all of it while open, no names while locked, nothing without a vault. */
    private fun keepable(list: List<EndedTransfer>): List<EndedTransfer> = when (vault.state.value) {
        is VaultState.Unlocked -> list
        VaultState.Locked -> list.map { it.copy(outcome = it.outcome.withoutNames()) }
        VaultState.Missing, VaultState.Damaged -> emptyList()
    }
}
