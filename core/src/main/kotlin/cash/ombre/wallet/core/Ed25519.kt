// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/**
 * Arithmetic on Ed25519, the curve of Ombre's keys. It follows TweetNaCl by D. J. Bernstein, B. van Gastel,
 * W. Janssen, T. Lange, P. Schwabe and S. Smetsers, which is in the public domain.
 *
 * No branch and no array index depends on a secret number, so the time that a calculation takes says nothing about the
 * key. A point that [decode] reads is public, and there the code does branch.
 *
 * A number modulo p = 2^255 - 19 is an array of 16 digits of 16 bits. Digits can leave that range for a while; [carry]
 * brings them back.
 */
internal object Ed25519 {
    private const val DIGITS = 16

    private fun number(vararg digits: Int) = LongArray(DIGITS) { digits[it].toLong() }

    private val ONE = LongArray(DIGITS).also { it[0] = 1 }

    /** The constant d of the curve, and 2d. */
    private val D = number(
        0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070,
        0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203,
    )
    private val D2 = number(
        0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0,
        0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
    )

    /** The base point. */
    private val BASE_X = number(
        0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c,
        0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169,
    )
    private val BASE_Y = number(
        0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
        0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
    )

    /** A square root of -1. */
    private val ROOT = number(
        0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43,
        0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83,
    )

    /** L = 2^252 + 27742317777372353535851937790883648493, the order of the main group, in little-endian bytes. */
    private val ORDER = byteArrayOf(
        0xed.toByte(), 0xd3.toByte(), 0xf5.toByte(), 0x5c, 0x1a, 0x63, 0x12, 0x58,
        0xd6.toByte(), 0x9c.toByte(), 0xf7.toByte(), 0xa2.toByte(), 0xde.toByte(), 0xf9.toByte(), 0xde.toByte(), 0x14,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
    )

    /** A point in extended coordinates: x = X/Z, y = Y/Z, T = XY/Z. */
    class Point {
        val x = LongArray(DIGITS)
        val y = LongArray(DIGITS)
        val z = LongArray(DIGITS)
        val t = LongArray(DIGITS)

        fun set(other: Point) {
            other.x.copyInto(x)
            other.y.copyInto(y)
            other.z.copyInto(z)
            other.t.copyInto(t)
        }

        fun wipe() {
            x.fill(0)
            y.fill(0)
            z.fill(0)
            t.fill(0)
        }
    }

    // ------------------------------------------------------------------ Numbers modulo p

