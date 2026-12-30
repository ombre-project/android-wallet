// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.Timer
import java.util.TimerTask
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Why a node gave no answer that could be judged. */
public enum class ConnectionProblem {
    /** Android does not let the app reach other devices in the own network (its permission ACCESS_LOCAL_NETWORK). */
    PERMISSION,

    /** An onion address needs a proxy, and none is set. */
    NO_PROXY,

    /** Nothing answers at the proxy's address, or something that is no SOCKS5 proxy. */
    PROXY,

    /** No address belongs to the name. */
    NAME,

    /** The name belongs to the own network, but leads to an address on the internet. */
    NOT_OWN_NETWORK,

    /** Nothing answers there, or it broke off. */
    UNREACHABLE,

    TIMEOUT,

    /** It answers, but not with HTTPS. */
    NO_HTTPS,

    /** The HTTPS certificate is not valid for this address: it can be a wrong node, or somebody in between. */
    CERTIFICATE,

    /** The node wants a user name and a password. */
    LOGIN,

    /** Something answers, but not the way an Ombre node does. */
    NOT_A_NODE,
}

internal class ConnectionException(val problem: ConnectionProblem, cause: Throwable? = null) :
    IOException(problem.name, cause)

/**
 * Ends all waiting for one node. When the time is over, it closes the connection, whatever that is doing. The limits
 * that sockets have themselves start anew with every byte, and the TLS handshake has none. Only looking up a name goes
 * by the phone's own limit.
 */
internal class Deadline(milliseconds: Long) : Closeable {
    private val end = System.nanoTime() + milliseconds * 1_000_000
    private val timer = Timer("node deadline", true)
    private var socket: Socket? = null

    /** The timer has a clock of its own, which can be ahead of [end] by a moment. */
    @Volatile
    private var hasEnded = false

    init {
        val task = object : TimerTask() {
            override fun run() = synchronized(this@Deadline) {
                hasEnded = true
                socket?.close() ?: Unit
            }
        }
        timer.schedule(task, milliseconds)
    }

    val isOver: Boolean get() = hasEnded || System.nanoTime() - end >= 0

