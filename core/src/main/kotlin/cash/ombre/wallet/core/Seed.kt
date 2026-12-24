// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import java.util.zip.CRC32

/**
 * The 25 English words that stand for a wallet's spend key. The first 24 hold the key, and the last one repeats one
 * of them as a check.
 *
 * Seeds of the old Ombre chain are something else. Ombre's utils/ombre/legacy.py makes keys of them.
 */
public object Seed {
    public const val WORD_COUNT: Int = 25
    private const val KEY_WORDS = WORD_COUNT - 1
    private val BASE = SeedWords.list.size.toLong()

    /** Reads a seed. White space separates the words; capital letters do not matter; 3 letters of a word are enough. */
    public fun parse(text: CharSequence): Outcome<SecretKey, SeedProblem> {
        val numbers = IntArray(WORD_COUNT)
        val key = ByteArray(32)
        try {
            val problem = findWords(text, numbers)
            if (problem != null) return Outcome.Bad(problem)
            if (numbers[KEY_WORDS] != checkWord(numbers)) return Outcome.Bad(SeedProblem.Checksum)
            for (group in 0 until KEY_WORDS / 3) {
                val a = numbers[3 * group].toLong()
                val b = numbers[3 * group + 1].toLong()
                val c = numbers[3 * group + 2].toLong()
                val value = a + BASE * ((BASE - a + b) % BASE) + BASE * BASE * ((BASE - b + c) % BASE)
                if (value > 0xFFFF_FFFFL) return Outcome.Bad(SeedProblem.Value)
                for (i in 0..3) key[4 * group + i] = (value shr (8 * i)).toByte()
            }
            val spendKey = SecretKey.reduced(key) ?: return Outcome.Bad(SeedProblem.Value)
            return Outcome.Ok(spendKey)
        } finally {
            numbers.fill(0)
            key.fill(0)
        }
    }

    /** The 25 words of a spend key. The list is a secret; it holds the words of the word list, not copies of them. */
    public fun wordsOf(spendKey: SecretKey): List<String> {
        val key = spendKey.bytes()
        val numbers = IntArray(WORD_COUNT)
        for (group in 0 until KEY_WORDS / 3) {
            var value = 0L
            for (i in 3 downTo 0) value = (value shl 8) or (key[4 * group + i].toLong() and 0xff)
            val a = value % BASE
            val b = (value / BASE + a) % BASE
            val c = (value / BASE / BASE + b) % BASE
            numbers[3 * group] = a.toInt()
            numbers[3 * group + 1] = b.toInt()
            numbers[3 * group + 2] = c.toInt()
        }
        numbers[KEY_WORDS] = checkWord(numbers)
        return numbers.map { SeedWords.list[it] }.also { numbers.fill(0) }
    }

    private fun findWords(text: CharSequence, numbers: IntArray): SeedProblem? {
        var count = 0
        var unknown = 0
        var i = 0
        while (i < text.length) {
            if (text[i].isWhitespace()) {
                i++
                continue
            }
            val start = i
            while (i < text.length && !text[i].isWhitespace()) i++
            count++
            if (count > WORD_COUNT) continue
            numbers[count - 1] = SeedWords.find(text, start, i)
            if (numbers[count - 1] < 0 && unknown == 0) unknown = count
        }
        return when {
            count != WORD_COUNT -> SeedProblem.WordCount(count)
            unknown > 0 -> SeedProblem.UnknownWord(unknown)
            else -> null
        }
    }

    /** The word that has to come last: the CRC-32 of the first letters of the others picks one of them. */
    private fun checkWord(numbers: IntArray): Int {
        val letters = ByteArray(KEY_WORDS * SeedWords.PREFIX) {
            SeedWords.list[numbers[it / SeedWords.PREFIX]][it % SeedWords.PREFIX].code.toByte()
        }
        val crc = CRC32()
        crc.update(letters)
        letters.fill(0)
        return numbers[(crc.value % KEY_WORDS).toInt()]
    }
}

public sealed interface SeedProblem {
    /** Not 25 words, but [count]. */
    public data class WordCount(public val count: Int) : SeedProblem

    /** Word number [position], counted from 1, is not in the list. It is the first such word. */
    public data class UnknownWord(public val position: Int) : SeedProblem

    /** The last word does not fit the others: a word is wrong, or two have changed places. */
    public data object Checksum : SeedProblem

    /** The words are right one by one, but no wallet has them in this order. */
    public data object Value : SeedProblem
}
