// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cash.ombre.wallet.BuildConfig
import cash.ombre.wallet.NodesModel
import cash.ombre.wallet.PhoneModel
import cash.ombre.wallet.R

/** Where the app begins: what it cannot do yet, and the ways to what it can. */
@Composable
fun HomeScreen(nodes: NodesModel, phone: PhoneModel, onNodes: () -> Unit, onPhone: () -> Unit) {
    val settings by nodes.settings.collectAsStateWithLifecycle()
    val answers by nodes.answers.collectAsStateWithLifecycle()
    val state by phone.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(phone) {
        phone.refresh()
        onPauseOrDispose { }
    }

    Page(stringResource(R.string.app_name), onBack = null) {
        Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.tertiaryContainer)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.status_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.status_text), style = MaterialTheme.typography.bodyMedium)
            }
        }
        settings?.let { settings ->
            val network = stringResource(settings.network.title)
            val node = settings.node?.address
            Way(R.string.nodes_title, onNodes) {
                Text(
                    if (node == null) stringResource(R.string.home_no_node, network)
                    else stringResource(R.string.home_node, network, "$node"),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (node in answers) RemarkOn(answers[node])
            }
        }
        Way(R.string.phone_title, onPhone) {
            when {
                !state.exists -> Text(stringResource(R.string.home_phone_untested), style = MaterialTheme.typography.bodyMedium)
                state.problem == null -> Remark(Mood.GOOD, stringResource(R.string.home_phone_good))
                else -> Remark(Mood.BAD, stringResource(R.string.home_phone_bad))
            }
        }
        Text(
            stringResource(R.string.version, BuildConfig.VERSION_NAME), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** A card that leads to another screen. */
@Composable
private fun Way(title: Int, onClick: () -> Unit, content: @Composable () -> Unit) = Card(onClick, Modifier.fillMaxWidth()) {
    Row(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            content()
        }
        Icon(painterResource(R.drawable.ic_forward), null)
    }
}
