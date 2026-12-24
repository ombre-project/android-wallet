// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** Keccak-256 with the padding byte 0x01, as Ombre uses it. SHA3-256 pads with 0x06 and gives other hashes. */
internal object Keccak {
    private const val RATE = 136
    private val ROUND_CONSTANTS = longArrayOf(
        0x0000000000000001uL.toLong(), 0x0000000000008082uL.toLong(), 0x800000000000808AuL.toLong(),
        0x8000000080008000uL.toLong(), 0x000000000000808BuL.toLong(), 0x0000000080000001uL.toLong(),
        0x8000000080008081uL.toLong(), 0x8000000000008009uL.toLong(), 0x000000000000008AuL.toLong(),
        0x0000000000000088uL.toLong(), 0x0000000080008009uL.toLong(), 0x000000008000000AuL.toLong(),
        0x000000008000808BuL.toLong(), 0x800000000000008BuL.toLong(), 0x8000000000008089uL.toLong(),
        0x8000000000008003uL.toLong(), 0x8000000000008002uL.toLong(), 0x8000000000000080uL.toLong(),
        0x000000000000800AuL.toLong(), 0x800000008000000AuL.toLong(), 0x8000000080008081uL.toLong(),
        0x8000000000008080uL.toLong(), 0x0000000080000001uL.toLong(), 0x8000000080008008uL.toLong(),
    )

    /** Rotations, and the lanes they lead to, in the order in which rho and pi visit the lanes from lane 1 on. */
    private val ROTATIONS =
        intArrayOf(1, 3, 6, 10, 15, 21, 28, 36, 45, 55, 2, 14, 27, 41, 56, 8, 25, 43, 62, 18, 39, 61, 20, 44)
    private val LANES =
        intArrayOf(10, 7, 11, 17, 18, 3, 5, 16, 8, 21, 24, 4, 15, 23, 19, 13, 12, 2, 20, 14, 22, 9, 6, 1)

    /** The hash of all [parts], one after another. */
    fun hash(vararg parts: ByteArray): ByteArray {
        val state = LongArray(25)
        val column = LongArray(5)
        var position = 0
        for (part in parts) {
            for (byte in part) {
                state.mix(position, byte.toInt())
                if (++position == RATE) {
                    permute(state, column)
                    position = 0
                }
            }
        }
        state.mix(position, 0x01)
        state.mix(RATE - 1, 0x80)
        permute(state, column)
        val hash = ByteArray(32) { (state[it shr 3] ushr ((it and 7) shl 3)).toByte() }
        state.fill(0)
        column.fill(0)
        return hash
    }

    private fun LongArray.mix(position: Int, byte: Int) {
        this[position shr 3] = this[position shr 3] xor ((byte.toLong() and 0xFF) shl ((position and 7) shl 3))
    }

    private fun permute(a: LongArray, column: LongArray) {
        for (constant in ROUND_CONSTANTS) {
            for (x in 0..4) column[x] = a[x] xor a[x + 5] xor a[x + 10] xor a[x + 15] xor a[x + 20]
            for (x in 0..4) {
                val change = column[(x + 4) % 5] xor column[(x + 1) % 5].rotateLeft(1)
                for (y in 0..20 step 5) a[y + x] = a[y + x] xor change
            }
            var moving = a[1]
            for (i in 0..23) {
                val next = a[LANES[i]]
                a[LANES[i]] = moving.rotateLeft(ROTATIONS[i])
                moving = next
            }
            for (y in 0..20 step 5) {
                a.copyInto(column, 0, y, y + 5)
                for (x in 0..4) a[y + x] = column[x] xor (column[(x + 1) % 5].inv() and column[(x + 2) % 5])
            }
            a[0] = a[0] xor constant
        }
    }
}
