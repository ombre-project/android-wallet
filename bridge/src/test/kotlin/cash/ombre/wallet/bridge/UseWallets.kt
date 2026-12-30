// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Address
import cash.ombre.wallet.core.Amount
import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.core.SecretKey
import cash.ombre.wallet.core.Seed
import cash.ombre.wallet.logic.NodeAddress
import cash.ombre.wallet.logic.ProxyAddress
import cash.ombre.wallet.logic.Relay
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * For tests/bridge_check.py: does what that script says with the real library, in the way the app does it. The
 * arguments are the library's file and the folder for its own files.
 *
 * Every line of the input is a JSON list: a number, what to do, the file of a wallet, and what else it takes. The
 * answer is a line with the number and the result, or the problem. Every line has a thread of its own, so that several
 * can be under way at the same time.
 */
fun main(vararg arguments: String) {
    val library = WalletLibrary.load(File(arguments[0]), File(arguments[1]), BuildKind.DEBUG)
    val wallets = ConcurrentHashMap<String, Wallet>()
    val payments = ConcurrentHashMap<String, Payment>()
    say(JsonPrimitive("ready"))
    for (line in generateSequence(::readlnOrNull)) {
        val words = Json.parseToJsonElement(line).jsonArray
        thread {
            val result = try {
                Command(library, wallets, payments, words[1].text, words[2].text, words.drop(3)).result()
            } catch (e: Throwable) {
                JsonObject(mapOf("exception" to JsonPrimitive(e.stackTraceToString())))
            }
            say(JsonArray(listOf(words[0], result)))
        }
    }
}

private fun say(what: JsonElement) = synchronized(System.out) { println(what) }

private val JsonElement.text get() = jsonPrimitive.content
private val JsonElement.orNull get() = takeIf { it != JsonNull }

private fun <T> Outcome<T, *>.good(): T = (this as Outcome.Ok).value

/** Kotlin's value as JSON. A list of strings and numbers is enough for this. */
private fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    Unit -> JsonPrimitive("done")
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Amount -> JsonPrimitive(value.atomic)
    is Map<*, *> -> JsonObject(value.entries.associate { "${it.key}" to json(it.value) })
    is Collection<*> -> JsonArray(value.map(::json))
    is Pair<*, *> -> json(value.toList())
    is SecretKey -> json(value.toBytes().decodeToString())
    is Account -> json(mapOf("number" to value.number, "label" to value.label, "balance" to value.balance, "available" to value.available))
    is OwnAddress -> json(listOf(value.number, value.label, value.address))
    is Progress -> json(mapOf("height" to value.height, "nodeHeight" to value.nodeHeight, "hasNews" to value.hasNews))
    is Payment -> json(mapOf("amount" to value.amount, "fee" to value.fee, "ids" to value.ids))
    is Receipt -> json(listOf(value.received, value.isWaiting, value.confirmations))
    is Reserve -> json(listOf(value.total, value.spent))
    is Transaction -> json(mapOf(
        "id" to value.id, "isIncoming" to value.isIncoming, "state" to value.state, "isMined" to value.isMined,
        "amount" to value.amount, "fee" to value.fee, "height" to value.height, "confirmations" to value.confirmations,
        "unlockTime" to value.unlockTime, "time" to value.time, "note" to value.note, "paymentId" to value.paymentId,
        "account" to value.account, "addresses" to value.addresses, "destinations" to value.destinations,
    ))
    else -> JsonPrimitive("$value")
}

