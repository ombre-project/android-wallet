// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * The way of the wallet library to a node.
 *
 * The library could connect by itself, but not by the rules of this app: it takes any certificate, and if HTTPS does
 * not work, it goes on with plain HTTP. So it gets the address of this relay on the phone itself, and speaks plain HTTP
 * with it. The connection to the node is a matter of [Connector], as with [NodeClient]. The library never looks up a
 * name, and never sends a byte into a network.
 *
 * The relay lasts until [close]. It opens a connection to the node only when the library wants one.
 */
public class Relay(
    private val node: NodeAddress,
    /** For every node outside the own network. */
    proxy: ProxyAddress? = null,
    tls: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
    /** A connection to the node has to be there within this time. Tor takes longer. */
    private val limitMillis: Long = if (proxy == null) 20_000 else 60_000,
    /** A connection on which nothing has happened for so long ends. The library opens a new one when it needs one. */
    private val silenceMillis: Long = 90_000,
    /** Whether Android lets the app reach other devices in the own network. */
    mayUseOwnNetwork: () -> Boolean = { true },
) : Closeable {
    private val connector = Connector(proxy, tls, mayUseOwnNetwork)

    /**
     * Every app on the phone can connect to 127.0.0.1 and try all ports. This is one of 16 million other addresses that
     * lead to the phone itself, and since Android 10, no app can see which ones others use. So nobody finds the relay.
     */
    private val listener = ServerSocket(0, MOST_LINKS, InetAddress.getByAddress(loopback()))
    private val links = HashSet<Link>()   // also the lock for itself, for isClosed and for current
    private var isClosed = false
    private var current: ConnectionProblem? = null

    /** What the library takes as the address of the node, such as `127.93.14.201:41234`. */
    public val address: String = "${listener.inetAddress.hostAddress}:${listener.localPort}"

    /** Why there is no connection to the node. Null while there is one, and as long as nobody has wanted one. */
    public val problem: ConnectionProblem? get() = synchronized(links) { current }

    init {
        thread(isDaemon = true, name = "relay") { listen() }
    }

    /** Ends the connection to the node, whatever the library is doing with it. It can open a new one at once. */
    public fun cut() {
        val ended = synchronized(links) { links.toList().also { links.clear() } }
        for (link in ended) link.close()
    }

    override fun close() {
        synchronized(links) { isClosed = true }
        listener.close()
        cut()
    }

    private fun listen() {
        while (true) {
            val client = try {
                listener.accept()
            } catch (_: IOException) {
                if (listener.isClosed) return
                continue
            }
            val link = Link(client)
            val isWelcome = synchronized(links) { !isClosed && links.size < MOST_LINKS && links.add(link) }
            if (isWelcome) thread(isDaemon = true, name = "relay to the node") { link.serve() } else link.close()
        }
    }

    /** One connection of the library, and the one to the node that belongs to it. */
    private inner class Link(private val client: Socket) : Closeable {
        @Volatile
        private var server: Socket? = null

        @Volatile
        private var lastByte = System.nanoTime()

        fun serve() {
            val end = try {
                client.tcpNoDelay = true
                client.soTimeout = minOf(silenceMillis, PATIENCE_MILLIS).toInt()
                val input = BufferedInputStream(client.getInputStream())
                input.mark(1)
                // The library tries TLS first. If that breaks off, it does what it should do here: plain HTTP.
                if (nextByte(input).let { it == TLS || it < 0 }) null else {
                    input.reset()
                    forward(input, connect())
                    null   // the library has closed the connection
                }
            } catch (e: ConnectionException) {
                e.problem
            } catch (_: IOException) {
                ConnectionProblem.UNREACHABLE
            } catch (_: SecurityException) {   // Android variants let users take the network away from an app
                ConnectionProblem.UNREACHABLE
            }
            finish(end)
        }

        private fun connect(): OutputStream {
            val deadline = Deadline(limitMillis)
            val socket = try {
                connector.connect(node, deadline)
            } catch (e: IOException) {
                throw ConnectionException(problemOf(e, deadline), e)
            } finally {
                deadline.close()
            }
            val isWanted = synchronized(links) {   // it can have been cut in the meantime
                (this in links).also {
                    if (it) current = null
                    server = socket
                }
            }
            if (!isWanted) close()
            socket.tcpNoDelay = true
            lastByte = System.nanoTime()
            thread(isDaemon = true, name = "relay from the node") { answer(socket) }
            return socket.getOutputStream()
        }

        /** Passes on what the node says, as it is. */
        private fun answer(server: Socket) {
            try {
                val input = server.getInputStream()
                val output = client.getOutputStream()
                val part = ByteArray(1 shl 16)
                while (true) {
                    val count = input.read(part)
                    if (count < 0) break
                    lastByte = System.nanoTime()
                    output.write(part, 0, count)
                }
            } catch (_: IOException) {
                // the node or the library has gone
            }
            finish(ConnectionProblem.UNREACHABLE)
        }

        /** Passes on the library's requests. Web servers in front of a node go by the name in the field Host. */
        private fun forward(input: InputStream, output: OutputStream) {
            val part = ByteArray(1 shl 16)
            while (true) {
                val head = head(input) ?: return
                var left = 0L
                val lines = head.map { line ->
                    when (line.substringBefore(':').lowercase()) {
                        "host" -> "Host: ${node.hostText}:${node.port}"
                        "content-length" -> line.also {
                            left = it.substringAfter(':').trim().toLongOrNull()
                                ?: throw IOException("this is no request")
                        }
                        else -> line
                    }
                }
                output.write(lines.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
                while (left > 0) {
                    val count = patiently { input.read(part, 0, minOf(left, part.size.toLong()).toInt()) }
                    if (count < 0) return
                    output.write(part, 0, count)
                    left -= count
                }
                lastByte = System.nanoTime()
            }
        }

        /** The lines before the empty one that ends the head of a request; null if there is no further request. */
        private fun head(input: InputStream): List<String>? {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = nextByte(input)
                if (byte < 0) return null
                if (head.length == LONGEST_HEAD) throw IOException("this is no request")
                head.append(byte.toChar())
            }
            return head.removeSuffix("\r\n\r\n").split("\r\n")
        }

        private fun nextByte(input: InputStream): Int = patiently { input.read() }

        /** Waits for the library. In the meantime, it looks whether the node still does something. */
        private inline fun patiently(read: () -> Int): Int {
            while (true) {
                try {
                    return read()
                } catch (_: SocketTimeoutException) {
                    if (System.nanoTime() - lastByte > silenceMillis * 1_000_000) {
                        throw ConnectionException(ConnectionProblem.TIMEOUT)
                    }
                }
            }
        }

        /** Whoever notices the end first says why. After [cut], nobody does. */
        private fun finish(why: ConnectionProblem?) {
            synchronized(links) {
                if (links.remove(this)) current = why
            }
            close()
        }

        /** It is polite to say goodbye with HTTPS, but in a broken network that can take long. Nobody waits for it. */
        override fun close() {
            client.close()
            server?.let { thread(isDaemon = true, name = "relay's goodbye") { it.close() } }
        }
    }

    private companion object {
        /** The library uses one, and can have a second one for a moment. */
        const val MOST_LINKS = 4
        const val PATIENCE_MILLIS = 5000L
        const val LONGEST_HEAD = 8192

        /** The first byte of a TLS handshake. */
        const val TLS = 22

        /** 127.x.x.x, without 0 and 255. */
        fun loopback(): ByteArray {
            val random = SecureRandom()
            return ByteArray(4) { if (it == 0) 127 else (1 + random.nextInt(254)).toByte() }
        }
    }
}
