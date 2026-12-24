// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Every line of tests/vectors.txt, which tests/reference.py wrote and Ombre's own wallet checks too. */
class VectorsTest {
    private val lines: Map<String, List<List<String>>> = file().readLines()
        .filterNot { it.startsWith("#") }.map { it.split('\t') }.groupBy({ it.first() }, { it.drop(1) })

    /** Tests run in the repository's folder, or in core/ when Gradle runs them. */
    private fun file(): File = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { it.resolve("tests/vectors.txt") }.first { it.isFile }

    private fun each(kind: String, size: Int, check: (List<String>) -> Unit) {
        for (fields in lines.getValue(kind)) {
            assertEquals(size, fields.size, "fields of $kind")
            check(fields)
        }
    }

    private fun String.orNull() = takeIf { it != "-" }

    private fun networkOf(name: String) = Network.valueOf(name.uppercase())

    private fun nameOf(problem: Any?): String = when (problem) {
        is SeedProblem.WordCount -> "word-count:${problem.count}"
        is SeedProblem.UnknownWord -> "unknown-word:${problem.position}"
        is LinkProblem.InAddress -> "address:${nameOf(problem.reason)}"
        is LinkProblem.InAmount -> "amount:${nameOf(problem.reason)}"
        is LinkProblem.PaymentId -> "payment-id"
        is Enum<*> -> problem.name.lowercase().replace('_', '-')
        else -> problem.toString().lowercase()
    }

    @Test
    fun `no kind of line is left out`() {
        val checked = setOf(
            "network", "reduce", "secret", "bad-secret", "bad-point", "wallet", "subaddress", "integrated", "seed",
            "amount", "amount-text", "link", "link-text", "bad-address", "bad-seed", "bad-amount", "bad-link",
        )
        assertEquals(checked, lines.keys)
    }

    @Test
    fun network() {
        each("network", 8) { (name, nettype, standard, integrated, subaddress) ->
            val network = networkOf(name)
            assertEquals(nettype, network.nettype)
            assertEquals(listOf(standard, integrated, subaddress), network.run {
                listOf("$standardPrefix", "$integratedPrefix", "$subaddressPrefix")
            })
        }
        each("network", 8) { fields ->
            val network = networkOf(fields[0])
            assertEquals(fields.drop(5), listOf("${network.p2pPort}", "${network.rpcPort}", network.genesisHash))
        }
        assertEquals(Network.entries.size, lines.getValue("network").size)
    }

    @Test
    fun reduce() = each("reduce", 2) { (number, reduced) ->
        assertEquals(reduced, Ed25519.reduce(number.unhex()).hex(), number)
    }

    @Test
    fun secret() = each("secret", 2) { (secret, public) ->
        assertEquals(public, secretKey(secret).publicKey().toString())
        assertNotNull(PublicKey.of(public.unhex()), public)
    }

    @Test
    fun badSecret() = each("bad-secret", 2) { (bytes, reason) -> assertNull(SecretKey.fromHex(bytes), reason) }

    @Test
    fun badPoint() = each("bad-point", 2) { (bytes, reason) -> assertNull(PublicKey.of(bytes.unhex()), reason) }

    @Test
    fun wallet() = each("wallet", 6) { fields ->
        val (spend, view, mainnet, testnet, stagenet) = fields
        val (spendKey, viewKey) = secretKey(spend) to secretKey(view)
        for ((network, text) in listOf(
            Network.MAINNET to mainnet, Network.REGTEST to mainnet, Network.TESTNET to testnet,
            Network.STAGENET to stagenet,
        )) {
            val address = Address.parse(text, network).value()
            assertEquals(WalletKeys.standardAddress(network, spendKey.publicKey(), viewKey), address)
            assertEquals(text, address.toString())
            assertNull(WalletKeys.problemWith(address, viewKey, spendKey))
            assertNull(WalletKeys.problemWith(address, viewKey, null))
        }
        val seed = fields[5].orNull()
        assertEquals(seed != null, WalletKeys.viewKeyOf(spendKey).bytes().hex() == view)
        if (seed != null) {
            assertEquals(seed.split(' '), Seed.wordsOf(spendKey))
            assertEquals(spend, Seed.parse(seed).value().bytes().hex())
        }
    }

