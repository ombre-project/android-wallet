// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeProblem
import cash.ombre.wallet.core.NodeVerdict
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class NodeClientTest {
    private fun check(server: TestServer, network: Network = Network.TESTNET, limit: Long = 5000, https: Boolean = false) =
        NodeClient(limitMillis = limit).check(
            node("${if (https) "https" else "http"}://localhost:${server.port}"), network, BuildKind.RELEASE,
        )

    /** A node that answers the first request with [answer]. */
    private fun problemOf(limit: Long = 5000, answer: Socket.() -> Unit): ConnectionProblem {
        val server = TestServer {
            it.request()
            it.answer()
        }
        return server.use { check(it, limit = limit).reason() }
    }

    // ------------------------------------------------------------------ Answers

    @Test
    fun `a good node is asked both questions over one connection`() {
        TestServer { while (true) it.answer(nodeAnswer(it.request() ?: break)) }.use {
            assertEquals(NodeVerdict.Ready, check(it).value())
            assertEquals(1, it.connections.get())
        }
    }

    @Test
    fun `a node may close the connection after every answer`() {
        TestServer { it.answer(nodeAnswer(it.request()!!), "connection: Close\r\n") }.use {
            assertEquals(NodeVerdict.Ready, check(it).value())
            assertEquals(2, it.connections.get())
        }
        TestServer { it.answer(nodeAnswer(it.request()!!)) }.use { assertEquals(NodeVerdict.Ready, check(it).value()) }
    }

    @Test
    fun `other ways to send an answer`() {
        val ways = listOf<Socket.(String) -> Unit>(
            { write("HTTP/1.0 200 OK\r\n\r\n$it") },
            { write("HTTP/1.1 200\nCONTENT-LENGTH:${it.length}\n\n$it") },
            { write("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 Ok\r\nContent-Length: ${it.length}\r\n\r\n$it") },
            { text ->
                write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: gzip, Chunked\r\n\r\n")
                for (part in text.chunked(7)) write("${part.length.toString(16)};x=y\r\n$part\r\n")
                write("0\r\nMore: fields\r\n\r\n")
            },
        )
        for ((number, way) in ways.withIndex()) {
            TestServer { it.way(nodeAnswer(it.request()!!)) }.use {
                assertEquals(NodeVerdict.Ready, check(it).value(), "way $number")
            }
        }
    }

    @Test
    fun `the answers are judged by the rules of the core`() {
        fun verdict(network: Network, expected: Network, height: Long = 5000, target: Long = 0, isReady: Boolean = true) =
            TestServer { while (true) it.answer(nodeAnswer(it.request() ?: break, network, height, target, isReady)) }
                .use { check(it, expected).value() }

        assertEquals(NodeVerdict.Refused(NodeProblem.OTHER_NETWORK), verdict(Network.STAGENET, Network.TESTNET))
        assertEquals(NodeVerdict.Syncing(7, 5000), verdict(Network.STAGENET, Network.STAGENET, 7, 5000, false))
        assertEquals(NodeVerdict.Refused(NodeProblem.BAD_ANSWER), verdict(Network.TESTNET, Network.TESTNET, 0))
    }

    @Test
    fun `a network that this build may not use is not even asked for`() {
        TestServer { fail("asked") }.use {
            for (network in listOf(Network.MAINNET, Network.REGTEST)) {
                assertEquals(NodeVerdict.Refused(NodeProblem.NETWORK_NOT_ALLOWED), check(it, network).value())
            }
            assertEquals(0, it.connections.get())
        }
    }

    @Test
    fun `what is no answer of a node`() {
        assertEquals(ConnectionProblem.LOGIN, problemOf { answer("", "WWW-authenticate: Digest\r\n", "401 Unauthorized") })
        val answers = listOf<Socket.() -> Unit>(
            { answer("", "Location: http://localhost:1/\r\n", "302 Found") }, { answer("", status = "404 Not Found") },
            { answer(nodeAnswer("get_info"), status = "500 Oh") }, { answer("<html></html>") }, { answer("") }, { answer("{}") },
            { answer("null") }, { answer("""{"result":{}}""") }, { answer("""{"result":7}""") }, { answer(nodeAnswer("?")) },
            { answer(nodeAnswer("get_info").replace("5000", "\"many\"")) },
            { answer(nodeAnswer("get_info").replace("5000", "99999999999999999999")) },
            { answer("[".repeat(100_000)) }, { answer("""{"x":""".repeat(20_000)) },
            { write("HTTP/1.1 200 Ok\r\nContent-Length: -5\r\n\r\n") }, { write("HTTP/1.1 200 Ok\r\nContent-Length: x\r\n\r\n") },
            { write("HTTP/1.1 200 Ok\r\nContent-Length: 999999999\r\n\r\n") }, { write("HTTP/2 200\r\n\r\n") }, { write("\r\n") },
            { write("SSH-2.0-OpenSSH_10.0\r\n") }, { write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n") },
            { write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n") },
            { write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\n") },
            { while (true) write("HTTP/1.1 200 Ok\r\n") }, { while (true) write("a".repeat(1000)) },
            { write("HTTP/1.1 200 Ok\r\n\r\n"); while (true) write(" ".repeat(1000)) },
            { write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: chunked\r\n\r\n"); while (true) write("3e8\r\n${" ".repeat(1000)}\r\n") },
            { write("HTTP/1.1 200 Ok\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n"); while (true) write("a: b\r\n") },
        )
        for ((number, answer) in answers.withIndex()) {
            assertEquals(ConnectionProblem.NOT_A_NODE, problemOf(answer = answer), "answer $number")
        }
    }

    @Test
    fun `an answer that breaks off`() {
        for (part in listOf("", "HTT", "HTTP/1.1 200 Ok\r\nContent-Length: 50\r\n\r\n{")) {
            val problem = problemOf { write(part) }
            assertTrue(problem == ConnectionProblem.UNREACHABLE || problem == ConnectionProblem.NOT_A_NODE, "$problem")
        }
        val port = TestServer { }.use { it.port }
        val nobody = NodeClient(limitMillis = 5000).check(node("http://127.0.0.1:$port"), Network.TESTNET, BuildKind.RELEASE)
        assertEquals(ConnectionProblem.UNREACHABLE, nobody.reason())
    }

    @Test
    fun `nobody can keep the wallet waiting`() {
        val begin = System.nanoTime()
        assertEquals(ConnectionProblem.TIMEOUT, problemOf(300) { Thread.sleep(5000) })
        assertEquals(ConnectionProblem.TIMEOUT, problemOf(300) { for (c in "HTTP/1.1 200 Ok\r\n") { Thread.sleep(100); write("$c") } })
        for (drip in listOf("", "\u0016\u0003\u0003\u0040\u0000")) {   // the beginning of a TLS record that never ends
            TestServer { socket -> while (true) { socket.write(drip); Thread.sleep(50) } }.use {
                assertEquals(ConnectionProblem.TIMEOUT, check(it, limit = 300, https = true).reason())
            }
        }
        assertTrue(System.nanoTime() - begin < 4_000_000_000)
    }

    @Test
    fun `the end of the time is never taken for something else`() {
        TestServer { it.waitForTheEnd() }.use { server ->   // two clocks are at work here, so this is worth many tries
            repeat(200) { assertEquals(ConnectionProblem.TIMEOUT, check(server, limit = 5).reason(), "try $it") }
        }
        // Nobody accepts connections here, and as soon as two are waiting, the computer does not answer any more.
        val full = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val waiting = List(2) { Socket(full.inetAddress, full.localPort) }
        val client = NodeClient(limitMillis = 100)
        repeat(20) {
            val result = client.check(node("http://127.0.0.1:${full.localPort}"), Network.TESTNET, BuildKind.RELEASE)
            assertEquals(ConnectionProblem.TIMEOUT, result.reason(), "connection $it")
        }
        waiting.forEach { it.close() }
        full.close()
    }

    // ------------------------------------------------------------------ HTTPS

    /** Certificates for [names], and a client that trusts them. */
    private class Certificate(vararg names: String) {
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

        fun server() = TestServer(context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            while (true) it.answer(nodeAnswer(it.request() ?: break))
        }

        val client get() = context.socketFactory!!
    }

    @Test
    fun `HTTPS needs a certificate for this very address`() {
        fun check(host: String, server: TestServer, certificate: Certificate?) =
            (if (certificate == null) NodeClient() else NodeClient(tls = certificate.client))
                .check(node("https://$host:${server.port}"), Network.TESTNET, BuildKind.RELEASE)

        val good = Certificate("dns:localhost", "ip:127.0.0.1")
        good.server().use { server ->
            assertEquals(NodeVerdict.Ready, check("localhost", server, good).value())
            assertEquals(NodeVerdict.Ready, check("127.0.0.1", server, good).value())
            assertEquals(ConnectionProblem.CERTIFICATE, check("localhost", server, null).reason(), "nobody vouches for it")
        }
        val other = Certificate("dns:node.example.org", "ip:127.0.0.2")
        other.server().use { server ->
            assertEquals(ConnectionProblem.CERTIFICATE, check("localhost", server, other).reason(), "another name")
            assertEquals(ConnectionProblem.CERTIFICATE, check("127.0.0.1", server, other).reason(), "another address")
        }
        TestServer { it.answer("", status = "400 Bad Request") }.use { server ->
            assertEquals(ConnectionProblem.NO_HTTPS, check("localhost", server, null).reason(), "only plain HTTP")
        }
        TestServer {
            it.getInputStream().read()
            it.setSoLinger(true, 0)   // the end is a reset now, no goodbye
        }.use { server -> assertEquals(ConnectionProblem.UNREACHABLE, check("localhost", server, null).reason(), "it breaks off") }
    }

    // ------------------------------------------------------------------ Proxy and own network

    /** A SOCKS5 proxy that writes down where it is asked to connect to. After that, it plays the node itself. */
    private fun proxy(asked: MutableList<String>, code: Int = 0, talk: (Socket) -> Socket = { it }) = TestServer { socket ->
        val input = DataInputStream(socket.getInputStream())
        assertEquals(listOf<Byte>(5, 1, 0), List(3) { input.readByte() })
        socket.getOutputStream().write(byteArrayOf(5, 0))
        assertEquals(listOf<Byte>(5, 1, 0), List(3) { input.readByte() })
        val host = when (val type = input.readByte().toInt()) {
            1 -> List(4) { input.readUnsignedByte() }.joinToString(".")
            3 -> "name " + ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.decodeToString()
            4 -> List(8) { input.readUnsignedShort().toString(16) }.joinToString(":")
            else -> "type $type"
        }
        asked.add("$host ${input.readUnsignedShort()}")
        val own = listOf(byteArrayOf(1, 0, 0, 0, 0), byteArrayOf(3, 2, 'x'.code.toByte(), 'y'.code.toByte()), byteArrayOf(4) + ByteArray(16))
        socket.getOutputStream().write(byteArrayOf(5, code.toByte(), 0) + own[asked.size % 3] + byteArrayOf(0, 1))
        if (code == 0) talk(socket).run { while (true) answer(nodeAnswer(request() ?: break)) }
    }

    private fun checkThrough(proxy: TestServer, node: String, tls: SSLSocketFactory = plainTls) =
        NodeClient(ProxyAddress.parse("127.0.0.1:${proxy.port}").value(), tls, 5000).check(node(node), Network.TESTNET, BuildKind.RELEASE)

    private val plainTls = SSLSocketFactory.getDefault() as SSLSocketFactory
    private val onion = "a".repeat(55) + "7.onion"

    @Test
    fun `the proxy gets the name of the node`() {
        val asked = ArrayList<String>()
        proxy(asked).use { assertEquals(NodeVerdict.Ready, checkThrough(it, "http://$onion:80").value()) }
        val certificate = Certificate("dns:node.example.org", "ip:8.8.4.4", "ip:2001:db8::7")
        val secure = proxy(asked) { (certificate.client.createSocket(it, null, 0, true) as SSLSocket).apply { useClientMode = false } }
        secure.use {
            for (node in listOf("node.example.org:443", "8.8.4.4:300", "[2001:db8::7]:5")) {
                assertEquals(NodeVerdict.Ready, checkThrough(it, node, certificate.client).value(), node)
            }
            assertEquals(ConnectionProblem.CERTIFICATE, checkThrough(it, "other.example.org:443", certificate.client).reason())
        }
        val names = listOf("name $onion 80", "name node.example.org 443", "8.8.4.4 300", "2001:db8:0:0:0:0:0:7 5", "name other.example.org 443")
        assertEquals(names, asked)
    }

    @Test
    fun `nodes on this phone and in the own network do not go through the proxy`() {
        val asked = ArrayList<String>()
        TestServer { while (true) it.answer(nodeAnswer(it.request() ?: break)) }.use { server ->
            proxy(asked).use { assertEquals(NodeVerdict.Ready, checkThrough(it, "localhost:${server.port}").value()) }
        }
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `a proxy that does not work`() {
        for (code in 1..8) proxy(ArrayList(), code).use {
            assertEquals(ConnectionProblem.UNREACHABLE, checkThrough(it, onion).reason(), "code $code")
        }
        for (bytes in listOf(byteArrayOf(), byteArrayOf(5), byteArrayOf(4, 0), byteArrayOf(5, 2), byteArrayOf(5, -1), "HTTP/1.1".encodeToByteArray(),
            byteArrayOf(5, 0, 4), byteArrayOf(5, 0, 5, 0, 0, 7), byteArrayOf(5, 0, 5, 0, 0, 1, 0))) {
            TestServer { it.getOutputStream().write(bytes); it.waitForTheEnd() }.use {
                val problem = NodeClient(ProxyAddress.parse("127.0.0.1:${it.port}").value(), plainTls, 500)
                    .check(node(onion), Network.TESTNET, BuildKind.RELEASE).reason()
                assertTrue(problem == ConnectionProblem.PROXY || problem == ConnectionProblem.TIMEOUT, bytes.contentToString())
            }
        }
        val gone = TestServer { }.apply { close() }
        assertEquals(ConnectionProblem.PROXY, checkThrough(gone, onion).reason())
        val nobody = NodeClient().check(node(onion), Network.TESTNET, BuildKind.RELEASE)
        assertEquals(ConnectionProblem.NO_PROXY, nobody.reason())
    }

    /** What the connector says to [node], if its name leads to [addresses]; null if it connects. */
    private fun connect(node: String, addresses: List<String>, isAllowed: Boolean = true): ConnectionProblem? {
        val connector = Connector(null, plainTls, { isAllowed }) { name ->
            assertTrue(addresses.isNotEmpty(), "$name was looked up")
            addresses.map(InetAddress::getByName)
        }
        val deadline = Deadline(300)
        return try {
            connector.connect(node(node), deadline).close()
            null
        } catch (e: IOException) {
            problemOf(e, deadline)
        } finally {
            deadline.close()
        }
    }

    @Test
    fun `a name of the own network has to lead into it`() = TestServer { }.use { server ->
        for (name in listOf("nas", "nas.local", "nas.lan", "nas.internal", "nas.home.arpa", "localhost")) {
            assertEquals(ConnectionProblem.NOT_OWN_NETWORK, connect("http://$name", listOf("8.8.8.8", "2001:db8::1")), name)
            assertEquals(ConnectionProblem.NOT_OWN_NETWORK, connect("https://$name", listOf("8.8.8.8")), name)
            // The one address that is allowed is used, wherever it stands in the list.
            assertEquals(null, connect("http://$name:${server.port}", listOf("8.8.8.8", "127.0.0.1", "0.0.0.0")), name)
        }
        assertEquals(ConnectionProblem.NOT_OWN_NETWORK, connect("http://localhost", listOf("192.168.1.10")))
        assertEquals(ConnectionProblem.NAME, connectUnknown("http://nas.local"))
    }

    private fun connectUnknown(node: String): ConnectionProblem {
        val connector = Connector(null, plainTls, { true }) { throw UnknownHostException(it) }
        return Deadline(300).use { deadline ->
            problemOf(assertFailsWith<IOException> { connector.connect(node(node), deadline) }, deadline)
        }
    }

    @Test
    fun `Android's permission for the own network`() = TestServer { }.use { server ->
        for (node in listOf("http://192.168.1.10", "https://10.0.0.1", "http://[fd00::1]", "http://nas.local", "nas")) {
            assertEquals(ConnectionProblem.PERMISSION, connect(node, emptyList(), isAllowed = false), "$node, without asking for its address")
        }
        assertEquals(ConnectionProblem.PERMISSION, connect("https://node.example.org", listOf("192.168.1.10"), isAllowed = false))
        for (node in listOf("http://127.0.0.1:${server.port}", "http://localhost:${server.port}")) {
            assertEquals(null, connect(node, listOf("127.0.0.1"), isAllowed = false), "this phone needs none")
        }
        // Of several addresses, the one that needs no permission is used without it.
        assertEquals(null, connect("http://localhost:${server.port}", listOf("127.0.0.1"), isAllowed = false))
    }
}
