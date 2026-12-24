// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.math.BigDecimal
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmountTest {
    private fun amount(atomic: Long) = assertNotNull(Amount.ofAtomic(atomic))

    @Test
    fun `from nothing to all coins`() {
        assertEquals(Amount.ZERO, amount(0))
        assertEquals(Amount.MAX, amount(1_000_000_000_000_000_000))
        assertEquals("1000000000", Amount.MAX.toString())
        for (wrong in listOf(-1, Long.MIN_VALUE, 1_000_000_000_000_000_001, Long.MAX_VALUE)) {
            assertNull(Amount.ofAtomic(wrong))
        }
    }

    @Test
    fun `random amounts agree with exact decimals`() {
        val random = Random(9)
        repeat(5000) {
            val atomic = (random.nextLong() ushr 1) % 1_000_000_000_000_000_001 shr random.nextInt(60)
            val amount = amount(atomic)
            val exact = BigDecimal.valueOf(atomic, 9)
            assertEquals(exact.toPlainString(), amount.toExactString())
            assertEquals(exact.stripTrailingZeros().toPlainString(), amount.toString())
            assertEquals(amount, Amount.parse(amount.toExactString()).value())
            assertEquals(amount, Amount.parse(amount.toString()).value())
        }
    }

    @Test
    fun `amounts can be compared`() {
        assertTrue(Amount.ZERO < amount(1))
        assertTrue(amount(2) > amount(1))
        assertEquals(listOf(amount(1), amount(2), amount(3)), listOf(amount(3), amount(1), amount(2)).sorted())
    }

    @Test
    fun `any white space around a number is left out`() {
        for (text in listOf("\t1.5\n", "\u00a01.5\u00a0", "  1.5")) {
            assertEquals(1_500_000_000, Amount.parse(text).value().atomic)
        }
    }
}
