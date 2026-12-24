// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** What a node says about itself, in its answer to `get_info` and for the hash of block 0. */
public class NodeReport(
    public val nettype: String,
    public val genesisHash: String,
    /** The number of blocks that the node has. */
    public val height: Long,
    /** The number of blocks that the node is on its way to, or 0 when it has them all. */
    public val targetHeight: Long,
    public val isSynchronized: Boolean,
)

/** Whether the app may use a node, before it asks the node for anything else. */
public sealed interface NodeVerdict {
    public data object Ready : NodeVerdict

    /** The right chain, but the node has not got all of it yet. */
    public data class Syncing(public val height: Long, public val targetHeight: Long) : NodeVerdict

    public data class Refused(public val reason: NodeProblem) : NodeVerdict
}

public enum class NodeProblem {
    /** This build may not use the wallet's network. */
    NETWORK_NOT_ALLOWED,

    /** The node is on another network of Ombre. */
    OTHER_NETWORK,

    /** The node is not one of Ombre's, or its chain begins with another block. */
    OTHER_CHAIN,

    /** The node's numbers make no sense. */
    BAD_ANSWER,
}

/**
 * Finds a node that was chosen by mistake: one of another network or coin, or one that is still catching up. It does
 * not find a node that lies. Against that, the wallet library checks what a node sends, and nothing here replaces it.
 */
public object NodeCheck {
    public fun judge(report: NodeReport, expected: Network, build: BuildKind): NodeVerdict {
        val claimed = Network.entries.find { it.nettype == report.nettype }
        return when {
            !expected.isAllowedIn(build) -> NodeVerdict.Refused(NodeProblem.NETWORK_NOT_ALLOWED)
            claimed == null -> NodeVerdict.Refused(NodeProblem.OTHER_CHAIN)
            claimed != expected -> NodeVerdict.Refused(NodeProblem.OTHER_NETWORK)
            report.genesisHash != expected.genesisHash -> NodeVerdict.Refused(NodeProblem.OTHER_CHAIN)
            report.height < 1 || report.targetHeight < 0 -> NodeVerdict.Refused(NodeProblem.BAD_ANSWER)
            !report.isSynchronized -> NodeVerdict.Syncing(report.height, maxOf(report.height, report.targetHeight))
            else -> NodeVerdict.Ready
        }
    }
}
