// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.net.InetAddress
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class NodeAddressTest {
    private val onion = "a".repeat(55) + "7.onion"

    private fun reason(text: String) = NodeAddress.parse(text, 29744).reason()

    @Test
    fun `what is left out is filled in`() {
        for ((typed, meant) in listOf(
            "node.example.org" to "https://node.example.org:29744", "node.example.org:443" to "https://node.example.org:443",
            " HTTPS://Node.Example.ORG/ " to "https://node.example.org:29744", "https://8.8.8.8" to "https://8.8.8.8:29744",
            "192.168.1.10" to "http://192.168.1.10:29744", "http://192.168.1.10:1" to "http://192.168.1.10:1",
            "https://192.168.1.10" to "https://192.168.1.10:29744", "localhost" to "http://localhost:29744",
            "127.0.0.1:65535" to "http://127.0.0.1:65535", "nas" to "http://nas:29744", "nas.local" to "http://nas.local:29744",
            "my_node.home.arpa" to "http://my_node.home.arpa:29744", "a.internal" to "http://a.internal:29744",
            "http://router.lan:80" to "http://router.lan:80", onion.uppercase() to "http://$onion:29744",
            "https://www.$onion:443" to "https://www.$onion:443", "[::1]" to "http://[::1]:29744",
            "[FD00::1]:5" to "http://[fd00::1]:5", "[2001:db8::1]" to "https://[2001:db8::1]:29744",
        )) {
            assertEquals(meant, node(typed).toString())
            assertEquals(node(typed), node(meant))
            assertEquals(node(typed).hashCode(), node(meant).hashCode())
        }
        assertNotEquals(node("nas:1"), node("nas:2"))
        assertNotEquals(node("https://nas"), node("http://nas"))
    }

    @Test
    fun `plain HTTP does not go into the internet`() {
        for (host in listOf(
            "node.example.org", "8.8.8.8", "172.32.0.1", "100.64.0.1", "[2001:db8::1]", "localhost.example.org",
            "local.example.org", "example.notlocal", "127.0.0.1.org", "example.onion.org",
        )) {
            assertEquals(NodeAddressProblem.PLAIN_HTTP, reason("http://$host"), host)
            assertEquals(NodeAddressProblem.PLAIN_HTTP, reason("HTTP://$host:80/"), host)
            assertEquals(Place.INTERNET, node(host).place)
            assertEquals(true, node(host).isHttps)
        }
    }

    @Test
    fun `what is no address is refused`() {
        for (text in listOf(
            "", " ", "http://", "https:///", "ftp://nas", "://nas", "https://https://nas", "a b", "nas/x",
            "https://nas/json_rpc", "nas?x", "nas#x", "user@nas", "https://user:secret@nas", "-nas", "nas-", "a..b", ".a", "a.",
            "n\u00e4s", "\u0430pple.com", "\u212aate.example.org", "a".repeat(64), "a.".repeat(127) + "a.a", "%6eas", "nas\u0000",
            "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4", "1.2.3.04", "127.1", "2130706433", "0x7f.1", "0x7f000001", "nas.0x1",
            "node.example.1", "0.0.0.0", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "[::1", "::1]", "[]", "[::]", "[ff02::1]",
            "[fe80::1%wlan0]", "[::1]x", "[nas]", "[127.0.0.1]", "[::ffff:0.0.0.0]", "nas:80/x", "nas//", "abc.onion", ".onion", "x$onion",
            onion.replace('7', '1'), onion.dropLast(6).dropLast(1) + ".onion",
        )) {
            assertEquals(NodeAddressProblem.FORMAT, reason(text), text)
        }
        for (port in listOf("", "0", "65536", "99999", "100000", "-1", "+1", " 1", "1x", "0x1", "\u0661", "80?", "http")) {
            assertEquals(NodeAddressProblem.PORT, reason("nas:$port"), port)
            assertEquals(NodeAddressProblem.PORT, reason("[::1]:$port"), port)
        }
    }

    @Test
    fun `where IP addresses are`() {
        fun place(ip: String) = Place.ofIp(InetAddress.getByName(ip).address)
        for (ip in listOf("127.0.0.0", "127.0.0.1", "127.255.255.255", "::1")) assertEquals(Place.THIS_PHONE, place(ip), ip)
        for (ip in listOf(
            "10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255", "192.168.0.0", "192.168.255.255", "169.254.0.0",
            "169.254.255.255", "fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", "fe80::", "febf::1",
        )) assertEquals(Place.OWN_NETWORK, place(ip), ip)
        for (ip in listOf(
            "1.0.0.0", "9.255.255.255", "11.0.0.0", "100.64.0.1", "126.255.255.255", "128.0.0.0", "169.253.255.255", "169.255.0.0",
            "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "223.255.255.255", "2000::", "fbff::1", "fe00::1",
            "fe7f::1", "fec0::1", "64:ff9b::a00:1", "::1:0:0",
        )) assertEquals(Place.INTERNET, place(ip), ip)
        for (ip in listOf("0.0.0.0", "0.255.255.255", "224.0.0.0", "255.255.255.255", "::", "::2", "ff00::", "ffff::1")) {
            assertNull(place(ip), ip)
        }
        val mapped = ByteArray(16).also { it[10] = -1; it[11] = -1 }
        for ((last, place) in listOf(
            byteArrayOf(127, 0, 0, 1) to Place.THIS_PHONE, byteArrayOf(10, 0, 0, 1) to Place.OWN_NETWORK,
            byteArrayOf(8, 8, 8, 8) to Place.INTERNET, byteArrayOf(0, 0, 0, 0) to null,
        )) assertEquals(place, Place.ofIp(mapped.copyOf().also { last.copyInto(it, 12) }))
    }

    @Test
    fun `IPv6 addresses are read as Java reads them`() {
        val random = Random(12)
        fun word() = random.nextInt(1 shl (4 * (1 + random.nextInt(4)))).toString(16)
        var read = 0
        repeat(3000) {
            val words = List(random.nextInt(10)) { if (random.nextInt(8) == 0) "" else word() }
            val end = when (random.nextInt(4)) {
                0 -> ":" + List(4) { random.nextInt(260) }.joinToString(".")
                1 -> "::"
                else -> ""
            }
            val text = words.joinToString(":") + end
            val java = if (':' !in text || '.' in text && text.split('.').any { it.substringAfterLast(':').length > 3 }) null
            else runCatching { InetAddress.getByName("[$text]").address }.getOrNull()
            val own = Ip.v6(text)
            if (java == null) assertNull(own, text)
            // Java gives ::ffff:1.2.3.4 as the IPv4 address in it
            else assertContentEquals(java, if (java.size == 4) own!!.copyOfRange(12, 16) else own, text)
            if (own != null) read++
        }
        assertEquals(true, read > 300, "$read")
    }

    @Test
    fun `a proxy is on this phone or in the own network`() {
        assertEquals("127.0.0.1:9050", ProxyAddress.ORBOT.toString())
        for ((typed, meant) in listOf(
            "127.0.0.1" to "127.0.0.1:9050", " localhost:9150 " to "localhost:9150", "192.168.1.2:1080" to "192.168.1.2:1080",
            "[::1]:1" to "[::1]:1",
        )) {
            assertEquals(meant, ProxyAddress.parse(typed).value().toString())
            assertEquals(ProxyAddress.parse(typed).value(), ProxyAddress.parse(meant).value())
        }
        for (text in listOf("proxy.example.org", "8.8.8.8:9050", onion)) {
            assertEquals(NodeAddressProblem.PLAIN_HTTP, ProxyAddress.parse(text).reason(), text)
        }
        assertEquals(NodeAddressProblem.FORMAT, ProxyAddress.parse("").reason())
        assertEquals(NodeAddressProblem.PORT, ProxyAddress.parse("127.0.0.1:0").reason())
    }
}
