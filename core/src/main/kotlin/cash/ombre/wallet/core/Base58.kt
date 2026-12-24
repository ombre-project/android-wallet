// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/**
 * Base58 the way Ombre writes addresses: every 8 bytes become 11 characters, and a shorter last block becomes fewer.
 * It is not the Base58 of Bitcoin, which writes the whole input as one number.
 */
internal object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val BLOCK = 8
    private const val TEXT_BLOCK = 11

    /** The number of characters for a block of 0 to 8 bytes. */
    private val TEXT_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)

    fun encode(data: ByteArray): String = buildString {
        for (start in data.indices step BLOCK) {
            val size = minOf(BLOCK, data.size - start)
            var number = 0uL
            for (i in start until start + size) number = (number shl 8) or (data[i].toULong() and 0xFFuL)
            val block = CharArray(TEXT_SIZES[size]) { ALPHABET[0] }
            for (i in block.indices.reversed()) {
                block[i] = ALPHABET[(number % 58uL).toInt()]
                number /= 58uL
            }
            append(block)
        }
    }

    /** The bytes, or null for a character or a length that [encode] never writes, and for a block that is too large. */
    fun decode(text: String): ByteArray? {
        val lastSize = TEXT_SIZES.indexOf(text.length % TEXT_BLOCK)
        if (lastSize < 0) return null
        val data = ByteArray(text.length / TEXT_BLOCK * BLOCK + lastSize)
        for ((block, start) in (text.indices step TEXT_BLOCK).withIndex()) {
            val size = minOf(BLOCK, data.size - block * BLOCK)
            var number = 0uL
            for (i in start until minOf(start + TEXT_BLOCK, text.length)) {
                val digit = ALPHABET.indexOf(text[i])
                if (digit < 0 || number > (ULong.MAX_VALUE - digit.toULong()) / 58uL) return null
                number = number * 58uL + digit.toULong()
            }
            if (size < BLOCK && number shr (8 * size) != 0uL) return null
            for (i in 0 until size) data[block * BLOCK + i] = (number shr (8 * (size - 1 - i))).toByte()
        }
        return data
    }
}
