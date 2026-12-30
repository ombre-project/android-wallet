// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.KeyPlace
import cash.ombre.wallet.logic.Vault
import cash.ombre.wallet.logic.VaultProblem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Whether this phone can keep the password of a wallet, tried out with a password that protects nothing. */
data class PhoneState(
    val isBusy: Boolean = true,
    /** Whether there is a test password. */
    val exists: Boolean = false,
    /** Where its key is, if there is one. */
    val place: KeyPlace? = null,
    /** Whether it has been opened since the app was started. */
    val hasOpened: Boolean = false,
    val problem: VaultProblem? = null,
    /** What comes next, as soon as the owner has unlocked the key. */
    val waiting: Step? = null,
) {
    enum class Step { CREATE, OPEN }
}

class PhoneModel(private val vault: Vault, private val io: CoroutineDispatcher = Dispatchers.IO) : ViewModel() {
    private val current = MutableStateFlow(PhoneState(isBusy = false))
    val state: StateFlow<PhoneState> = current.asStateFlow()

    /** Looks at what there is, whenever the screen comes back: the screen lock can be another one now. */
    fun refresh() = work { state ->
        if (!vault.exists) return@work PhoneState()
        val place = vault.place()
        // Opening it fails without the owner. That is no problem yet, but it shows whether the key still is one.
        val problem = (vault.open { } as? Outcome.Bad)?.reason?.takeIf { it != VaultProblem.OWNER_NEEDED }
        state.copy(exists = true, place = (place as? Outcome.Ok)?.value, problem = problem, hasOpened = state.hasOpened && problem == null)
    }

    fun create() = work { state ->
        if (state.exists) return@work state
        when (val place = vault.prepare()) {
            is Outcome.Ok -> PhoneState(place = place.value, waiting = PhoneState.Step.CREATE)
            is Outcome.Bad -> PhoneState(problem = place.reason)
        }
    }

    /** Not while something else is going on: the owner may be about to unlock the key for a new password. */
    fun open() = current.update {
        if (it.isBusy || it.waiting != null) it else it.copy(problem = null, waiting = PhoneState.Step.OPEN)
    }

    fun delete() = work {
        vault.delete()
        PhoneState()
    }

    /** The answer to the question whether the owner is here. */
    fun answer(isOwner: Boolean) {
        val step = current.value.waiting ?: return
        current.update { it.copy(waiting = null) }
        work { state ->
            val result = when {
                !isOwner -> Outcome.Bad(VaultProblem.OWNER_NEEDED)
                step == PhoneState.Step.CREATE -> vault.create()
                else -> vault.open { }
            }
            val problem = (result as? Outcome.Bad)?.reason
            if (step == PhoneState.Step.CREATE && problem != null) vault.delete()
            state.copy(exists = vault.exists, hasOpened = problem == null, problem = problem)
        }
    }

    /** Does one thing after another. The Keystore is too slow for the main thread. */
    private fun work(what: (PhoneState) -> PhoneState) {
        val before = current.value
        if (before.isBusy || before.waiting != null) return
        current.value = before.copy(isBusy = true)
        viewModelScope.launch {
            val after = withContext(io) { what(before) }
            current.value = after.copy(isBusy = false)
        }
    }
}
