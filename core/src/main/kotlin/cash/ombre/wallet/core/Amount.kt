// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** An amount of OMB, exact, from nothing to all coins that there will ever be. */
@JvmInline
public value class Amount private constructor(
    /** The amount in the smallest unit: 1 OMB is 1,000,000,000 of them. */
    public val atomic: Long,
) : Comparable<Amount> {
    override fun compareTo(other: Amount): Int = atomic.compareTo(other.atomic)

    /** With all 9 decimals, as Ombre's programs write it: `1.500000000`. */
    public fun toExactString(): String = "${atomic / COIN}.${(atomic % COIN).toString().padStart(DECIMALS, '0')}"

    /** With no more decimals than it needs: `1.5`. */
    override fun toString(): String = toExactString().trimEnd('0').trimEnd('.')

    public companion object {
        public const val DECIMALS: Int = 9
        private const val COIN = 1_000_000_000L
        private const val TOTAL_SUPPLY = 1_000_000_000L * COIN

        public val ZERO: Amount = Amount(0)
        public val MAX: Amount = Amount(TOTAL_SUPPLY)

        /** Null for a negative number and for more than all coins. */
        public fun ofAtomic(atomic: Long): Amount? = if (atomic in 0..TOTAL_SUPPLY) Amount(atomic) else null

        /**
         * Reads an amount such as `12`, `0.5`, `.5` or `1.50`, with a point as the decimal sign. It does not guess: a
         * comma, a sign, an exponent, a space inside, or a digit of another script is an error.
         */
        public fun parse(text: CharSequence): Outcome<Amount, AmountProblem> {
            val trimmed = text.trim()
            val point = trimmed.indexOf('.')
            val whole = if (point < 0) trimmed else trimmed.subSequence(0, point)
            val decimals = if (point < 0) "" else trimmed.subSequence(point + 1, trimmed.length)
            return when {
                whole.length + decimals.length == 0 || !isDigits(whole) || !isDigits(decimals) ->
                    Outcome.Bad(AmountProblem.FORMAT)
                decimals.length > DECIMALS && decimals.drop(DECIMALS).any { it != '0' } ->
                    Outcome.Bad(AmountProblem.TOO_PRECISE)
                else -> calculate(whole, decimals)
            }
        }

        private fun calculate(whole: CharSequence, decimals: CharSequence): Outcome<Amount, AmountProblem> {
            var atomic = 0uL   // the supply times 10, plus 9, still fits
            for (i in 0 until whole.length + DECIMALS) {
                val digit = if (i < whole.length) whole[i] else decimals.getOrElse(i - whole.length) { '0' }
                atomic = atomic * 10u + (digit - '0').toUInt()
                if (atomic > TOTAL_SUPPLY.toULong()) return Outcome.Bad(AmountProblem.TOO_LARGE)
            }
            return Outcome.Ok(Amount(atomic.toLong()))
        }

        private fun isDigits(text: CharSequence) = text.all { it in '0'..'9' }
    }
}

public enum class AmountProblem {
    /** Not a number with a decimal point. */
    FORMAT,

    /** More than 9 decimals. */
    TOO_PRECISE,

    /** More than all coins that there will ever be. */
    TOO_LARGE,
}
