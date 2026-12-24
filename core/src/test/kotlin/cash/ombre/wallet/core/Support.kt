// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.util.Random
import kotlin.test.fail

internal fun <T> Outcome<T, *>.value(): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Bad -> fail("refused: $reason")
}

internal fun <E> Outcome<*, E>.reason(): E = when (this) {
    is Outcome.Ok -> fail("accepted: $value")
    is Outcome.Bad -> reason
}

internal fun ByteArray.hex(): String = Hex.encode(this).concatToString()

internal fun String.unhex(): ByteArray = checkNotNull(Hex.decode(this)) { "not hex: $this" }

internal fun secretKey(hex: String): SecretKey = checkNotNull(SecretKey.fromHex(hex)) { "not a private key: $hex" }

/** The same numbers in every run, so that a failure can be repeated. */
internal class Sample(seed: Long) {
    private val random = Random(seed)

    fun bytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun secretKey(): SecretKey = checkNotNull(SecretKey.reduced(bytes(32)))
}

/** A wallet that everybody knows: the keys are in tests/vectors.txt. */
internal object KnownWallet {
    val spendKey = secretKey("06275b735fc5f0a161bf7ad8fd329d0d97c7af986438e062f65b343aadd88401")
    val viewKey = secretKey("6ac76b122811e1bf0c86b03b0404dde2aba02d34c337faf6f6369c55631a4703")
    const val MAINNET =
        "2EsaHd6Ms1GaLQXRMXP3BRG9NfeSLRM9KhrwSqNXpJQ1KfWDpuzn5P8Q7w5hWGAxh3fbVVVWUZRjAJDc8LQbMdHgEEJhRMH"

    fun address(network: Network) = WalletKeys.standardAddress(network, spendKey.publicKey(), viewKey)

    fun subaddress(network: Network) = WalletKeys.subaddress(network, spendKey.publicKey(), viewKey, 0, 1)
}
