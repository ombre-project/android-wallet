// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.core.SecretKey

// Secrets go over the border as bytes, never as strings, because nobody can overwrite those.

/** The hex digits of a key. Whoever gets them has to overwrite them. */
internal fun SecretKey.toBytes(): ByteArray {
    val digits = toHex()
    return ByteArray(digits.size) { digits[it].code.toByte() }.also { digits.fill('0') }
}

/** The words with a space between them. Whoever gets them has to overwrite them. */
internal fun List<String>.toBytes(): ByteArray {
    val bytes = ByteArray(sumOf { it.length + 1 } - 1) { ' '.code.toByte() }
    var next = 0
    for (word in this) {
        for (letter in word) bytes[next++] = letter.code.toByte()
        next++
    }
    return bytes
}

/** Bytes as the characters from 0 to 127, for the core's functions that read a secret. It copies nothing. */
internal class Ascii(private val bytes: ByteArray, private val start: Int = 0, end: Int = bytes.size) : CharSequence {
    override val length: Int = end - start

    override fun get(index: Int): Char = bytes[start + index].toInt().toChar()

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        Ascii(bytes, start + startIndex, start + endIndex)

    override fun toString(): String = "Ascii(hidden)"
}

/** Reads the secret that the library gives, and overwrites it. */
internal fun <T> Answer.secret(read: (CharSequence) -> T): T {
    val bytes = bytes()
    try {
        return read(Ascii(bytes))
    } finally {
        bytes.fill(0)
    }
}

/** A key that the library gives. */
internal fun Answer.secretKey(): SecretKey =
    secret { SecretKey.fromHex(it) } ?: throw ProblemException(WalletProblem.Mismatch)

internal fun <T> Outcome<T, *>.orMismatch(): T =
    (this as? Outcome.Ok)?.value ?: throw ProblemException(WalletProblem.Mismatch)
