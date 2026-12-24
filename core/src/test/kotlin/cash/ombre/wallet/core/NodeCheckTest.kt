// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertEquals

class NodeCheckTest {
    private fun report(
        network: Network, nettype: String = network.nettype, genesisHash: String = network.genesisHash,
        height: Long = 5000, targetHeight: Long = 0, isSynchronized: Boolean = true,
    ) = NodeReport(nettype, genesisHash, height, targetHeight, isSynchronized)

    private fun refused(reason: NodeProblem) = NodeVerdict.Refused(reason)

    @Test
    fun `a node of the right network is ready`() {
        for (network in listOf(Network.TESTNET, Network.STAGENET)) {
            for (build in BuildKind.entries) {
                assertEquals(NodeVerdict.Ready, NodeCheck.judge(report(network), network, build))
            }
        }
        val regtest = NodeCheck.judge(report(Network.REGTEST), Network.REGTEST, BuildKind.DEBUG)
        assertEquals(NodeVerdict.Ready, regtest)
    }

    @Test
    fun `no release build uses mainnet's chain before the launch, whatever the node says`() {
        for (nettype in Network.entries.map { it.nettype } + "") {
            for (expected in Network.entries) {
                val verdict = NodeCheck.judge(report(Network.MAINNET, nettype), expected, BuildKind.RELEASE)
                assertEquals(NodeVerdict.Refused::class, verdict::class, "$nettype for $expected")
            }
        }
    }

    @Test
    fun `a node of another network or chain is refused`() {
        for (expected in listOf(Network.TESTNET, Network.STAGENET, Network.REGTEST)) {
            for (other in Network.entries - expected) {
                assertEquals(
                    refused(NodeProblem.OTHER_NETWORK), NodeCheck.judge(report(other), expected, BuildKind.DEBUG),
                )
            }
            for (wrong in listOf(
                report(expected, nettype = "monero"), report(expected, nettype = ""),
                report(expected, nettype = expected.nettype.uppercase()), report(expected, genesisHash = ""),
                report(expected, genesisHash = "0".repeat(64)),
                report(expected, genesisHash = "418015bb9ae982a1975da7d79277c2705727a56894ba0fb246adaabb1f4632e3"),
            )) {
                assertEquals(refused(NodeProblem.OTHER_CHAIN), NodeCheck.judge(wrong, expected, BuildKind.DEBUG))
            }
        }
        assertEquals(
            refused(NodeProblem.NETWORK_NOT_ALLOWED),
            NodeCheck.judge(report(Network.REGTEST), Network.REGTEST, BuildKind.RELEASE),
        )
    }

    @Test
    fun `a node that is catching up says how far it is`() {
        fun judge(height: Long, target: Long) = NodeCheck.judge(
            report(Network.TESTNET, height = height, targetHeight = target, isSynchronized = false), Network.TESTNET,
            BuildKind.RELEASE,
        )
        assertEquals(NodeVerdict.Syncing(100, 5000), judge(100, 5000))
        assertEquals(NodeVerdict.Syncing(100, 100), judge(100, 0))
        assertEquals(NodeVerdict.Syncing(100, 100), judge(100, 99))
        assertEquals(refused(NodeProblem.BAD_ANSWER), judge(0, 5000))
        assertEquals(refused(NodeProblem.BAD_ANSWER), judge(100, -1))
    }
}
