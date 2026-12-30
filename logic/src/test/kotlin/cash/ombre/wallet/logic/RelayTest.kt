// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.io.IOException
import java.net.ConnectException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The tests play the wallet library, which speaks plain HTTP with the relay. */
class RelayTest {
    /** What the library does to reach a node at [Relay.address]. */
    private fun Relay.open(): Socket = address.split(':').let { (host, port) -> Socket(host, port.toInt()) }
        .apply { soTimeout = 10_000 }

    private fun Socket.ask(body: String = "get_info") =
        write("POST /json_rpc HTTP/1.1\r\nHost: 127.1.2.3\r\nContent-Length: ${body.length}\r\n\r\n$body")

    /** Everything up to [ending]. */
    private fun Socket.readTo(ending: String): String {
        val text = StringBuilder()
        while (!text.endsWith(ending)) text.append(getInputStream().read().also { assertTrue(it >= 0, "after: $text") }.toChar())
        return text.toString()
    }

    /** Whether the relay ends the connection without another byte. */
    private fun Socket.hasEnded(): Boolean = try {
        getInputStream().read() < 0
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    /** The relay notices some things a moment after the library. */
    private fun assertProblem(expected: ConnectionProblem?, relay: Relay) {
        val end = System.nanoTime() + 5_000_000_000
        while (relay.problem != expected && System.nanoTime() < end) Thread.sleep(5)
        assertEquals(expected, relay.problem)
    }

    /** What the relay says after the library has asked for something and got no answer. */
    private fun Relay.problemOfOneRequest(): ConnectionProblem? = use {
        open().use {
            it.ask()
            assertTrue(it.hasEnded())
        }
        problem
    }

    @Test
    fun `requests and answers get through as they are, but with the name of the node`() {
        val bytes = ByteArray(200_000) { (it * 7).toByte() }
        val heads = ArrayList<String>()
        val node = TestServer {
            repeat(3) { number ->
                heads.add(it.readTo("\r\n\r\n"))
                val body = ByteArray(if (number == 1) 0 else bytes.size) { _ -> it.getInputStream().read().toByte() }
                assertContentEquals(if (number == 1) ByteArray(0) else bytes, body)
                it.getOutputStream().write("answer $number;".encodeToByteArray() + bytes)
            }
            it.waitForTheEnd()
        }
        node.use {
            Relay(node("http://localhost:${node.port}")).use { relay ->
                val library = relay.open()
                for (number in 0..2) {
                    val fields = if (number == 1) "" else "content-length: ${bytes.size}\r\n"
                    library.write("POST /getblocks.bin HTTP/1.1\r\nHOST:127.1.2.3\r\n${fields}X-Y: z:Host: é\r\n\r\n")
                    if (number != 1) library.getOutputStream().write(bytes)
                    assertEquals("answer $number;", library.readTo(";"))
                    assertContentEquals(bytes, ByteArray(bytes.size) { library.getInputStream().read().toByte() })
                    assertNull(relay.problem)
                }
                library.close()
            }
        }
        val length = "content-length: ${bytes.size}\r\n"
        assertEquals(1, node.connections.get())
        assertEquals(
            listOf(length, "", length).map {
                "POST /getblocks.bin HTTP/1.1\r\nHost: localhost:${node.port}\r\n${it}X-Y: z:Host: Ã©\r\n\r\n"
            },
            heads,
        )
    }

    @Test
    fun `an attempt with TLS ends, and the node hears nothing of it`() {
        TestServer { }.use { node ->
            Relay(node("http://localhost:${node.port}")).use { relay ->
                relay.open().use {
                    it.getOutputStream().write(byteArrayOf(22, 3, 1, 2, 0, 1, 0))
                    assertTrue(it.hasEnded())
                }
                relay.open().close()
                assertNull(relay.problem)
                assertEquals(0, node.connections.get())
            }
        }
    }

    @Test
    fun `the end of a connection gets through in both directions`() {
        val hasEnded = CountDownLatch(1)
        val node = TestServer {
            it.request()
            it.answer("one")
            if (it.request() == null) hasEnded.countDown()   // otherwise the node closes the connection
        }
        node.use {
            Relay(node("http://localhost:${node.port}")).use { relay ->
                relay.open().use {
                    it.ask()
                    it.readTo("one")
                    assertNull(relay.problem)
                    it.ask()
                    assertTrue(it.hasEnded())
                }
                assertProblem(ConnectionProblem.UNREACHABLE, relay)
                relay.open().use {
                    it.ask()
                    it.readTo("one")
                    assertNull(relay.problem, "the new connection is good")
                }
                hasEnded.await()
                assertProblem(null, relay)
            }
        }
    }

    @Test
    fun `without a valid certificate, not a word gets to the node`() {
        val certificate = Certificate("dns:localhost")
        certificate.server().use { node ->
            fun relay(host: String, tls: SSLSocketFactory) = Relay(node("https://$host:${node.port}"), tls = tls)
            relay("localhost", certificate.client).use { relay ->
                relay.open().use {
                    it.ask()
                    it.readTo("\"status\":\"OK\"")
                }
            }
            val system = SSLSocketFactory.getDefault() as SSLSocketFactory
            assertEquals(ConnectionProblem.CERTIFICATE, relay("localhost", system).problemOfOneRequest(), "nobody vouches for it")
            assertEquals(ConnectionProblem.CERTIFICATE, relay("127.0.0.1", certificate.client).problemOfOneRequest(), "another name")
        }
        val heard = StringBuffer()
        TestServer { while (true) heard.append(it.getInputStream().read().also { byte -> if (byte < 0) return@TestServer }.toChar()) }.use {
            assertEquals(ConnectionProblem.TIMEOUT, Relay(node("https://localhost:${it.port}"), limitMillis = 300).problemOfOneRequest())
        }
        assertEquals(22, heard[0].code, "the beginning of TLS")
        assertTrue("json" !in heard && "get_info" !in heard)
    }

    @Test
    fun `it says why there is no connection`() {
        val gone = TestServer { }.use { it.port }
        assertEquals(ConnectionProblem.UNREACHABLE, Relay(node("http://localhost:$gone")).problemOfOneRequest())
        assertEquals(ConnectionProblem.NO_PROXY, Relay(node("${"a".repeat(55)}7.onion")).problemOfOneRequest())
        val proxy = ProxyAddress.parse("127.0.0.1:$gone").value()
        assertEquals(ConnectionProblem.PROXY, Relay(node("https://node.example.org"), proxy).problemOfOneRequest())
        val refused = Relay(node("http://192.168.1.10")) { false }
        assertEquals(ConnectionProblem.PERMISSION, refused.problemOfOneRequest())
        TestServer { it.answer("", status = "400 Bad Request") }.use {
            assertEquals(ConnectionProblem.NO_HTTPS, Relay(node("https://localhost:${it.port}")).problemOfOneRequest())
        }
        TestServer { it.request() }.use {
            Relay(node("http://localhost:${it.port}")).use { relay ->
                relay.open().use { library ->
                    library.ask()
                    assertTrue(library.hasEnded())
                }
                assertProblem(ConnectionProblem.UNREACHABLE, relay)
            }
        }
    }

    @Test
    fun `a connection on which nothing happens any more ends`() {
        val pause = 120L
        TestServer {
            it.request()
            repeat(8) { _ -> Thread.sleep(pause); it.write("x") }   // slow, but alive
            it.request()
            it.waitForTheEnd()
        }.use { node ->
            Relay(node("http://localhost:${node.port}"), silenceMillis = 5 * pause).use { relay ->
                relay.open().use {
                    it.ask()
                    it.readTo("x".repeat(8))
                    assertNull(relay.problem)
                    it.ask()
                    val begin = System.nanoTime()
                    assertTrue(it.hasEnded())
                    assertTrue(System.nanoTime() - begin in 400_000_000..4_000_000_000)
                }
                assertProblem(ConnectionProblem.TIMEOUT, relay)
            }
        }
    }

    @Test
    fun `cut frees whoever waits, and close ends everything`() {
        TestServer { it.request(); it.waitForTheEnd() }.use { node ->
            val relay = Relay(node("http://localhost:${node.port}"))
            repeat(2) {
                val library = relay.open()
                library.ask()
                while (node.connections.get() <= it) Thread.sleep(1)
                thread { Thread.sleep(50); relay.cut() }
                assertTrue(library.hasEnded())
                assertNull(relay.problem, "nothing is wrong with the node")
            }
            val library = relay.open()
            library.ask()
            relay.close()
            assertTrue(library.hasEnded())
            try {
                assertTrue(relay.open().use { it.hasEnded() })   // for a moment, somebody can still get in
            } catch (_: ConnectException) {
                // that is how it is afterwards
            }
            relay.close()
            relay.cut()
        }
        // A connection that is being made when somebody cuts it does not come back later.
        TestServer { it.waitForTheEnd() }.use { slow ->
            Relay(node("https://localhost:${slow.port}"), limitMillis = 300).use { relay ->
                val library = relay.open()
                library.ask()
                while (slow.connections.get() == 0) Thread.sleep(1)
                relay.cut()
                assertTrue(library.hasEnded())
                Thread.sleep(500)
                assertNull(relay.problem)
            }
        }
    }

    @Test
    fun `a node that is ready only after the cut does not hear what was wanted`() {
        val isCut = CountDownLatch(1)
        val heard = CompletableFuture<String?>()
        val certificate = Certificate("dns:localhost")
        certificate.server {
            isCut.await()
            heard.complete(try {
                it.request()   // the handshake is a part of this
            } catch (_: IOException) {
                null
            })
        }.use { node ->
            Relay(node("https://localhost:${node.port}"), tls = certificate.client).use { relay ->
                relay.open().use {
                    it.ask("a payment")
                    while (node.connections.get() == 0) Thread.sleep(1)
                    relay.cut()
                    assertTrue(it.hasEnded())
                }
                isCut.countDown()
                assertNull(heard.get(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `what is no request ends the connection`() {
        val heard = StringBuffer()
        TestServer { while (true) heard.append(it.getInputStream().read().also { byte -> if (byte < 0) return@TestServer }.toChar()) }.use { node ->
            Relay(node("http://localhost:${node.port}")).use { relay ->
                for (text in listOf("a".repeat(10_000), "GET / HTTP/1.1\r\nContent-Length: many\r\n\r\n", "a: b\r\n".repeat(2000))) {
                    relay.open().use {
                        it.write(text)
                        assertTrue(it.hasEnded(), text.take(50))
                    }
                }
            }
        }
        assertEquals("", heard.toString())
    }

    @Test
    fun `nobody finds it, and nobody can fill it up`() {
        TestServer { it.waitForTheEnd() }.use { node ->
            val relays = List(20) { Relay(node("http://localhost:${node.port}")) }
            val hosts = relays.map { it.address.substringBefore(':') }
            assertEquals(20, hosts.toSet().size)
            for (host in hosts) {
                val parts = host.split('.').map { it.toInt() }
                assertTrue(parts.size == 4 && parts[0] == 127 && parts.all { it in 1..254 }, host)
                assertNotEquals("127.0.0.1", host)
            }
            val relay = relays[0]
            assertFailsWith<ConnectException> { Socket("127.0.0.1", relay.address.substringAfter(':').toInt()) }
            val others = List(4) { relay.open().apply { ask() } }
            while (node.connections.get() < 4) Thread.sleep(1)
            assertTrue(relay.open().use { it.hasEnded() }, "one too many")
            assertEquals(4, node.connections.get())
            others[0].close()
            val end = System.nanoTime() + 5_000_000_000
            while (node.connections.get() < 5 && System.nanoTime() < end) relay.open().use { it.ask(); Thread.sleep(20) }
            assertTrue(node.connections.get() >= 5, "there is room again")
            relays.forEach { it.close() }
        }
    }

    @Test
    fun `through a proxy, the node gets its own name`() {
        val asked = ArrayList<String>()
        val onion = "a".repeat(55) + "7.onion"
        TestServer { socket ->
            val input = socket.getInputStream()
            repeat(3) { input.read() }
            socket.getOutputStream().write(byteArrayOf(5, 0))
            repeat(4) { input.read() }
            asked.add(String(CharArray(input.read()) { input.read().toChar() }))
            repeat(2) { input.read() }
            socket.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            asked.add(socket.readTo("\r\n\r\n").lines()[1])
            socket.answer("good")
        }.use { proxy ->
            Relay(node("http://$onion:29744"), ProxyAddress.parse("127.0.0.1:${proxy.port}").value()).use { relay ->
                relay.open().use {
                    it.ask("")
                    it.readTo("good")
                }
            }
        }
        assertEquals(listOf(onion, "Host: $onion:29744"), asked)
    }
}