    /** Milliseconds, at least 1. */
    fun left(): Int = ((end - System.nanoTime()) / 1_000_000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

    /** From now on, this is the connection to close. */
    @Synchronized
    fun watch(socket: Socket): Socket {
        this.socket = socket
        if (isOver) socket.close()
        return socket
    }

    override fun close() = timer.cancel()
}

/**
 * Opens the connection to a node, by these rules:
 *
 * - Nodes on this phone and in the own network are asked directly, all others through the proxy if there is one.
 * - The proxy gets the name of a node, not its IP address. No name server hears about it.
 * - An address of the own network has to lead into the own network, whatever a name server says. So plain HTTP never
 *   leaves it.
 */
internal class Connector(
    private val proxy: ProxyAddress?,
    private val tls: SSLSocketFactory,
    /** Whether Android lets the app reach other devices in the own network. */
    private val mayUseOwnNetwork: () -> Boolean,
    private val lookUp: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).asList() },
) {
    fun connect(node: NodeAddress, deadline: Deadline): Socket {
        val isLocal = node.place == Place.THIS_PHONE || node.place == Place.OWN_NETWORK
        if (node.place == Place.ONION && proxy == null) throw ConnectionException(ConnectionProblem.NO_PROXY)
        val end = Endpoint(node.host, node.port, node.place)
        val socket = if (isLocal || proxy == null) direct(end, deadline) else throughProxy(proxy.end, end, deadline)
        return if (node.isHttps) encrypted(socket, node) else socket
    }

    private fun direct(end: Endpoint, deadline: Deadline): Socket {
        if (end.place == Place.OWN_NETWORK && !mayUseOwnNetwork()) throw ConnectionException(ConnectionProblem.PERMISSION)
        val ip = Ip.v4(end.host) ?: Ip.v6(end.host)
        val all = if (ip == null) lookUp(end.host) else listOf(InetAddress.getByAddress(ip))
        val allowed = all.filter { isAllowed(end.place, Place.ofIp(it.address)) }
        if (allowed.isEmpty()) throw ConnectionException(ConnectionProblem.NOT_OWN_NETWORK)
        val reachable = allowed.filter { Place.ofIp(it.address) != Place.OWN_NETWORK || mayUseOwnNetwork() }
        if (reachable.isEmpty()) throw ConnectionException(ConnectionProblem.PERMISSION)
        for ((i, address) in reachable.withIndex()) {
            val socket = deadline.watch(Socket(Proxy.NO_PROXY))   // not a proxy of Android's settings either
            try {
                socket.connect(InetSocketAddress(address, end.port), deadline.left() / (reachable.size - i))
                return socket
            } catch (e: IOException) {
                socket.close()
                if (i == reachable.lastIndex) throw e
            }
        }
        error("unreachable")
    }

    private fun isAllowed(claimed: Place, found: Place?): Boolean = when (claimed) {
        Place.THIS_PHONE -> found == Place.THIS_PHONE
        Place.OWN_NETWORK -> found == Place.OWN_NETWORK || found == Place.THIS_PHONE
        else -> found != null
    }

    /** Asks a SOCKS5 proxy for a connection (RFC 1928), without a login. */
    private fun throughProxy(proxy: Endpoint, end: Endpoint, deadline: Deadline): Socket {
        val socket = try {
            direct(proxy, deadline)
        } catch (e: ConnectionException) {
            throw e
        } catch (e: IOException) {
            throw ConnectionException(ConnectionProblem.PROXY, e)
        }
        return closingOnFailure(socket) {
            val output = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())
            val host = end.host.encodeToByteArray()
            val target = Ip.v4(end.host)?.let { byteArrayOf(IP_V4) + it } ?: Ip.v6(end.host)?.let { byteArrayOf(IP_V6) + it }
                ?: (byteArrayOf(NAME, host.size.toByte()) + host)
            val answer = try {
                socket.soTimeout = GREETING_MILLIS   // the proxy is near, so this answer does not take long
                output.write(byteArrayOf(SOCKS_5, 1, NO_LOGIN))
                if (input.readByte() != SOCKS_5 || input.readByte() != NO_LOGIN) {
                    throw ConnectionException(ConnectionProblem.PROXY)
                }
                socket.soTimeout = 0
                output.write(
                    byteArrayOf(SOCKS_5, CONNECT, 0) + target + byteArrayOf((end.port shr 8).toByte(), end.port.toByte()),
                )
                if (input.readByte() != SOCKS_5) throw ConnectionException(ConnectionProblem.PROXY)
                val answer = input.readByte().toInt()
                input.readByte()
                val size = when (input.readByte()) {   // of the address that the proxy uses, which nobody needs
                    IP_V4 -> 4
                    IP_V6 -> 16
                    NAME -> input.readUnsignedByte()
                    else -> throw ConnectionException(ConnectionProblem.PROXY)
                }
                input.readFully(ByteArray(size + 2))
                answer
            } catch (e: IOException) {
                throw e as? ConnectionException ?: ConnectionException(ConnectionProblem.PROXY, e)
            }
            if (answer != 0) throw ConnectionException(ConnectionProblem.UNREACHABLE)
            socket
        }
    }

    private fun encrypted(socket: Socket, node: NodeAddress): Socket = closingOnFailure(socket) {
        val secure = tls.createSocket(socket, node.host, node.port, true) as SSLSocket
        // Without this, a valid certificate for any other name would do.
        secure.sslParameters = secure.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        try {
            secure.startHandshake()
        } catch (e: SSLException) {
            throw ConnectionException(problemWithTls(e), e)
        }
        secure
    }

    private inline fun closingOnFailure(socket: Socket, block: () -> Socket): Socket {
        var isGood = false
        try {
            return block().also { isGood = true }
        } finally {
            if (!isGood) socket.close()
        }
    }

    private companion object {
        const val GREETING_MILLIS = 10_000
        const val SOCKS_5: Byte = 5
        const val NO_LOGIN: Byte = 0
        const val CONNECT: Byte = 1
        const val IP_V4: Byte = 1
        const val NAME: Byte = 3
        const val IP_V6: Byte = 4
    }
}

/** Why a TLS handshake did not succeed. */
internal fun problemWithTls(e: SSLException): ConnectionProblem {
    val causes = generateSequence<Throwable>(e) { it.cause }
    return when {
        causes.any { it is CertificateException || it is SSLPeerUnverifiedException } -> ConnectionProblem.CERTIFICATE
        // It broke off. Android says so only in words, such as "I/O error during system call".
        causes.any { it is SocketException || "I/O error" in it.message.orEmpty() } -> ConnectionProblem.UNREACHABLE
        else -> ConnectionProblem.NO_HTTPS
    }
}

/** The problem behind an exception of this file, of [HttpConnection] or of Java's network classes. */
internal fun problemOf(e: IOException, deadline: Deadline): ConnectionProblem = when {
    deadline.isOver -> ConnectionProblem.TIMEOUT
    e is ConnectionException -> e.problem
    e is SocketTimeoutException -> ConnectionProblem.TIMEOUT   // no connection in the whole milliseconds that were left
    e is UnknownHostException -> ConnectionProblem.NAME
    else -> ConnectionProblem.UNREACHABLE
}
