// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A node that the user has added. */
public data class Node(
    val address: NodeAddress,
    /** Only the user can say so, and says no until then. The wallet tells such a node more than others. */
    val isMine: Boolean = false,
)

/** What the user has chosen: the network, the nodes of each network, and a proxy. */
public data class Settings(
    val network: Network = Network.TESTNET,
    private val nodes: Map<Network, NodeList> = emptyMap(),
    /** The proxy for all nodes outside the own network; null for none. */
    val proxy: ProxyAddress? = null,
) {
    /** The nodes of [network], in the order in which they were added, and the one that the wallet uses. */
    public data class NodeList(val all: List<Node> = emptyList(), val chosen: NodeAddress? = null)

    public fun nodesOf(network: Network): NodeList = nodes[network] ?: NodeList()

    /** The node that the wallet uses. */
    public val node: Node? get() = nodesOf(network).run { all.find { it.address == chosen } }

    /** With a node more, or with [node] in the place of the one with the same address. The first one is used at once. */
    public fun with(node: Node): Settings = change { list ->
        val isNew = list.all.none { it.address == node.address }
        val all = if (isNew) list.all + node else list.all.map { if (it.address == node.address) node else it }
        NodeList(all, list.chosen ?: node.address)
    }

    public fun without(address: NodeAddress): Settings = change { list ->
        val all = list.all.filter { it.address != address }
        NodeList(all, if (list.chosen == address) all.firstOrNull()?.address else list.chosen)
    }

    /** With another node in use. It has to be in the list. */
    public fun using(address: NodeAddress): Settings = change { list ->
        if (list.all.any { it.address == address }) list.copy(chosen = address) else list
    }

    private fun change(what: (NodeList) -> NodeList) = copy(nodes = nodes + (network to what(nodesOf(network))))

    public fun toJson(): String = JSON.encodeToString(
        Stored(
            network.nettype, proxy?.toString(),
            nodes.map { (network, list) ->
                val all = list.all.map { StoredNode(it.address.toString(), it.isMine) }
                network.nettype to StoredList(all, list.chosen?.toString())
            }.toMap(),
        ),
    )

    public companion object {
        private val JSON = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        /**
         * Reads what [toJson] wrote. Everything goes through the same checks as what the user types, and what does not
         * pass is left out. So a changed file cannot bring in a network that this build must not use, or plain HTTP to
         * the internet.
         */
        public fun fromJson(text: String, build: BuildKind): Settings {
            val stored = try {
                JSON.decodeFromString<Stored>(text)
            } catch (_: SerializationException) {
                return Settings()
            }
            val networks = Network.entries.filter { it.isAllowedIn(build) }
            return Settings(
                networks.find { it.nettype == stored.network } ?: Settings().network,
                networks.mapNotNull { network ->
                    val list = stored.nodes[network.nettype] ?: return@mapNotNull null
                    fun read(text: String) = (NodeAddress.parse(text, network.rpcPort) as? Outcome.Ok)?.value
                    val all = list.all.mapNotNull { node -> read(node.address)?.let { Node(it, node.isMine) } }
                        .distinctBy { it.address }
                    val chosen = list.chosen?.let(::read).takeIf { address -> all.any { it.address == address } }
                    network to NodeList(all, chosen ?: all.firstOrNull()?.address)
                }.toMap(),
                stored.proxy?.let { (ProxyAddress.parse(it) as? Outcome.Ok)?.value },
            )
        }
    }
}

@Serializable
private class Stored(val network: String, val proxy: String? = null, val nodes: Map<String, StoredList> = emptyMap())

@Serializable
private class StoredList(val all: List<StoredNode> = emptyList(), val chosen: String? = null)

@Serializable
private class StoredNode(val address: String, val isMine: Boolean = false)

/** The settings on the phone. */
public class SettingsFile(private val file: File, private val build: BuildKind) {
    public fun read(): Settings = try {
        Settings.fromJson(file.readText(), build)
    } catch (_: IOException) {   // there is none yet
        Settings()
    }

    @Throws(IOException::class)
    public fun write(settings: Settings): Unit = file.replaceWith(settings.toJson().encodeToByteArray())
}