    private fun carry(o: LongArray) {
        for (i in 0 until DIGITS) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            if (i < DIGITS - 1) o[i + 1] += c - 1 else o[0] += 38 * (c - 1)
            o[i] -= c shl 16
        }
    }

    /** Swaps [a] and [b] if [bit] is 1, and does the same work if it is 0. */
    private fun swapIf(bit: Int, a: LongArray, b: LongArray) {
        val mask = -bit.toLong()
        for (i in 0 until DIGITS) {
            val change = mask and (a[i] xor b[i])
            a[i] = a[i] xor change
            b[i] = b[i] xor change
        }
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until DIGITS) o[i] = a[i] + b[i]
    }

    private fun subtract(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until DIGITS) o[i] = a[i] - b[i]
    }

    private fun multiply(o: LongArray, a: LongArray, b: LongArray) {
        val product = LongArray(2 * DIGITS - 1)
        for (i in 0 until DIGITS) for (j in 0 until DIGITS) product[i + j] += a[i] * b[j]
        for (i in 0 until DIGITS - 1) product[i] += 38 * product[i + DIGITS]
        product.copyInto(o, 0, 0, DIGITS)
        product.fill(0)
        carry(o)
        carry(o)
    }

    /** o = 1/a, as a^(p - 2). The exponent has every bit from 254 down to 0 except 4 and 2. */
    private fun invert(o: LongArray, a: LongArray) {
        val power = a.copyOf()
        for (bit in 253 downTo 0) {
            multiply(power, power, power)
            if (bit != 2 && bit != 4) multiply(power, power, a)
        }
        power.copyInto(o)
        power.fill(0)
    }

    /** o = a^((p - 5) / 8), the main part of a square root. The exponent has every bit from 251 to 0 except 1. */
    private fun rootPower(o: LongArray, a: LongArray) {
        val power = a.copyOf()
        for (bit in 250 downTo 0) {
            multiply(power, power, power)
            if (bit != 1) multiply(power, power, a)
        }
        power.copyInto(o)
        power.fill(0)
    }

    /** The number in 32 little-endian bytes, fully reduced. */
    private fun pack(a: LongArray): ByteArray {
        val t = a.copyOf()
        val m = LongArray(DIGITS)
        repeat(3) { carry(t) }
        repeat(2) {   // subtract p; keep the difference if it is not negative
            m[0] = t[0] - 0xffed
            for (i in 1 until DIGITS - 1) {
                m[i] = t[i] - 0xffff - ((m[i - 1] shr 16) and 1)
                m[i - 1] = m[i - 1] and 0xffff
            }
            m[15] = t[15] - 0x7fff - ((m[14] shr 16) and 1)
            val negative = ((m[15] shr 16) and 1).toInt()
            m[14] = m[14] and 0xffff
            swapIf(1 - negative, t, m)
        }
        val bytes = ByteArray(32) { (t[it shr 1] shr ((it and 1) shl 3)).toByte() }
        t.fill(0)
        m.fill(0)
        return bytes
    }

    /** Reads 32 little-endian bytes and leaves out the highest bit. */
    private fun unpack(o: LongArray, bytes: ByteArray) {
        for (i in 0 until DIGITS) {
            o[i] = (bytes[2 * i].toLong() and 0xff) or ((bytes[2 * i + 1].toLong() and 0xff) shl 8)
        }
        o[15] = o[15] and 0x7fff
    }

    private fun isSame(a: LongArray, b: LongArray): Boolean = pack(a).contentEquals(pack(b))

    private fun lowestBit(a: LongArray): Int = pack(a)[0].toInt() and 1

    // ------------------------------------------------------------------ Points

    /** p = p + q. The formula holds for every pair of points on the curve, equal ones too. */
    fun addTo(p: Point, q: Point) {
        val a = LongArray(DIGITS)
        val b = LongArray(DIGITS)
        val c = LongArray(DIGITS)
        val d = LongArray(DIGITS)
        val e = LongArray(DIGITS)
        val f = LongArray(DIGITS)
        val g = LongArray(DIGITS)
        val h = LongArray(DIGITS)
        subtract(a, p.y, p.x)
        subtract(e, q.y, q.x)
        multiply(a, a, e)
        add(b, p.x, p.y)
        add(e, q.x, q.y)
        multiply(b, b, e)
        multiply(c, p.t, q.t)
        multiply(c, c, D2)
        multiply(d, p.z, q.z)
        add(d, d, d)
        subtract(e, b, a)
        subtract(f, d, c)
        add(g, d, c)
        add(h, b, a)
        multiply(p.x, e, f)
        multiply(p.y, h, g)
        multiply(p.z, g, f)
        multiply(p.t, e, h)
        for (part in arrayOf(a, b, c, d, e, f, g, h)) part.fill(0)
    }

    /** scalar * point, for any 256-bit scalar in little-endian bytes. */
    fun multiply(scalar: ByteArray, point: Point): Point {
        val result = Point()
        ONE.copyInto(result.y)
        ONE.copyInto(result.z)
        val next = Point()
        next.set(point)
        for (i in 255 downTo 0) {
            val bit = (scalar[i shr 3].toInt() shr (i and 7)) and 1
            swapIf(bit, result, next)
            addTo(next, result)
            addTo(result, result)
            swapIf(bit, result, next)
        }
        next.wipe()
        return result
    }

    private fun swapIf(bit: Int, p: Point, q: Point) {
        swapIf(bit, p.x, q.x)
        swapIf(bit, p.y, q.y)
        swapIf(bit, p.z, q.z)
        swapIf(bit, p.t, q.t)
    }

    /** scalar * base point: the public key of a private one. */
    fun multiplyBase(scalar: ByteArray): Point {
        val base = Point()
        BASE_X.copyInto(base.x)
        BASE_Y.copyInto(base.y)
        ONE.copyInto(base.z)
        multiply(base.t, BASE_X, BASE_Y)
        return multiply(scalar, base)
    }

    /** The 32 bytes of a point: y, with the lowest bit of x as the highest bit. */
    fun encode(p: Point): ByteArray {
        val inverse = LongArray(DIGITS)
        val x = LongArray(DIGITS)
        val y = LongArray(DIGITS)
        invert(inverse, p.z)
        multiply(x, p.x, inverse)
        multiply(y, p.y, inverse)
        val bytes = pack(y)
        bytes[31] = (bytes[31].toInt() or (lowestBit(x) shl 7)).toByte()
        inverse.fill(0)
        x.fill(0)
        y.fill(0)
        return bytes
    }

    /**
     * The point that 32 bytes stand for, or null. Like ge_frombytes_vartime in Ombre's core, this takes a y below p
     * only, and no x = 0 with the sign bit set, so every point has one encoding.
     */
    fun decode(bytes: ByteArray): Point? {
        require(bytes.size == 32)
        val sign = (bytes[31].toInt() shr 7) and 1
        val p = Point()
        ONE.copyInto(p.z)
        unpack(p.y, bytes)
        val y = pack(p.y)
        y[31] = (y[31].toInt() or (sign shl 7)).toByte()
        if (!y.contentEquals(bytes)) return null

        // x^2 = (y^2 - 1) / (d y^2 + 1) = u / v, and x = u v^3 (u v^7)^((p - 5) / 8), perhaps times the root of -1
        val u = LongArray(DIGITS)
        val v = LongArray(DIGITS)
        multiply(u, p.y, p.y)
        multiply(v, u, D)
        subtract(u, u, ONE)
        add(v, v, ONE)
        val v3 = LongArray(DIGITS)
        multiply(v3, v, v)
        multiply(v3, v3, v)
        val x = p.x
        multiply(x, v3, v3)
        multiply(x, x, v)
        multiply(x, x, u)
        rootPower(x, x)
        multiply(x, x, v3)
        multiply(x, x, u)
        if (!isSquareRoot(x, u, v)) {
            multiply(x, x, ROOT)
            if (!isSquareRoot(x, u, v)) return null
        }
        if (lowestBit(x) != sign) {
            if (isSame(x, LongArray(DIGITS))) return null
            subtract(x, LongArray(DIGITS), x)
        }
        multiply(p.t, x, p.y)
        return p
    }

    /** Whether v x^2 = u. */
    private fun isSquareRoot(x: LongArray, u: LongArray, v: LongArray): Boolean {
        val square = LongArray(DIGITS)
        multiply(square, x, x)
        multiply(square, square, v)
        return isSame(square, u)
    }

    /**
     * Whether a point can be a public key in an address: in the main group, and not its neutral point. The core's
     * check_address asks the same. A point with a part of small order would be accepted by the curve alone.
     */
    fun isKey(p: Point): Boolean = !isNeutral(p) && isNeutral(multiply(ORDER, p))

    private fun isNeutral(p: Point): Boolean = isSame(p.x, LongArray(DIGITS)) && isSame(p.y, p.z)

    // ------------------------------------------------------------------ Scalars

    /** Whether 32 little-endian bytes are a number from 1 to L - 1. */
    fun isScalar(bytes: ByteArray): Boolean {
        require(bytes.size == 32)
        var bits = 0
        var borrow = 0
        for (i in 0 until 32) {
            bits = bits or bytes[i].toInt()
            borrow = ((bytes[i].toInt() and 0xff) - (ORDER[i].toInt() and 0xff) - borrow) ushr 31
        }
        return bits != 0 && borrow == 1
    }

    /**
     * 32 little-endian bytes modulo L: sc_reduce32 of Ombre's core.
     *
     * The number is n = m 2^252 + r, with m up to 15. Because L = 2^252 + c with a small c, n - m L = r - m c lies
     * between -15 c and 2^252. If that is negative, adding L once gives the result.
     */
    fun reduce(bytes: ByteArray): ByteArray {
        require(bytes.size == 32)
        val x = LongArray(33) { if (it < 32) bytes[it].toLong() and 0xff else 0 }
        val multiple = x[31] shr 4
        var carry = 0L
        for (i in 0 until 32) {
            x[i] += carry - multiple * (ORDER[i].toLong() and 0xff)
            carry = x[i] shr 8
            x[i] = x[i] and 0xff
        }
        for (i in 0 until 32) {   // the carry is now 0, or -1 for a negative number
            x[i] -= carry * (ORDER[i].toLong() and 0xff)
            x[i + 1] += x[i] shr 8
        }
        val result = ByteArray(32) { x[it].toByte() }
        x.fill(0)
        return result
    }
}
