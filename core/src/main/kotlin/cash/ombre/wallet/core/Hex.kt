// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** Hex digits. It makes no strings of its own, because what it reads and writes can be a private key. */
internal object Hex {
    private const val DIGITS = "0123456789abcdef"

    /** The bytes, or null if [text] has an odd length or anything but the digits 0-9, a-f and A-F. */
    fun decode(text: CharSequence): ByteArray? {
        if (text.length % 2 != 0) return null
        val bytes = ByteArray(text.length / 2)
        for (i in bytes.indices) {
            val high = valueOf(text[2 * i])
            val low = valueOf(text[2 * i + 1])
            if (high < 0 || low < 0) {
                bytes.fill(0)
                return null
            }
            bytes[i] = (high shl 4 or low).toByte()
        }
        return bytes
    }

    fun encode(bytes: ByteArray): CharArray =
        CharArray(2 * bytes.size) { DIGITS[(bytes[it / 2].toInt() shr (if (it % 2 == 0) 4 else 0)) and 0xf] }

    fun valueOf(digit: Char): Int = when (digit) {
        in '0'..'9' -> digit - '0'
        in 'a'..'f' -> digit - 'a' + 10
        in 'A'..'F' -> digit - 'A' + 10
        else -> -1
    }
}
