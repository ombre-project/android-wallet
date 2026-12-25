// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network

/**
 * For tests/node_check.py: asks nodes the way the app does, and writes one line for each. Every argument is one
 * question: `<release|debug> <nettype> <address of the node> [address of a proxy]`.
 */
fun main(vararg questions: String) {
    for (question in questions) {
        val words = question.split(' ')
        val network = Network.entries.first { it.nettype == words[1] }
        val node = NodeAddress.parse(words[2], network.rpcPort).value()
        val proxy = words.getOrNull(3)?.let { ProxyAddress.parse(it).value() }
        println(NodeClient(proxy).check(node, network, BuildKind.valueOf(words[0].uppercase())))
    }
}
