// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class KeccakTest {
    @Test
    fun `known hashes`() {
        assertEquals(
            "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470", Keccak.hash(ByteArray(0)).hex(),
        )
        assertEquals(
            "4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45",
            Keccak.hash("abc".encodeToByteArray()).hex(),
        )
    }

    /** Each hash goes into the next. The result is what keccak256() of tests/reference.py gives. */
    @Test
    fun `all lengths up to three blocks`() {
        var data = ByteArray(0)
        for (size in 0..408) data = Keccak.hash(ByteArray(size) { (it + size).toByte() }, data)
        assertEquals("82a4cc09de1e7d0f0dd5f2f6e3b4b52e98ee719228f71b700c94d93e0ffdced8", data.hex())
    }

    @Test
    fun `parts are hashed one after another`() {
        val data = Sample(1).bytes(300)
        for (cut in listOf(0, 1, 135, 136, 137, 272, 300)) {
            val parts = Keccak.hash(data.copyOf(cut), data.copyOfRange(cut, data.size))
            assertContentEquals(Keccak.hash(data), parts)
        }
    }
}
