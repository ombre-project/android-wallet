// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.fail

internal fun <T> Outcome<T, *>.value(): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Bad -> fail("refused: $reason")
}

internal fun <E> Outcome<*, E>.reason(): E = when (this) {
    is Outcome.Ok -> fail("accepted: $value")
    is Outcome.Bad -> reason
}

internal fun node(text: String): NodeAddress = NodeAddress.parse(text, Network.TESTNET.rpcPort).value()

internal fun temporaryFolder() = Files.createTempDirectory("ombre").toFile().apply { deleteOnExit() }

/** A server on this computer. [handle] gets every connection, each in a thread of its own. */
internal class TestServer(
    private val listener: ServerSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")),
    private val handle: (Socket) -> Unit,
) : Closeable {
    val port: Int = listener.localPort
    val connections = AtomicInteger()

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (_: IOException) {
                    break
                }
                connections.incrementAndGet()
                thread(isDaemon = true) {
                    try {
                        socket.use(handle)
                    } catch (_: IOException) {
                        // the other side has gone
                    }
                }
            }
        }
    }

    override fun close() = listener.close()
}

/** The body of the next request; null if there is none. */
internal fun Socket.request(): String? {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
        val byte = getInputStream().read()
        if (byte < 0) return null
        head.append(byte.toChar())
    }
    val size = Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt()
    return ByteArray(size) { getInputStream().read().toByte() }.decodeToString()
}

/** Reads until the other side closes the connection. */
internal fun Socket.waitForTheEnd() {
    while (getInputStream().read() >= 0) continue
}

internal fun Socket.write(text: String) = getOutputStream().write(text.encodeToByteArray())

internal fun Socket.answer(body: String, fields: String = "", status: String = "200 Ok") =
    write("HTTP/1.1 $status\r\n${fields}Content-Length: ${body.encodeToByteArray().size}\r\n\r\n$body")

/** What an Ombre node of [network] says to [question]. */
internal fun nodeAnswer(
    question: String, network: Network = Network.TESTNET, height: Long = 5000, target: Long = 0, isReady: Boolean = true,
): String = when {
    "get_info" in question ->
        """{"id":"0","jsonrpc":"2.0","result":{"nettype":"${network.nettype}","height":$height,"version":"2.0.0-release",
            "target_height":$target,"synchronized":$isReady,"status":"OK","top_block_hash":"${"00".repeat(32)}"}}"""
    "on_get_block_hash" in question && "[0]" in question ->
        """{"id":"0","jsonrpc":"2.0","result":"${network.genesisHash}"}"""
    else -> """{"error":{"code":-32601,"message":"Method not found"},"id":"0","jsonrpc":"2.0"}"""
}

/** Certificates for [names], and a client that trusts them. */
internal class Certificate(vararg names: String) {
    private val file = File(temporaryFolder(), "test.p12")
    private val context: SSLContext

    init {
        val keytool = ProcessBuilder(
            System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-keyalg", "EC", "-dname", "CN=test",
            "-ext", "san=" + names.joinToString(","), "-storetype", "PKCS12", "-keystore", file.path, "-storepass", "only-a-test",
        ).redirectErrorStream(true).start()
        val output = keytool.inputStream.readBytes().decodeToString()
        assertEquals(0, keytool.waitFor(), output)
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, "only-a-test".toCharArray()) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, "only-a-test".toCharArray())
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("test", store.getCertificate(store.aliases().nextElement()))
        })
        context = SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, trust.trustManagers, null)
    }

    /** A node with HTTPS, unless [handle] does something else. */
    fun server(handle: (Socket) -> Unit = { while (true) it.answer(nodeAnswer(it.request() ?: break)) }) =
        TestServer(context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")), handle)

    val client get() = context.socketFactory!!
}
