// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AddressTest {
    private val standard = KnownWallet.address(Network.MAINNET)
    private val subaddress = KnownWallet.subaddress(Network.MAINNET)

    @Test
    fun `an address comes back from its text`() {
        for (network in Network.entries) {
            val addresses = listOf(KnownWallet.address(network), KnownWallet.subaddress(network))
            for (address in addresses + assertNotNull(addresses[0].withPaymentId("0123456789abcdef"))) {
                val read = Address.parse(address.toString(), network).value()
                assertEquals(address, read)
                assertEquals(address.hashCode(), read.hashCode())
                assertEquals(address.kind, read.kind)
                assertEquals(address.spendKey, read.spendKey)
                assertEquals(address.viewKey, read.viewKey)
                assertEquals(address.paymentId, read.paymentId)
            }
        }
        assertEquals(KnownWallet.MAINNET, standard.toString())
    }

    /** The checksum has 32 bits, so a random mistake gets through once in four billion times. */
    @Test
    fun `every single wrong character is noticed`() {
        val text = standard.toString()
        for (i in text.indices) {
            val wrong = text.replaceRange(i, i + 1, if (text[i] == 'x') "y" else "x")
            val reason = Address.parse(wrong, Network.MAINNET).reason()
            assertEquals(true, reason == AddressProblem.CHECKSUM || reason == AddressProblem.FORMAT, wrong)
        }
        for (cut in 0 until text.length) assertNotNull(Address.parse(text.take(cut), Network.MAINNET).reason())
    }

    @Test
    fun `mainnet and regtest share their addresses`() {
        assertEquals(standard.toString(), KnownWallet.address(Network.REGTEST).toString())
        assertEquals(Network.REGTEST, Address.parse(KnownWallet.MAINNET, Network.REGTEST).value().network)
        assertNotEquals(standard, KnownWallet.address(Network.REGTEST))
    }

    @Test
    fun `other networks and coins are told apart`() {
        for (own in listOf(Network.MAINNET, Network.TESTNET, Network.STAGENET)) {
            for (other in listOf(Network.MAINNET, Network.TESTNET, Network.STAGENET) - own) {
                val reason = Address.parse(KnownWallet.address(other).toString(), own).reason()
                assertEquals(AddressProblem.OTHER_NETWORK, reason)
            }
        }
        val monero = "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"
        assertEquals(AddressProblem.OTHER_COIN, Address.parse(monero, Network.MAINNET).reason())
    }

    @Test
    fun `payment IDs`() {
        val integrated = assertNotNull(standard.withPaymentId("0123456789ABCDEF"))
        assertEquals("0123456789abcdef", integrated.paymentId)
        assertEquals(106, integrated.toString().length)
        assertEquals(Address.Kind.INTEGRATED, integrated.kind)
        assertNull(standard.paymentId)
        assertNull(subaddress.withPaymentId("0123456789abcdef"), "a subaddress takes no payment ID")
        assertNull(integrated.withPaymentId("0123456789abcdef"), "there is one already")
        for (wrong in listOf("", "0123456789abcde", "0123456789abcdef0", "0123456789abcdeg", "00".repeat(32))) {
            assertNull(standard.withPaymentId(wrong), wrong)
        }
    }

    @Test
    fun `the exact text counts`() {
        for (text in listOf(" ${KnownWallet.MAINNET}", "${KnownWallet.MAINNET}\n", "ombre:${KnownWallet.MAINNET}")) {
            assertEquals(AddressProblem.FORMAT, Address.parse(text, Network.MAINNET).reason())
        }
    }
}
