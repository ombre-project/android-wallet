// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeCheck
import cash.ombre.wallet.core.NodeProblem
import cash.ombre.wallet.core.NodeReport
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import java.io.IOException
import javax.net.ssl.SSLSocketFactory
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Asks a node who it is, and lets [NodeCheck] judge the answer. */
public class NodeClient(
    /** For every node outside the own network. */
    private val proxy: ProxyAddress? = null,
    private val tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    /** All steps together have to be done within this time. Tor takes longer. */
    private val limitMillis: Long = if (proxy == null) 20_000 else 60_000,
    /** Whether Android lets the app reach other devices in the own network. */
    private val mayUseOwnNetwork: () -> Boolean = { true },
) {
    /** It waits for the network, so it is not for the main thread. */
    public fun check(node: NodeAddress, expected: Network, build: BuildKind): Outcome<NodeVerdict, ConnectionProblem> {
        if (!expected.isAllowedIn(build)) return Outcome.Ok(NodeVerdict.Refused(NodeProblem.NETWORK_NOT_ALLOWED))
        val connector = Connector(proxy, tls, mayUseOwnNetwork)
        val deadline = Deadline(limitMillis)
        return try {
            HttpConnection("${node.hostText}:${node.port}") { connector.connect(node, deadline) }.use { http ->
                val info = JSON.decodeFromString<InfoReply>(http.post(PATH, question("get_info", "{}"))).result
                val hash = JSON.decodeFromString<HashReply>(http.post(PATH, question("on_get_block_hash", "[0]"))).result
                val report = NodeReport(info.nettype, hash, info.height, info.targetHeight, info.isSynchronized)
                Outcome.Ok(NodeCheck.judge(report, expected, build))
            }
        } catch (e: IOException) {
            Outcome.Bad(problemOf(e, deadline))
        } catch (_: SerializationException) {
            Outcome.Bad(ConnectionProblem.NOT_A_NODE)
        } catch (_: SecurityException) {   // Android variants let users take the network away from an app
            Outcome.Bad(ConnectionProblem.UNREACHABLE)
        } finally {
            deadline.close()
        }
    }

    private fun question(method: String, params: String) =
        """{"jsonrpc":"2.0","id":"0","method":"$method","params":$params}"""

    private companion object {
        const val PATH = "/json_rpc"
        val JSON = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
private class InfoReply(val result: Info)

/** The part of a node's answer to `get_info` that matters here. */
@Serializable
private class Info(
    val nettype: String,
    val height: Long,
    @SerialName("target_height") val targetHeight: Long,
    @SerialName("synchronized") val isSynchronized: Boolean,
)

@Serializable
private class HashReply(val result: String)
