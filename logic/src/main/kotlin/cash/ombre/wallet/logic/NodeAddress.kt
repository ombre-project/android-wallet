// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.Outcome

/**
 * The address of a node, such as `https://node.example.org:29744`.
 *
 * Everybody on the way can read and change plain HTTP. So there is no such address for a node on the internet: only
 * nodes on this phone, in the own network and behind an onion address, which Tor encrypts by itself, can do without
 * HTTPS.
 */
public class NodeAddress private constructor(
    public val isHttps: Boolean,
    /** A name in small letters or an IP address, the latter without brackets. */
    public val host: String,
    public val port: Int,
    public val place: Place,
) {
    /** The host as links have it: an IPv6 address needs brackets. */
    internal val hostText: String get() = if (':' in host) "[$host]" else host

    override fun toString(): String = "${if (isHttps) "https" else "http"}://$hostText:$port"

    override fun equals(other: Any?): Boolean = other is NodeAddress && toString() == other.toString()

    override fun hashCode(): Int = toString().hashCode()

    public companion object {
        /**
         * Reads what somebody typed: `[http[s]://]host[:port]`. Without a port, it is [defaultPort], the RPC port of the
         * network, as in Ombre's other wallets. Without `http` or `https`, it is HTTPS wherever plain HTTP is not
         * allowed.
         */
        public fun parse(text: String, defaultPort: Int): Outcome<NodeAddress, NodeAddressProblem> {
            val trimmed = text.trim()
            val scheme = trimmed.substringBefore("://", "").lowercaseAscii()
            if ("://" in trimmed && scheme != "http" && scheme != "https") return Outcome.Bad(NodeAddressProblem.FORMAT)
            val end = when (val found = Endpoint.parse(trimmed.substringAfter("://").removeSuffix("/"), defaultPort)) {
                is Outcome.Ok -> found.value
                is Outcome.Bad -> return found
            }
            val isHttps = if (scheme.isEmpty()) end.place == Place.INTERNET else scheme == "https"
            if (!isHttps && end.place == Place.INTERNET) return Outcome.Bad(NodeAddressProblem.PLAIN_HTTP)
            return Outcome.Ok(NodeAddress(isHttps, end.host, end.port, end.place))
        }
    }
}

/**
 * A SOCKS5 proxy, such as Orbot's at `127.0.0.1:9050`. It is on this phone or in the own network, because nothing
 * encrypts the way to it.
 */
public class ProxyAddress private constructor(internal val end: Endpoint) {
    override fun toString(): String = end.toString()

    override fun equals(other: Any?): Boolean = other is ProxyAddress && end == other.end

    override fun hashCode(): Int = end.hashCode()

    public companion object {
        /** The port of Tor and of Orbot. */
        private const val TOR_PORT = 9050

        public val ORBOT: ProxyAddress = ProxyAddress(Endpoint("127.0.0.1", TOR_PORT, Place.THIS_PHONE))

        public fun parse(text: String): Outcome<ProxyAddress, NodeAddressProblem> =
            when (val found = Endpoint.parse(text.trim(), TOR_PORT)) {
                is Outcome.Bad -> found
                is Outcome.Ok -> when (found.value.place) {
                    Place.THIS_PHONE, Place.OWN_NETWORK -> Outcome.Ok(ProxyAddress(found.value))
                    Place.ONION, Place.INTERNET -> Outcome.Bad(NodeAddressProblem.PLAIN_HTTP)
                }
            }
    }
}

public enum class NodeAddressProblem {
    /** Not a host name or an IP address, or there is something before or after it. */
    FORMAT,

    /** Not a number from 1 to 65535. */
    PORT,

    /** It leads into the internet, and nothing would encrypt the way. */
    PLAIN_HTTP,
}

/** A host and a port. */
internal data class Endpoint(val host: String, val port: Int, val place: Place) {
    override fun toString(): String = (if (':' in host) "[$host]" else host) + ":$port"

    companion object {
        private const val LONGEST_NAME = 253
        private const val LONGEST_LABEL = 63
        private const val ONION_LETTERS = 56

        fun parse(text: String, defaultPort: Int): Outcome<Endpoint, NodeAddressProblem> {
            val hasBrackets = text.startsWith("[")
            val host = (if (hasBrackets) text.drop(1).substringBefore(']') else text.substringBefore(':')).lowercaseAscii()
            val rest = text.drop(host.length + if (hasBrackets) 2 else 0)
            val isWrong = '/' in text || '@' in text ||   // a path, or a user name and a password
                (if (hasBrackets) ']' !in text else text.count { it == ':' } > 1) || rest.isNotEmpty() && rest[0] != ':'
            if (isWrong) return Outcome.Bad(NodeAddressProblem.FORMAT)
            val place = (if (hasBrackets) Ip.v6(host)?.let { Place.ofIp(it) } else placeOf(host))
                ?: return Outcome.Bad(NodeAddressProblem.FORMAT)
            val port = if (rest.isEmpty()) defaultPort else portOf(rest.drop(1))
            return if (port == null) Outcome.Bad(NodeAddressProblem.PORT) else Outcome.Ok(Endpoint(host, port, place))
        }

        private fun portOf(text: String): Int? =
            text.takeIf { it.length in 1..5 && it.all { digit -> digit in '0'..'9' } }?.toInt()?.takeIf { it in 1..65535 }

        /** The place of a name or an IPv4 address; null if it is neither. */
        private fun placeOf(host: String): Place? {
            val labels = host.split('.')
            val isName = host.length <= LONGEST_NAME && labels.all { label ->
                label.length in 1..LONGEST_LABEL && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } &&
                    label.first() != '-' && label.last() != '-'
            }
            return when {
                !isName -> null
                // Old programs read anything that ends in a number as an IPv4 address, 0x7f.1 and 2130706433 too.
                labels.last().all { it in '0'..'9' } || labels.last().startsWith("0x") -> Ip.v4(host)?.let { Place.ofIp(it) }
                host.endsWith(".onion") && !isOnion(labels[labels.size - 2]) -> null
                else -> Place.ofName(host)
            }
        }

        /** Onion addresses of version 3, the only ones that Tor still knows, have 56 letters and digits. */
        private fun isOnion(label: String) = label.length == ONION_LETTERS && label.all { it in 'a'..'z' || it in '2'..'7' }
    }
}

/** Small letters for A to Z. Every other character stays: some of them would become a to z, too. */
private fun String.lowercaseAscii(): String = String(CharArray(length) { if (this[it] in 'A'..'Z') this[it] + 32 else this[it] })
