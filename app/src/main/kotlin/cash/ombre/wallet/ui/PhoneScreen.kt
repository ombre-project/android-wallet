// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cash.ombre.wallet.PhoneModel
import cash.ombre.wallet.PhoneState
import cash.ombre.wallet.R
import cash.ombre.wallet.logic.VaultProblem

/** Tries out whether this phone can keep the password of a wallet. */
@Composable
fun PhoneScreen(model: PhoneModel, askOwner: OwnerQuestion, onBack: () -> Unit) {
    val state by model.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(model) {
        model.refresh()
        onPauseOrDispose { }
    }
    if (state.waiting != null) askOwner(stringResource(R.string.phone_unlock), model::answer)

    Page(stringResource(R.string.phone_title), onBack) {
        Text(stringResource(R.string.phone_text), style = MaterialTheme.typography.bodyMedium)
        val isIdle = !state.isBusy && state.waiting == null
        Box(Modifier.height(4.dp)) {   // it keeps its place, so that no button moves away under a finger
            if (!isIdle) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (state.exists) Found(state, isIdle, model) else Untested(state, isIdle, model)
    }
}

@Composable
private fun Untested(state: PhoneState, isIdle: Boolean, model: PhoneModel) {
    val context = LocalContext.current
    state.problem?.let { problem ->
        Group {
            Remark(Mood.BAD, stringResource(problem.text))
            if (problem == VaultProblem.NO_SCREEN_LOCK) {
                TextButton({ context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }) {
                    Text(stringResource(R.string.vault_settings))
                }
            }
        }
    }
    Button(model::create, enabled = isIdle) { Text(stringResource(R.string.phone_test)) }
}

@Composable
private fun Found(state: PhoneState, isIdle: Boolean, model: PhoneModel) {
    val problem = state.problem
    val isLost = problem != null && problem != VaultProblem.OWNER_NEEDED
    Group {
        when {
            isLost -> {
                if (problem == VaultProblem.KEY_LOST) Remark(Mood.BAD, stringResource(R.string.vault_key_lost_title))
                Text(stringResource(problem.text), style = MaterialTheme.typography.bodyMedium)
            }
            state.hasOpened -> {
                Remark(Mood.GOOD, stringResource(R.string.phone_good_title))
                Text(stringResource(R.string.phone_good_text), style = MaterialTheme.typography.bodyMedium)
            }
            else -> {
                Text(stringResource(R.string.phone_stored_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.phone_stored_text), style = MaterialTheme.typography.bodyMedium)
            }
        }
        state.place?.let { if (!isLost) Text(stringResource(it.text), style = MaterialTheme.typography.bodyMedium) }
        if (problem == VaultProblem.OWNER_NEEDED) Remark(Mood.BAD, stringResource(problem.text))
    }
    if (!isLost) Button(model::open, enabled = isIdle) { Text(stringResource(R.string.phone_open_again)) }
    TextButton(model::delete, enabled = isIdle) { Text(stringResource(R.string.phone_delete)) }
}
