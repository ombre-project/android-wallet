// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The known texts are those of the tests of Ombre's core (tests/unit_tests/base58.cpp). */
class Base58Test {
    private fun words(text: String) = text.trim().split(Regex("\\s+"))

    @Test
    fun `known texts`() {
        val known = words(
            """
            00=11 39=1z ff=5Q 0000=111 0039=11z 0100=15R ffff=LUv 000000=11111 000039=1111z 010000=11LUw ffffff=2UzHL
            00000039=11111z ffffffff=7YXq9G 0000000039=111111z ffffffffff=VtB5VXc 000000000039=11111111z
            ffffffffffff=3CUsUpv9t 00000000000039=111111111z ffffffffffffff=Ahg1opVcGW 0000000000000039=1111111111z
            ffffffffffffffff=jpXCZedGfVQ 0000000000000000=11111111111 0000000000000001=11111111112
            0000000000000008=11111111119 0000000000000009=1111111111A 000000000000003a=11111111121
            00ffffffffffffff=1Ahg1opVcGW 06156013762879f7=22222222222 05e022ba374b2a00=1z111111111
            ffffffffffffffffff=jpXCZedGfVQ5Q ffffffffffffffffffff=jpXCZedGfVQLUv
            ffffffffffffffffffffff=jpXCZedGfVQ2UzHL ffffffffffffffffffffffff=jpXCZedGfVQ7YXq9G
            ffffffffffffffffffffffffff=jpXCZedGfVQVtB5VXc ffffffffffffffffffffffffffff=jpXCZedGfVQ3CUsUpv9t
            ffffffffffffffffffffffffffffff=jpXCZedGfVQAhg1opVcGW
            ffffffffffffffffffffffffffffffff=jpXCZedGfVQjpXCZedGfVQ
            """,
        )
        for ((hex, text) in known.map { it.split('=') }) {
            assertEquals(text, Base58.encode(hex.unhex()))
            assertContentEquals(hex.unhex(), Base58.decode(text))
        }
    }

    @Test
    fun `texts that encode never writes`() {
        val refused = words(
            """
            1 z 5R zz LUw zzz 1111 zzzz 2UzHM zzzzz 7YXq9H zzzzzz VtB5VXd zzzzzzz 11111111 zzzzzzzz 3CUsUpv9u
            zzzzzzzzz Ahg1opVcGX zzzzzzzzzz jpXCZedGfVR zzzzzzzzzzz 01111111111 11111111110 11111011111 I1111111111
            O1111111111 l1111111111 _1111111111 123456789AB1 123456789ABz 123456789AB1111 123456789ABzzzz
            123456789AB11111111 123456789ABzzzzzzzz 123456789AB5R 123456789ABzz 123456789ABLUw 123456789ABzzz
            123456789AB2UzHM 123456789ABzzzzz 123456789AB7YXq9H 123456789ABzzzzzz 123456789ABVtB5VXd
            123456789ABzzzzzzz 123456789AB3CUsUpv9u 123456789ABzzzzzzzzz 123456789ABAhg1opVcGX 123456789ABzzzzzzzzzz
            123456789ABjpXCZedGfVR 123456789ABzzzzzzzzzzz zzzzzzzzzzz11 10 11I 11O11 11l111 11_11111111 1101111111111
            11I11111111111111 11O1111111111111111111 1111111111110 111111111111l1111 111111111111_111111111
            """,
        )
        for (text in refused + listOf(" 11", "11 ", "1 1", "1\u0661", "\uff11\uff11")) {
            assertNull(Base58.decode(text), text)
        }
    }

    @Test
    fun `every length comes back`() {
        val sample = Sample(6)
        for (size in 0..80) {
            for (data in listOf(ByteArray(size), ByteArray(size) { -1 }, sample.bytes(size))) {
                assertContentEquals(data, Base58.decode(Base58.encode(data)))
            }
        }
    }
}
