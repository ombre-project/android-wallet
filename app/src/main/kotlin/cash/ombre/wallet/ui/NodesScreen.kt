// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cash.ombre.wallet.NodeAnswer
import cash.ombre.wallet.NodesModel
import cash.ombre.wallet.R
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.Node
import cash.ombre.wallet.logic.NodeAddress
import cash.ombre.wallet.logic.NodeAddressProblem
import cash.ombre.wallet.logic.ProxyAddress

/** The network, its nodes, and the proxy. [onOpen] shows one node, or the form for a new one if it gets null. */
@Composable
fun NodesScreen(model: NodesModel, onBack: () -> Unit, onOpen: (NodeAddress?) -> Unit) {
    val current by model.settings.collectAsStateWithLifecycle()
    val answers by model.answers.collectAsStateWithLifecycle()
    val isSaved by model.isSaved.collectAsStateWithLifecycle()

    Page(stringResource(R.string.nodes_title), onBack) {
        val settings = current ?: return@Page
        if (!isSaved) Remark(Mood.BAD, stringResource(R.string.nodes_not_saved))

        Title(stringResource(R.string.network_title))
        Group {
            for (network in Network.entries) {
                val isOpen = model.mayUse(network)
                if (isOpen || network == Network.MAINNET) {   // people look for mainnet, so it says why it is closed
                    Choice(network == settings.network, isOpen, { model.use(network) }) {
                        Text(stringResource(network.title))
                        Small(stringResource(network.text))
                    }
                }
            }
        }

        Title(stringResource(R.string.nodes_of, stringResource(settings.network.title)))
        val nodes = settings.nodesOf(settings.network).all
        if (nodes.isEmpty()) Text(stringResource(R.string.nodes_empty), style = MaterialTheme.typography.bodyMedium)
        for (node in nodes) {
            Group {
                Choice(node == settings.node, true, { model.use(node.address) }) {
                    Text(node.address.toString())
                    val place = stringResource(node.address.place.text)
                    Small(if (node.isMine) "$place · ${stringResource(R.string.node_mine)}" else place)
                }
                if (node.address in answers) Answer(answers[node.address]) { model.check(node.address) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ model.check(node.address) }) { Text(stringResource(R.string.node_check)) }
                    TextButton({ onOpen(node.address) }) { Text(stringResource(R.string.node_change)) }
                }
            }
        }
        FilledTonalButton({ onOpen(null) }) {
            Icon(painterResource(R.drawable.ic_add), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.node_add))
        }

        Title(stringResource(R.string.proxy_title))
        Group { ProxyForm(settings.proxy, model::use) }
    }
}

/** One of several, with a round button. The whole line can be touched. */
@Composable
private fun Choice(isChosen: Boolean, isOpen: Boolean, onChoose: () -> Unit, content: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().selectable(isChosen, isOpen, Role.RadioButton, onClick = onChoose),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    RadioButton(isChosen, null, enabled = isOpen)
    Column { content() }
}

@Composable
private fun Small(text: String) =
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Answer(answer: NodeAnswer, onAgain: () -> Unit) {
    RemarkOn(answer)
    // Only Android 17 and later give this problem.
    if (answer == Outcome.Bad(ConnectionProblem.PERMISSION)) @Suppress("NewApi") PermissionButton(onAgain)
}

/** Asks for the permission for the own network. If the user has said no before, only Android's settings can change it. */
@RequiresApi(37)
@Composable
private fun PermissionButton(onGranted: () -> Unit) {
    val context = LocalContext.current
    var isRefused by rememberSaveable { mutableStateOf(false) }
    val question = rememberLauncherForActivityResult(RequestPermission()) { isGranted ->
        isRefused = !isGranted
        if (isGranted) onGranted()
    }
    if (isRefused) {
        TextButton({
            val app = Uri.fromParts("package", context.packageName, null)
            context.startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, app))
        }) { Text(stringResource(R.string.vault_settings)) }
    } else {
        TextButton({ question.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) {
            Text(stringResource(R.string.problem_permission_button))
        }
    }
}

@Composable
private fun ProxyForm(proxy: ProxyAddress?, onUse: (ProxyAddress?) -> Unit) {
    var text by rememberSaveable { mutableStateOf((proxy ?: ProxyAddress.ORBOT).toString()) }
    val typed = ProxyAddress.parse(text)
    Toggle(proxy != null, { isOn -> onUse(if (isOn) (typed as? Outcome.Ok)?.value ?: ProxyAddress.ORBOT else null) }) {
        Text(stringResource(R.string.proxy_switch))
    }
    Small(stringResource(R.string.proxy_text))
    if (proxy != null) {
        val problem = (typed as? Outcome.Bad)?.reason
        AddressField(
            text, { text = it; (ProxyAddress.parse(it) as? Outcome.Ok)?.let { good -> onUse(good.value) } },
            stringResource(R.string.proxy_address), problem != null,
            when (problem) {
                null -> null
                NodeAddressProblem.PLAIN_HTTP -> stringResource(R.string.proxy_plain)
                else -> stringResource(problem.text)
            },
        )
    }
}

@Composable
private fun Toggle(isOn: Boolean, onChange: (Boolean) -> Unit, content: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(isOn, role = Role.Switch, onValueChange = onChange),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) { content() }
    Switch(isOn, null)
}

@Composable
private fun AddressField(text: String, onChange: (String) -> Unit, label: String, isWrong: Boolean, remark: String?) =
    OutlinedTextField(
        text, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, isError = isWrong, singleLine = true,
        supportingText = remark?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
    )

/** The form for a new node, or for the one with this [address]. */
@Composable
fun OneNodeScreen(model: NodesModel, address: String?, onBack: () -> Unit) {
    val current by model.settings.collectAsStateWithLifecycle()
    val settings = current ?: return
    val port = settings.network.rpcPort
    val old = settings.nodesOf(settings.network).all.find { it.address.toString() == address }
    var text by rememberSaveable { mutableStateOf("") }
    var isMine by rememberSaveable { mutableStateOf(old?.isMine == true) }
    var hasTried by rememberSaveable { mutableStateOf(false) }

    Page(stringResource(if (address == null) R.string.node_add else R.string.node_change), onBack) {
        val typed = if (old == null) NodeAddress.parse(text, port) else Outcome.Ok(old.address)
        if (old != null) {
            Text(old.address.toString(), style = MaterialTheme.typography.titleMedium)
        } else {
            // A mistake is not worth a word as long as somebody is typing, except the one that is none to them.
            val problem = (typed as? Outcome.Bad)?.reason?.takeIf { hasTried || it == NodeAddressProblem.PLAIN_HTTP }
            val remark = when {
                problem != null -> stringResource(problem.text)
                typed is Outcome.Ok -> stringResource(R.string.node_address_meant, typed.value.toString())
                else -> stringResource(R.string.node_address_example, port)
            }
            AddressField(text, { text = it }, stringResource(R.string.node_address), problem != null, remark)
        }
        Group {
            Toggle(isMine, { isMine = it }) { Text(stringResource(R.string.node_is_mine)) }
            Small(stringResource(R.string.node_is_mine_text))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({
                hasTried = true
                if (typed is Outcome.Ok) {
                    model.save(Node(typed.value, isMine))
                    onBack()
                }
            }) { Text(stringResource(R.string.node_save)) }
            if (old != null) {
                TextButton({
                    model.remove(old.address)
                    onBack()
                }) { Text(stringResource(R.string.node_remove)) }
            }
        }
    }
}
