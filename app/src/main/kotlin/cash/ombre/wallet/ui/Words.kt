// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import cash.ombre.wallet.NodeAnswer
import cash.ombre.wallet.R
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeProblem
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.KeyPlace
import cash.ombre.wallet.logic.NodeAddressProblem
import cash.ombre.wallet.logic.Place
import cash.ombre.wallet.logic.VaultProblem
import java.text.NumberFormat

// What the values of the core and of logic/ are called on the screen. Each `when` names every value, so the compiler
// notices a new one that has no words yet.

@get:StringRes
val Network.title: Int
    get() = when (this) {
        Network.MAINNET -> R.string.network_mainnet
        Network.TESTNET -> R.string.network_testnet
        Network.STAGENET -> R.string.network_stagenet
        Network.REGTEST -> R.string.network_regtest
    }

@get:StringRes
val Network.text: Int
    get() = when (this) {
        Network.MAINNET -> R.string.network_mainnet_text
        Network.TESTNET -> R.string.network_testnet_text
        Network.STAGENET -> R.string.network_stagenet_text
        Network.REGTEST -> R.string.network_regtest_text
    }

@get:StringRes
val Place.text: Int
    get() = when (this) {
        Place.THIS_PHONE -> R.string.place_this_phone
        Place.OWN_NETWORK -> R.string.place_own_network
        Place.ONION -> R.string.place_onion
        Place.INTERNET -> R.string.place_internet
    }

@get:StringRes
val NodeAddressProblem.text: Int
    get() = when (this) {
        NodeAddressProblem.FORMAT -> R.string.address_format
        NodeAddressProblem.PORT -> R.string.address_port
        NodeAddressProblem.PLAIN_HTTP -> R.string.address_plain_http
    }

@get:StringRes
val ConnectionProblem.text: Int
    get() = when (this) {
        ConnectionProblem.PERMISSION -> R.string.problem_permission
        ConnectionProblem.NO_PROXY -> R.string.problem_no_proxy
        ConnectionProblem.PROXY -> R.string.problem_proxy
        ConnectionProblem.NAME -> R.string.problem_name
        ConnectionProblem.NOT_OWN_NETWORK -> R.string.problem_not_own_network
        ConnectionProblem.UNREACHABLE -> R.string.problem_unreachable
        ConnectionProblem.TIMEOUT -> R.string.problem_timeout
        ConnectionProblem.NO_HTTPS -> R.string.problem_no_https
        ConnectionProblem.CERTIFICATE -> R.string.problem_certificate
        ConnectionProblem.LOGIN -> R.string.problem_login
        ConnectionProblem.NOT_A_NODE -> R.string.problem_not_a_node
    }

@get:StringRes
val NodeProblem.text: Int
    get() = when (this) {
        NodeProblem.NETWORK_NOT_ALLOWED -> R.string.refused_not_allowed
        NodeProblem.OTHER_NETWORK -> R.string.refused_other_network
        NodeProblem.OTHER_CHAIN -> R.string.refused_other_chain
        NodeProblem.BAD_ANSWER -> R.string.refused_bad_answer
    }

@get:StringRes
val KeyPlace.text: Int
    get() = when (this) {
        KeyPlace.STRONGBOX -> R.string.key_strongbox
        KeyPlace.SECURE_HARDWARE -> R.string.key_secure_hardware
        KeyPlace.SOFTWARE -> R.string.key_software
    }

@get:StringRes
val VaultProblem.text: Int
    get() = when (this) {
        VaultProblem.NO_SCREEN_LOCK -> R.string.vault_no_screen_lock
        VaultProblem.OWNER_NEEDED -> R.string.vault_owner_needed
        VaultProblem.KEY_LOST -> R.string.vault_key_lost
        VaultProblem.DAMAGED -> R.string.vault_damaged
        VaultProblem.PHONE -> R.string.vault_phone
    }

/** What a node said, in one sentence. */
@Composable
fun RemarkOn(answer: NodeAnswer) = when (answer) {
    null -> Remark(Mood.WAITING, stringResource(R.string.check_running))
    is Outcome.Bad -> Remark(Mood.BAD, stringResource(answer.reason.text))
    is Outcome.Ok -> when (val verdict = answer.value) {
        is NodeVerdict.Ready -> Remark(Mood.GOOD, stringResource(R.string.check_ready))
        is NodeVerdict.Syncing -> Remark(
            Mood.WAITING, stringResource(R.string.check_syncing, number(verdict.height), number(verdict.targetHeight)),
        )
        is NodeVerdict.Refused -> Remark(Mood.BAD, stringResource(verdict.reason.text))
    }
}

private fun number(number: Long): String = NumberFormat.getIntegerInstance().format(number)
