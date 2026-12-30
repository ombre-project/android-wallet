// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import java.io.File

/** The functions of bridge.cpp. Each is one call to the library. Their numbers there are the places in this list. */
internal enum class Function {
    FUNCTIONS, START, CREATE, RESTORE, RESTORE_FROM_KEYS, OPEN, IS_PASSWORD,
    CLOSE, SAVE, SET_PASSWORD, IS_WATCH_ONLY, WORDS, VIEW_KEY, SPEND_KEY,
    SET_NODE, CONNECTION, NODE_HEIGHT, REFRESH, HEIGHT, CHANGES, RESTORE_HEIGHT, SET_RESTORE_HEIGHT,
    BALANCE, ACCOUNTS, ADD_ACCOUNT, ADDRESSES, ADD_ADDRESS, ADDRESS, LABEL, SET_LABEL,
    HISTORY, SET_NOTE, ESTIMATE_FEE, PAY, SEND, DROP,
    TRANSACTION_KEY, CHECK_TRANSACTION_KEY, TRANSACTION_PROOF, CHECK_TRANSACTION_PROOF, SPEND_PROOF, CHECK_SPEND_PROOF,
    RESERVE_PROOF, CHECK_RESERVE_PROOF, SIGN, IS_SIGNATURE,
}

/** What bridge.cpp offers. The tests that need no wallet library have a stand-in. */
internal interface Calls {
    /** Calls one [Function]. [wallet] is 0 for those that need none. Only one thread at a time may use a wallet. */
    fun call(function: Int, wallet: Long, request: ByteArray): ByteArray?

    /** Tells a wallet to end its refresh soon. Any thread may do that, as long as the wallet is open. */
    fun stop(wallet: Long)

    /** The last block that a refresh has read. Any thread may ask, as long as the wallet is open. */
    fun height(wallet: Long): Long
}

/** The library itself. Loading it connects these functions with bridge.cpp. */
internal object Native : Calls {
    external override fun call(function: Int, wallet: Long, request: ByteArray): ByteArray?

    external override fun stop(wallet: Long)

    external override fun height(wallet: Long): Long

    fun load(file: File) {
        System.load(file.absolutePath)
        val names = call(Function.FUNCTIONS, 0) { List(index()) { text() } }
        check(names == Function.entries.map { it.name }) { "$file belongs to another version of this app" }
    }
}

/** The library has refused something. [message] is what it says, in English. It never leaves this module. */
internal class Refusal(override val message: String) : Exception(message)

/** Calls a function of the library, and overwrites what was sent and received. */
internal inline fun <T> Calls.call(
    function: Function, wallet: Long, request: Request = Request(), read: Answer.() -> T,
): T {
    val question = request.toBytes()
    val bytes = try {
        call(function.ordinal, wallet, question) ?: throw OutOfMemoryError("no memory for the library's answer")
    } finally {
        question.fill(0)
    }
    try {
        val answer = Answer(bytes)
        val isDone = answer.isDone()
        if (!isDone) throw Refusal(answer.text())
        return answer.read().also { answer.end() }
    } finally {
        bytes.fill(0)
    }
}

/** What a function needs, in the order in which bridge.cpp reads it. */
internal class Request {
    private val parts = ArrayList<ByteArray>()

    fun number(number: Long): Request = apply { parts.add(ByteArray(8) { (number ushr (56 - 8 * it)).toByte() }) }

    fun number(number: Int): Request = number(number.toLong())

    fun flag(flag: Boolean): Request = number(if (flag) 1 else 0)

    /** [text] is UTF-8. It is not copied before [toBytes]. */
    fun text(text: ByteArray): Request = number(text.size).apply { parts.add(text) }

    fun text(text: String): Request = text(text.encodeToByteArray())

    /** The only copy that this makes. Whoever gets it has to overwrite it. */
    fun toBytes(): ByteArray {
        val all = ByteArray(parts.sumOf { it.size })
        var end = 0
        for (part in parts) {
            part.copyInto(all, end)
            end += part.size
        }
        return all
    }
}

/** What a function gives. It has to be read to the end. */
internal class Answer(private val bytes: ByteArray) {
    private var next = 0

    fun isDone(): Boolean = bytes[next++].toInt() == 1

    fun number(): Long {
        var number = 0L
        repeat(8) { number = number shl 8 or (bytes[next++].toLong() and 0xff) }
        return number
    }

    /** A number that can be the place of something, or how many there are. */
    fun index(): Int = number().also { check(it in 0..Int.MAX_VALUE) { "$it is no index" } }.toInt()

    fun flag(): Boolean = number() != 0L

    fun text(): String = bytes().decodeToString()

    /** A copy, for a secret. Whoever gets it has to overwrite it. */
    fun bytes(): ByteArray {
        val size = index()
        next += size
        return bytes.copyOfRange(next - size, next)
    }

    fun texts(): List<String> = List(index()) { text() }

    fun end(): Unit = check(next == bytes.size) { "the answer is longer than expected" }
}
