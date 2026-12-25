// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

/** Where an address leads. What may be sent there without HTTPS depends on it. */
public enum class Place {
    /** The phone itself: nothing leaves it. */
    THIS_PHONE,

    /** The network at home or at work, up to its router. */
    OWN_NETWORK,

    /** An onion service. Tor encrypts the whole way to it, and its name proves that it is the right one. */
    ONION,

    INTERNET,
    ;

    internal companion object {
        /**
         * Names that nobody can register, so they lead to nothing on the internet: `.local` (RFC 6762), `.home.arpa`
         * (RFC 8375), `.internal` (reserved by ICANN), and `.lan`, which many routers use.
         */
        private val OWN_NETWORK_ENDINGS = listOf(".local", ".home.arpa", ".internal", ".lan")

        /** The place of a name, as far as the name tells. The address behind it has the last word: [ofIp]. */
        fun ofName(name: String): Place = when {
            name == "localhost" -> THIS_PHONE
            name.endsWith(".onion") -> ONION
            '.' !in name || OWN_NETWORK_ENDINGS.any { name.endsWith(it) } -> OWN_NETWORK
            else -> INTERNET
        }

        /** The place of an IP address of 4 or 16 bytes; null for one that no single computer has. */
        fun ofIp(ip: ByteArray): Place? {
            val first = ip[0].toInt() and 0xff
            val second = ip[1].toInt() and 0xff
            return when {
                ip.size == 4 -> when {
                    first == 127 -> THIS_PHONE
                    first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168 -> OWN_NETWORK
                    first == 169 && second == 254 -> OWN_NETWORK
                    first == 0 || first >= 224 -> null
                    else -> INTERNET
                }
                ip.take(10).all { it == ZERO } && ip[10] == ONES && ip[11] == ONES -> ofIp(ip.copyOfRange(12, 16))
                ip.take(15).all { it == ZERO } -> if (ip[15].toInt() == 1) THIS_PHONE else null
                first == 0xff -> null
                first and 0xfe == 0xfc || first == 0xfe && second and 0xc0 == 0x80 -> OWN_NETWORK
                else -> INTERNET
            }
        }

        private const val ZERO: Byte = 0
        private const val ONES: Byte = -1
    }
}

/** IP addresses as text. Java's own reader takes more forms, such as `192.168.1`, and may ask a name server. */
internal object Ip {
    /** The 4 bytes of `a.b.c.d`; null for any other form. */
    fun v4(text: String): ByteArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val numbers = parts.map { part ->
            if (part.length !in 1..3 || part.any { it !in '0'..'9' } || part.length > 1 && part[0] == '0') return null
            part.toInt()
        }
        return if (numbers.all { it <= 255 }) ByteArray(4) { numbers[it].toByte() } else null
    }

    /** The 16 bytes of an IPv6 address in small letters and without a zone; null for anything else. */
    fun v6(text: String): ByteArray? {
        val halves = text.split("::")
        if (halves.size > 2 || halves.size == 2 && '.' in halves[0]) return null
        val words = halves.map { if (it.isEmpty()) emptyList() else words(it) ?: return null }
        val missing = 8 - words.sumOf { it.size }
        if (halves.size == 1 && missing != 0 || halves.size == 2 && missing < 1) return null   // :: is 1 word or more
        val all = words.first() + List(missing) { 0 } + words.drop(1).flatten()
        return ByteArray(16) { (all[it / 2] shr (if (it % 2 == 0) 8 else 0)).toByte() }
    }

    /** The numbers of 16 bits between the colons. The last two can be written as an IPv4 address. */
    private fun words(text: String): List<Int>? {
        val parts = text.split(':')
        val last = if ('.' in parts.last()) v4(parts.last()) ?: return null else null
        val words = parts.dropLast(if (last == null) 0 else 1).map { part ->
            if (part.length !in 1..4 || part.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            part.toInt(16)
        }
        if (last == null) return words
        val bytes = last.map { it.toInt() and 0xff }
        return words + listOf(bytes[0] shl 8 or bytes[1], bytes[2] shl 8 or bytes[3])
    }
}
