// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SeedTest {
    private val key = KnownWallet.spendKey
    private val words = Seed.wordsOf(key)

    private fun spendHex(text: CharSequence) = Seed.parse(text).value().bytes().hex()

    @Test
    fun `the word list`() {
        val list = SeedWords.list
        assertEquals(1626, list.size)
        assertEquals(list.sorted(), list)
        assertEquals(list.size, list.map { it.take(3) }.distinct().size)
        assertTrue(list.all { word -> word.length in 4..12 && word.all { it in 'a'..'z' } })
    }

    @Test
    fun `every word is found by itself, by its beginnings and by nothing else`() {
        for ((number, word) in SeedWords.list.withIndex()) {
            fun find(text: String) = SeedWords.find("..$text..", 2, 2 + text.length)
            for (size in 3..word.length) {
                assertEquals(number, find(word.take(size)))
                assertEquals(number, find(word.take(size).uppercase()))
            }
            for (wrong in listOf("", word.take(1), word.take(2), word + "s", word.dropLast(1) + "-", " $word")) {
                assertEquals(-1, find(wrong), wrong)
            }
        }
        for (wrong in listOf("aaa", "zzz", "ABC", "[[[", "```", "{{{", "\u00e9t\u00e9", "\u212aey")) {
            assertEquals(-1, SeedWords.find(wrong, 0, wrong.length), wrong)
        }
    }

    @Test
    fun `random keys come back from their words`() {
        val sample = Sample(8)
        repeat(500) {
            val key = sample.secretKey()
            val words = Seed.wordsOf(key)
            assertEquals(25, words.size)
            assertEquals(key.bytes().hex(), spendHex(words.joinToString(" ")))
        }
    }

    @Test
    fun `any white space separates words`() {
        for (space in listOf(" ", "\n", "\t", "\r\n", "   ", "\u00a0", " \u2003 ")) {
            assertEquals(key.bytes().hex(), spendHex(words.joinToString(space)))
            assertEquals(key.bytes().hex(), spendHex(space + words.joinToString(space) + space))
        }
        assertEquals(key.bytes().hex(), spendHex(StringBuilder(words.joinToString(" "))))
    }

    @Test
    fun `the first unknown word is named by its position`() {
        for (position in 1..25) {
            val wrong = words.mapIndexed { i, word -> if (i + 1 >= position) "ombre" else word }.joinToString(" ")
            assertEquals(SeedProblem.UnknownWord(position), Seed.parse(wrong).reason())
        }
        assertEquals(SeedProblem.WordCount(1), Seed.parse("ombre").reason())
        assertEquals(SeedProblem.WordCount(1000), Seed.parse("abbey ".repeat(1000)).reason())
    }

    /** The last word is one of 24, so about one mistake in 24 goes unnoticed. The address then shows it. */
    @Test
    fun `most mistakes with known words are noticed`() {
        var unnoticed = 0
        for (i in 0 until 24) {
            for (other in listOf("abbey", "nearby", "zoom") - words[i]) {
                val wrong = words.toMutableList().also { it[i] = other }.joinToString(" ")
                when (val result = Seed.parse(wrong)) {
                    is Outcome.Ok -> unnoticed++
                    is Outcome.Bad -> assertTrue(result.reason in listOf(SeedProblem.Checksum, SeedProblem.Value))
                }
            }
        }
        assertTrue(unnoticed in 0..12, "$unnoticed of about 70")
    }
}