    @Test
    fun subaddress() = each("subaddress", 7) { fields ->
        val (spend, view, account, index) = fields
        for ((network, text) in PUBLIC.zip(fields.drop(4))) {
            val address = WalletKeys.subaddress(
                network, secretKey(spend).publicKey(), secretKey(view), account.toInt(), index.toInt(),
            )
            assertEquals(text, address.toString())
            assertEquals(address, Address.parse(text, network).value())
            assertEquals(Address.Kind.SUBADDRESS, address.kind)
        }
    }

    @Test
    fun integrated() = each("integrated", 6) { fields ->
        val (spend, view, paymentId) = fields
        for ((network, text) in PUBLIC.zip(fields.drop(3))) {
            val standard = WalletKeys.standardAddress(network, secretKey(spend).publicKey(), secretKey(view))
            val address = assertNotNull(standard.withPaymentId(paymentId))
            assertEquals(text, address.toString())
            assertEquals(address, Address.parse(text, network).value())
            assertEquals(paymentId, address.paymentId)
        }
    }

    @Test
    fun seed() = each("seed", 2) { (text, spend) -> assertEquals(spend, Seed.parse(text).value().bytes().hex(), text) }

    @Test
    fun amount() = each("amount", 3) { (atomic, exact, short) ->
        val amount = assertNotNull(Amount.ofAtomic(atomic.toLong()))
        assertEquals(exact, amount.toExactString())
        assertEquals(short, amount.toString())
        for (text in listOf(exact, short)) assertEquals(amount, Amount.parse(text).value())
    }

    @Test
    fun amountText() = each("amount-text", 2) { (text, atomic) ->
        assertEquals(atomic.toLong(), Amount.parse(text).value().atomic, text)
    }

    @Test
    fun link() = each("link", 6) { fields ->
        val (network, address, amount, recipient, description) = fields
        val link = PaymentLink(
            Address.parse(address, networkOf(network)).value(), amount.orNull()?.let { Amount.ofAtomic(it.toLong()) },
            recipient.orNull().orEmpty(), description.orNull().orEmpty(),
        )
        assertEquals(fields[5], link.toString())
        assertLink(listOf(address, amount, recipient, description, "-"), fields[5], network)
    }

    @Test
    fun linkText() = each("link-text", 7) { fields -> assertLink(fields.drop(2), fields[1], fields[0]) }

    private fun assertLink(expected: List<String>, text: String, network: String) {
        val link = PaymentLink.parse(text, networkOf(network)).value()
        val found = listOf(
            link.address.toString(), link.amount?.atomic?.toString().orEmpty(), link.recipient, link.description,
            link.unknown.joinToString("&"),
        )
        assertEquals(expected, found.map { it.ifEmpty { "-" } }, text)
    }

    @Test
    fun badAddress() = each("bad-address", 4) { (network, text, reason) ->
        assertEquals(reason, nameOf(Address.parse(text, networkOf(network)).reason()), text)
    }

    @Test
    fun badSeed() = each("bad-seed", 3) { (text, reason) ->
        assertEquals(reason, nameOf(Seed.parse(text).reason()), text)
    }

    @Test
    fun badAmount() = each("bad-amount", 3) { (text, reason) ->
        assertEquals(reason, nameOf(Amount.parse(text).reason()), text)
    }

    @Test
    fun badLink() = each("bad-link", 4) { (network, text, reason) ->
        assertEquals(reason, nameOf(PaymentLink.parse(text, networkOf(network)).reason()), text)
    }

    private companion object {
        val PUBLIC = listOf(Network.MAINNET, Network.TESTNET, Network.STAGENET)
    }
}
