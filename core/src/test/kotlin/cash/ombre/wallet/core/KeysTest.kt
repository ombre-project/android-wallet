// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KeysTest {
    private val spendHex = KnownWallet.spendKey.bytes().hex()

    @Test
    fun `a closed key is overwritten and refuses to work`() {
        val key = secretKey(spendHex)
        val bytes = key.bytes()
        key.use { assertEquals(spendHex, it.toHex().concatToString()) }
        assertContentEquals(ByteArray(32), bytes)
        assertFailsWith<IllegalStateException> { key.publicKey() }
        assertFailsWith<IllegalStateException> { key.toHex() }
        assertFailsWith<IllegalStateException> { WalletKeys.viewKeyOf(key) }
        assertFailsWith<IllegalStateException> { Seed.wordsOf(key) }
        key.close()
    }

    @Test
    fun `no text shows a private key`() {
        val key = secretKey(spendHex)
        for (text in listOf("$key", "${Outcome.Ok(key)}", "${listOf(key)}", "${Seed.parse(seed(key))}")) {
            assertFalse(spendHex.take(8) in text.lowercase(), text)
        }
        val failure = assertFailsWith<IllegalStateException> { key.apply { close() }.toHex() }
        assertFalse(spendHex.take(8) in failure.toString())
    }

    private fun seed(key: SecretKey) = Seed.wordsOf(key).joinToString(" ")

    @Test
    fun `private keys in hex digits`() {
        assertEquals(spendHex, secretKey(spendHex.uppercase()).toHex().concatToString())
        for (wrong in listOf(
            "", spendHex.drop(1), spendHex.drop(2), spendHex + "00", " $spendHex", spendHex.replaceRange(0, 1, "g"),
            spendHex.replaceRange(5, 6, "\u0661"), "0x" + spendHex.drop(2), "0".repeat(64), "f".repeat(64),
        )) {
            assertNull(SecretKey.fromHex(wrong), wrong)
        }
    }

    /** This is the check that ombre-wallet-rpc's generate_from_keys leaves out. */
    @Test
    fun `keys that do not belong to the address are noticed`() {
        val sample = Sample(7)
        for (network in Network.entries) {
            val (address, view, spend) = Triple(KnownWallet.address(network), KnownWallet.viewKey, KnownWallet.spendKey)
            assertNull(WalletKeys.problemWith(address, view, spend))
            assertNull(WalletKeys.problemWith(address, view, null))
            assertEquals(KeyProblem.VIEW_KEY, WalletKeys.problemWith(address, sample.secretKey(), spend))
            assertEquals(KeyProblem.VIEW_KEY, WalletKeys.problemWith(address, spend, view))
            assertEquals(KeyProblem.VIEW_KEY, WalletKeys.problemWith(address, sample.secretKey(), null))
            assertEquals(KeyProblem.SPEND_KEY, WalletKeys.problemWith(address, view, sample.secretKey()))
            assertEquals(KeyProblem.SPEND_KEY, WalletKeys.problemWith(address, view, view))
            for (other in listOf(
                KnownWallet.subaddress(network), assertNotNull(address.withPaymentId("0123456789abcdef")),
            )) {
                assertEquals(KeyProblem.NOT_STANDARD, WalletKeys.problemWith(other, view, spend))
            }
        }
    }

    @Test
    fun `subaddresses`() {
        val (spend, view) = KnownWallet.spendKey.publicKey() to KnownWallet.viewKey
        fun at(account: Int, index: Int) = WalletKeys.subaddress(Network.TESTNET, spend, view, account, index)
        assertEquals(KnownWallet.address(Network.TESTNET), at(0, 0))
        val all = listOf(at(0, 0), at(0, 1), at(1, 0), at(1, 1), at(0, 256), at(256, 0), at(Int.MAX_VALUE, 0))
        assertEquals(all.size, all.distinct().size)
        assertEquals(all.size, all.map { it.spendKey }.distinct().size)
        assertEquals(all.size, all.map { it.viewKey }.distinct().size)
        assertFailsWith<IllegalArgumentException> { at(-1, 0) }
        assertFailsWith<IllegalArgumentException> { at(0, -1) }
    }

    @Test
    fun `public keys`() {
        val (one, other) = KnownWallet.spendKey.publicKey() to KnownWallet.viewKey.publicKey()
        assertEquals(one, assertNotNull(PublicKey.of(one.toBytes())))
        assertEquals(one.hashCode(), assertNotNull(PublicKey.of(one.toBytes())).hashCode())
        assertNotEquals(one, other)
        one.toBytes().fill(0)   // a copy
        assertEquals(one, KnownWallet.spendKey.publicKey())
        assertFailsWith<IllegalArgumentException> { PublicKey.of(ByteArray(31)) }
    }
}
