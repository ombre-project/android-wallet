// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class PaymentLinkTest {
    private val address = KnownWallet.subaddress(Network.STAGENET)

    private fun parse(query: String) = PaymentLink.parse("ombre:$address$query", Network.STAGENET).value()

    @Test
    fun `any text comes back from a link`() {
        val random = Random(10)
        val scripts = listOf(0x01, 0x20, 0x40, 0x60, 0xe0, 0x620, 0x4e00, 0x1f600)
        repeat(100) {
            val text = buildString {
                repeat(random.nextInt(12)) { appendCodePoint(scripts[random.nextInt(8)] + random.nextInt(32)) }
            }
            val link = PaymentLink(address, Amount.ofAtomic(1), text, text.reversed()).toString()
            val read = PaymentLink.parse(link, Network.STAGENET).value()
            assertEquals(text, read.recipient, link)
            assertEquals(text.reversed(), read.description, link)
            assertEquals(link, read.toString())
        }
    }

    @Test
    fun `broken escapes do no harm`() {
        assertEquals("\ufffd", parse("?recipient_name=%ff").recipient)
        assertEquals("a\ufffdb", parse("?recipient_name=a%c3b").recipient)
        assertEquals("\u0000", parse("?recipient_name=%00").recipient)
        assertEquals("%", parse("?recipient_name=%").recipient)
        assertEquals("%\u00e9A", parse("?recipient_name=%\u00e9A").recipient)
        assertEquals("", parse("?tx_description=").description)
    }

    @Test
    fun `unknown parts are named, and not passed on`() {
        val link = parse("?color=blue&tx_amount=1&size=%20")
        assertEquals(listOf("color=blue", "size=%20"), link.unknown)
        assertEquals("ombre:$address?tx_amount=1.000000000", link.toString())
    }

    @Test
    fun `an amount of nothing is left out`() {
        assertEquals("ombre:$address", PaymentLink(address, Amount.ZERO).toString())
        assertEquals("ombre:$address", PaymentLink(address).toString())
    }

    @Test
    fun `every kind of address can be in a link`() {
        val standard = KnownWallet.address(Network.STAGENET)
        for (one in listOf(standard, address, checkNotNull(standard.withPaymentId("0123456789abcdef")))) {
            assertEquals(one, PaymentLink.parse("ombre:$one", Network.STAGENET).value().address)
        }
    }
}
