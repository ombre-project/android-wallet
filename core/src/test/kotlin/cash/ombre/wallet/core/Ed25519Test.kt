// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Ed25519Test {
    private val prime = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val order = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val neutral = ByteArray(32).also { it[0] = 1 }

    private fun littleEndian(number: BigInteger) =
        ByteArray(32) { number.shiftRight(8 * it).and(BigInteger.valueOf(0xff)).toInt().toByte() }

    private fun number(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

    /** RFC 8032, section 7.1, test 1: the scalar is the clamped first half of SHA-512 of the seed. */
    @Test
    fun `public key of RFC 8032`() {
        val scalar = "307c83864f2833cb427a2ef1c00a013cfdff2768d980c0a3a520f006904de94f".unhex()
        assertEquals(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            Ed25519.encode(Ed25519.multiplyBase(scalar)).hex(),
        )
    }

    @Test
    fun `the group has order L`() {
        assertContentEquals(neutral, Ed25519.encode(Ed25519.multiplyBase(littleEndian(order))))
        assertContentEquals(neutral, Ed25519.encode(Ed25519.multiplyBase(ByteArray(32))))
        assertEquals("58" + "66".repeat(31), Ed25519.encode(Ed25519.multiplyBase(littleEndian(BigInteger.ONE))).hex())
    }

    @Test
    fun `sums and products of scalars are those of points`() {
        val sample = Sample(2)
        repeat(20) {
            val (a, b) = List(2) { sample.bytes(32) }
            val point = Ed25519.multiplyBase(a)
            val product = Ed25519.multiply(b, point)
            Ed25519.addTo(point, Ed25519.multiplyBase(b))
            val sum = littleEndian(number(a).add(number(b)).mod(order))
            assertContentEquals(Ed25519.encode(Ed25519.multiplyBase(sum)), Ed25519.encode(point))
            val both = littleEndian(number(a).multiply(number(b)).mod(order))
            assertContentEquals(Ed25519.encode(Ed25519.multiplyBase(both)), Ed25519.encode(product))
        }
    }

    @Test
    fun `multiplying leaves its input as it was`() {
        val point = Ed25519.multiplyBase(littleEndian(BigInteger.TEN))
        val scalar = Sample(3).bytes(32)
        val (before, scalarBefore) = Ed25519.encode(point) to scalar.copyOf()
        Ed25519.multiply(scalar, point)
        assertContentEquals(before, Ed25519.encode(point))
        assertContentEquals(scalarBefore, scalar)
    }

    @Test
    fun `points come back from their bytes`() {
        val sample = Sample(4)
        repeat(50) {
            val bytes = Ed25519.encode(Ed25519.multiplyBase(sample.bytes(32)))
            val point = assertNotNull(Ed25519.decode(bytes))
            assertContentEquals(bytes, Ed25519.encode(point))
            assertTrue(Ed25519.isKey(point))
        }
    }

    /**
     * Whether 32 bytes are the encoding of a point, straight from the definition: y below p, and an x with
     * x^2 = (y^2 - 1) / (d y^2 + 1), where d = -121665 / 121666. An x of 0 has no sign.
     */
    private fun isPoint(bytes: ByteArray): Boolean {
        val y = number(bytes).clearBit(255)
        if (y >= prime) return false
        val d = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(prime))
        val y2 = y.multiply(y)
        val divisor = y2.multiply(d).add(BigInteger.ONE).modInverse(prime)
        val x2 = y2.subtract(BigInteger.ONE).multiply(divisor).mod(prime)
        val half = prime.shiftRight(1)
        return if (x2.signum() == 0) !number(bytes).testBit(255) else x2.modPow(half, prime) == BigInteger.ONE
    }

    @Test
    fun `every point has one encoding`() {
        val sample = Sample(11)
        val numbers = (0L..40L).flatMap { listOf(BigInteger.valueOf(it), prime.add(BigInteger.valueOf(it - 21))) }
        val all = numbers.flatMap { listOf(littleEndian(it), littleEndian(it.setBit(255))) } +
            List(400) { sample.bytes(32) }
        var points = 0
        for (bytes in all) {
            val point = Ed25519.decode(bytes)
            assertEquals(isPoint(bytes), point != null, bytes.hex())
            if (point != null) {
                assertContentEquals(bytes, Ed25519.encode(point))
                points++
            }
        }
        assertTrue(points in 200..350, "$points of ${all.size}")
    }

    @Test
    fun `random numbers modulo L`() {
        val sample = Sample(5)
        repeat(2000) {
            val bytes = sample.bytes(32)
            assertEquals(number(bytes).mod(order), number(Ed25519.reduce(bytes)))
            assertEquals(number(bytes) < order, Ed25519.isScalar(bytes))
        }
        assertFalse(Ed25519.isScalar(ByteArray(32)))
    }
}