private class Command(
    private val library: WalletLibrary,
    private val wallets: MutableMap<String, Wallet>,
    private val payments: MutableMap<String, Payment>,
    private val what: String,
    private val file: String,
    private val rest: List<JsonElement>,
) {
    private fun text(place: Int) = rest[place].text
    private fun int(place: Int) = rest[place].jsonPrimitive.int
    private fun long(place: Int) = rest[place].jsonPrimitive.long
    private fun password(place: Int) = text(place).encodeToByteArray()
    private fun network(place: Int) = Network.entries.first { it.nettype == text(place) }

    /** For the restored ones, the network is not known here. */
    private fun address(place: Int, network: Network = wallets.getValue(file).network) = Address.parse(text(place), network).good()
    private fun amount(element: JsonElement) = Amount.ofAtomic(element.jsonPrimitive.long)!!

    fun result(): JsonElement = when (val result = run()) {
        is Outcome.Bad<*> -> JsonObject(mapOf("problem" to JsonPrimitive("${result.reason}")))
        is Outcome.Ok<*> -> json(result.value)
        else -> json(result)
    }

    private fun opened(result: Outcome<Wallet, WalletProblem>) = when (result) {
        is Outcome.Bad -> result
        is Outcome.Ok -> {
            wallets[file] = result.value
            listOf(result.value.address, result.value.isWatchOnly, result.value.height)
        }
    }

    private fun run(): Any? = when (what) {
        "create" -> opened(library.create(File(file), password(1), network(0), long(2)))
        "restore" -> opened(library.restore(File(file), password(1), network(0), Seed.parse(text(2)).good(), long(3)))
        "restore from keys" -> opened(library.restore(
            File(file), password(1), address(2, network(0)), SecretKey.fromHex(text(3))!!,
            rest[4].orNull?.let { SecretKey.fromHex(it.text)!! }, long(5),
        ))
        "open" -> opened(library.open(File(file), password(1), network(0)))
        "rebuild" -> opened(library.rebuild(File(file), password(1), network(0)))
        "use and forget" -> useAndForget()
        "broken requests" -> brokenRequests()
        else -> use(wallets.getValue(file))
    }

    /** What bridge.cpp says to requests that no code of this app sends. */
    private fun brokenRequests(): List<String> {
        fun answer(function: Int, request: Request = Request()) =
            Answer(Native.call(function, 0, request.toBytes())!!).run { check(!isDone()); text() }
        return listOf(
            answer(-1), answer(Function.entries.size), answer(Function.ACCOUNTS.ordinal),
            answer(Function.FUNCTIONS.ordinal, Request().number(1)),
            answer(Function.OPEN.ordinal, Request().number(0).number(1)),
            answer(Function.OPEN.ordinal, Request().number(0).number(-1)),
            answer(Function.OPEN.ordinal, Request().number(3)),
            answer(Function.OPEN.ordinal, Request().number(1L shl 32)),
        )
    }

    /**
     * Does everything that has to do with secrets, and closes the wallets. After that, this process must not have any of
     * the secrets in its memory. The answer has the address, and the password in a form that nobody takes for it.
     */
    private fun useAndForget(): List<Any> {
        val random = SecureRandom()
        val password = ByteArray(32) { ('a'.code + random.nextInt(26)).toByte() }
        library.create(File(file), password, network(0), 0).good().close().good()
        val wallet = library.open(File(file), password, network(0)).good()
        wallet.words().good()
        wallet.keys { viewKey, spendKey ->
            library.restore(File("$file 2"), password, network(0), spendKey!!, 0).good().close().good()
            library.restore(File("$file 3"), password, wallet.address, viewKey, spendKey, 0).good().close().good()
        }.good()
        wallet.sign("", wallet.address).good()
        wallet.setPassword(password).good()
        wallet.close().good()
        return listOf(wallet.address, List(32) { password[it].toInt() xor 0x55 }).also { password.fill(0) }
    }

    private fun use(wallet: Wallet): Any? = when (what) {
        "connect" -> {
            val node = NodeAddress.parse(text(0), wallet.network.rpcPort).good()
            val proxy = rest[1].orNull?.let { ProxyAddress.parse(it.text).good() }
            wallet.connect(Relay(node, proxy), isOwnNode = rest[2].text.toBoolean())
        }
        "refresh" -> wallet.refresh()
        "rescan" -> wallet.rescan(long(0))
        "height" -> wallet.height
        "is saved" -> wallet.isSaved
        "accounts" -> wallet.accounts()
        "add account" -> wallet.addAccount(text(0))
        "addresses" -> wallet.addresses(int(0))
        "add address" -> wallet.addAddress(int(0), text(1))
        "set label" -> wallet.setLabel(int(0), int(1), text(2))
        "history" -> wallet.history()
        "set note" -> wallet.setNote(text(0), text(1))
        "estimate fee" -> wallet.estimateFee(int(0), Priority.valueOf(text(1)))
        "prepare" -> {
            val destinations = rest[0].jsonArray.map { one ->
                Destination(Address.parse(one.jsonArray[0].text, wallet.network).good(), amount(one.jsonArray[1]))
            }
            prepared(wallet.prepare(destinations, int(1), Priority.valueOf(text(2))))
        }
        "prepare all" -> prepared(wallet.prepareAll(address(0), int(1), Priority.valueOf(text(2))))
        "send" -> wallet.send(payments.getValue(text(0)))
        "drop" -> wallet.drop(payments.getValue(text(0)))
        "transaction key" -> wallet.transactionKey(text(0))
        "check transaction key" -> wallet.checkTransactionKey(text(0), text(1), address(2))
        "transaction proof" -> wallet.transactionProof(text(0), address(1), text(2))
        "check transaction proof" -> wallet.checkTransactionProof(text(0), address(1), text(2), text(3))
        "spend proof" -> wallet.spendProof(text(0), text(1))
        "check spend proof" -> wallet.checkSpendProof(text(0), text(1), text(2))
        "reserve proof" -> if (rest.size == 1) wallet.reserveProof(text(0)) else wallet.reserveProof(int(0), amount(rest[1]), text(2))
        "check reserve proof" -> wallet.checkReserveProof(address(0), text(1), text(2))
        "sign" -> wallet.sign(text(0), address(1))
        "is signature" -> wallet.isSignature(text(0), address(1), text(2))
        "words" -> wallet.words()
        "keys" -> wallet.keys { viewKey, spendKey -> json(listOf(viewKey, spendKey)) }
        "restore height" -> wallet.restoreHeight()
        "set password" -> wallet.setPassword(password(0))
        "save" -> wallet.save()
        "close" -> wallet.close()
        else -> error("nobody knows how to $what")
    }

    /** The ID of a payment's first transaction is its name here. */
    private fun prepared(result: Outcome<Payment, WalletProblem>) = result.also {
        if (it is Outcome.Ok) payments[it.value.ids[0]] = it.value
    }
}
