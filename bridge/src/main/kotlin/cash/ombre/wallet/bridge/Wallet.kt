// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Address
import cash.ombre.wallet.core.Amount
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.core.SecretKey
import cash.ombre.wallet.core.Seed
import cash.ombre.wallet.core.WalletKeys
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.Relay
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * An open wallet. [WalletLibrary] opens it, and [close] has to end it.
 *
 * All functions wait until the wallet has done the work, so none of them is for the main thread. They can be called
 * from several threads, and take turns. A [refresh] can take minutes, but it makes way for the others and goes on after
 * them.
 *
 * What the chain does not know, such as notes and labels, is saved at once. The rest is saved with [save] and [close].
 */
public class Wallet private constructor(
    private val owner: Owner,
    private val file: File,
    public val network: Network,
    /** The address with number 0 in account 0. */
    public val address: Address,
    /**
     * Whether it lacks the spend key. It sees what comes in, but not what goes out. So its balance is too high after a
     * payment, and the change of that payment looks like one that comes in.
     */
    public val isWatchOnly: Boolean,
    height: Long,
) {
    @Volatile
    private var knownHeight = height

    @Volatile
    private var relay: Relay? = null
    private var changes = 0L
    private val ownAddresses = HashMap<Pair<Int, Int>, Address>()

    /** The wallet has read all blocks below this one. It grows during a [refresh]. The main thread may ask, too. */
    public val height: Long get() = maxOf(knownHeight, owner.height() + 1)

    /** False if a change did not get into the file: the phone's memory can be full. [save] tries again. */
    @Volatile
    public var isSaved: Boolean = true
        private set

    // ---------------------------------------------------------------- the node

    /**
     * From now on, the wallet reaches its node through [relay], and ends it when it is closed or gets another one. A
     * node of one's own gets to know more: only the user can say that it is one.
     *
     * This asks the node nothing yet, but it can take seconds: the library makes a key for encrypted connections, which
     * it does not need here. What the wallet knows already can be shown before that.
     */
    public fun connect(relay: Relay, isOwnNode: Boolean): Outcome<Unit, WalletProblem> {
        val result = ask {
            owner.call(Function.SET_NODE, Request().text(relay.address).flag(isOwnNode)) { }
            val last = this.relay
            this.relay = relay
            owner.cut = relay::cut
            last?.close() ?: Unit
        }
        if (result is Outcome.Bad) relay.close()
        return result
    }

    /** Reads what is new in the chain, and among the transactions that wait for a block. */
    public fun refresh(): Outcome<Progress, WalletProblem> = refresh(fromTheStart = false)

    /** Forgets what the wallet has found in the chain and reads it again, from [height] on. Notes and labels stay. */
    public fun rescan(height: Long): Outcome<Progress, WalletProblem> {
        val result = ask { owner.call(Function.SET_RESTORE_HEIGHT, Request().number(height)) { } }
        return if (result is Outcome.Bad) result else refresh(fromTheStart = true)
    }

    private fun refresh(fromTheStart: Boolean): Outcome<Progress, WalletProblem> =
        attempt { refreshToTheEnd(fromTheStart) }

    private fun refreshToTheEnd(fromTheStart: Boolean): Progress {
        var isRescan = fromTheStart
        var hasNews = false
        while (true) {
            val progress = owner.refresh {
                needNode()
                if (isRescan) knownHeight = 0
                try {
                    fromNode(Function.REFRESH, Request().flag(isRescan)) { }
                } finally {
                    isRescan = false
                    val before = knownHeight to changes
                    knownHeight = owner.call(Function.HEIGHT) { number() }
                    changes = owner.call(Function.CHANGES) { number() }
                    hasNews = hasNews || before != knownHeight to changes
                }
                Progress(knownHeight, owner.call(Function.NODE_HEIGHT) { number() }, hasNews)
            }
            if (progress != null) return progress
        }
    }

    /** Makes sure that there is a connection. The library would not say so if there is none, and do nothing instead. */
    private fun needNode() {
        when (owner.call(Function.CONNECTION) { index() }) {
            CONNECTED -> return
            OTHER_VERSION -> throw ProblemException(WalletProblem.NodeVersion)
            else -> throw ProblemException(WalletProblem.Connection(relay?.problem ?: ConnectionProblem.UNREACHABLE))
        }
    }

    /** Calls a function that asks the node. If the connection has ended in the middle of that, the relay knows why. */
    private fun <T> fromNode(function: Function, request: Request, read: Answer.() -> T): T = try {
        owner.call(function, request, read)
    } catch (e: Refusal) {
        throw relay?.problem?.let { ProblemException(WalletProblem.Connection(it)) } ?: e
    }

    private fun <T> askNode(function: Function, request: Request, read: Answer.() -> T): T {
        needNode()
        return fromNode(function, request, read)
    }

    // ---------------------------------------------------------------- accounts and addresses

    public fun accounts(): Outcome<List<Account>, WalletProblem> = ask {
        List(owner.call(Function.ACCOUNTS) { index() }) { number ->
            val label = owner.call(Function.LABEL, Request().number(number).number(0)) { text() }
            owner.call(Function.BALANCE, Request().number(number)) { Account(number, label, amount(), amount()) }
        }
    }

    /** Adds an account and gives its number. */
    public fun addAccount(label: String): Outcome<Int, WalletProblem> = change {
        owner.call(Function.ADD_ACCOUNT, Request().text(label)) { }
        owner.call(Function.ACCOUNTS) { index() } - 1
    }

    /**
     * All addresses of an account that the wallet has given out. The core calculates each of them, too: coins that go
     * to a wrong one would be lost.
     */
    public fun addresses(account: Int): Outcome<List<OwnAddress>, WalletProblem> = ask {
        List(owner.call(Function.ADDRESSES, Request().number(account)) { index() }) { ownAddress(account, it) }
    }

    public fun addAddress(account: Int, label: String): Outcome<OwnAddress, WalletProblem> = change {
        owner.call(Function.ADD_ADDRESS, Request().number(account).text(label)) { }
        ownAddress(account, owner.call(Function.ADDRESSES, Request().number(account)) { index() } - 1)
    }

    /** The label of address 0 is that of the whole account. */
    public fun setLabel(account: Int, number: Int, label: String): Outcome<Unit, WalletProblem> = change {
        owner.call(Function.SET_LABEL, Request().number(account).number(number).text(label)) { }
    }

    private fun ownAddress(account: Int, number: Int): OwnAddress {
        val place = Request().number(account).number(number)
        val address = ownAddresses.getOrPut(account to number) {
            val given = Address.parse(owner.call(Function.ADDRESS, place) { text() }, network).orMismatch()
            val expected = owner.call(Function.VIEW_KEY) { secretKey() }.use {
                WalletKeys.subaddress(network, address.spendKey, it, account, number)
            }
            if (given != expected) throw ProblemException(WalletProblem.Mismatch)
            given
        }
        return OwnAddress(number, owner.call(Function.LABEL, place) { text() }, address)
    }

    // ---------------------------------------------------------------- the history

    /** All payments, in no particular order. */
    public fun history(): Outcome<List<Transaction>, WalletProblem> = ask {
        owner.call(Function.HISTORY) { List(index()) { transaction() } }
    }

    private fun Answer.transaction(): Transaction {
        val id = text()
        val isIncoming = flag()
        val isWaiting = flag()
        val isFailed = flag()
        val isMined = flag()
        val amount = amount()
        val fee = amount()
        return Transaction(
            id, isIncoming,
            when {
                isFailed -> Transaction.State.FAILED
                isWaiting -> Transaction.State.WAITING
                else -> Transaction.State.CONFIRMED
            },
            isMined, amount, fee,
            height = number(),
            confirmations = number(),
            unlockTime = number(),
            time = number(),
            note = text(),
            paymentId = text().takeIf { it.isNotEmpty() && it != NO_PAYMENT_ID },
            account = index(),
            addresses = List(index()) { index() }.toSet(),
            destinations = List(index()) { text() to amount() },
        )
    }

    /** Writes a note to a payment. Only this wallet has it, and it does not come back with the words. */
    public fun setNote(id: String, note: String): Outcome<Unit, WalletProblem> = change {
        owner.call(Function.SET_NOTE, Request().text(id).text(note)) { }
    }

    // ---------------------------------------------------------------- payments

    /** The fee of a payment from one coin of the wallet to [destinations] recipients. Every further coin costs more. */
    public fun estimateFee(destinations: Int, priority: Priority): Outcome<Amount, WalletProblem> = ask {
        val request = Request().number(priority.ordinal).number(destinations)
        repeat(destinations) { request.text("").number(0) }
        askNode(Function.ESTIMATE_FEE, request) { amount() }
    }

    /**
     * Makes a payment, but does not send it. Every recipient gets the full amount, and the fee comes on top. The
     * payment waits for [send] or [drop]. The next one takes its place.
     */
    public fun prepare(
        destinations: List<Destination>, account: Int = 0, priority: Priority = Priority.AUTOMATIC,
    ): Outcome<Payment, WalletProblem> {
        require(destinations.isNotEmpty() && destinations.all { it.address.network == network })
        if (destinations.size > 1 && destinations.any { it.address.kind == Address.Kind.INTEGRATED }) {
            return Outcome.Bad(WalletProblem.IntegratedNotAlone)
        }
        val request = Request().number(priority.ordinal).number(account).flag(false).number(destinations.size)
        var sum = Amount.ZERO
        for (one in destinations) {
            request.text(one.address.toString()).number(one.amount.atomic)
            sum = Amount.ofAtomic(sum.atomic + one.amount.atomic) ?: return ask { throw notEnough(account) }
        }
        return prepare(request, account, sum)
    }

    /** Like [prepare], for everything that the account can spend now. The fee is a part of it. */
    public fun prepareAll(
        address: Address, account: Int = 0, priority: Priority = Priority.AUTOMATIC,
    ): Outcome<Payment, WalletProblem> {
        require(address.network == network)
        val request = Request().number(priority.ordinal).number(account).flag(true).number(1)
        return prepare(request.text(address.toString()).number(0), account, null)
    }

    private fun prepare(request: Request, account: Int, expected: Amount?): Outcome<Payment, WalletProblem> = ask {
        if (isWatchOnly) throw ProblemException(WalletProblem.WatchOnly)
        val payment = try {
            askNode(Function.PAY, request) { Payment(number(), amount(), amount(), texts()) }
        } catch (e: Refusal) {
            throw if (e.message.startsWith(NOT_ENOUGH)) notEnough(account) else e
        }
        if (payment.ids.isEmpty() || expected != null && expected != payment.amount) {
            owner.call(Function.DROP, Request().number(payment.number)) { }
            throw ProblemException(WalletProblem.Mismatch)
        }
        payment
    }

    private fun notEnough(account: Int) = owner.call(Function.BALANCE, Request().number(account)) {
        val total = amount()
        ProblemException(WalletProblem.NotEnough(available = amount(), total))
    }

    /** Sends a payment. After [WalletProblem.NotSent], it can be tried again. */
    public fun send(payment: Payment): Outcome<Unit, WalletProblem> = change {
        needNode()
        val (left, text) = owner.call(Function.SEND, Request().number(payment.number)) { texts() to text() }
        if (left.isNotEmpty()) throw ProblemException(WalletProblem.NotSent(payment.ids - left.toSet(), left, text))
    }

    /** Forgets a payment. Its coins can go into another one. */
    public fun drop(payment: Payment): Outcome<Unit, WalletProblem> = ask {
        owner.call(Function.DROP, Request().number(payment.number)) { }
    }

    // ---------------------------------------------------------------- proofs and signatures

    /** The key of a transaction that this wallet has sent. With it, everybody can see what an address got from it. */
    public fun transactionKey(id: String): Outcome<String, WalletProblem> = ask {
        owner.call(Function.TRANSACTION_KEY, Request().text(id)) { text() }
    }

    public fun checkTransactionKey(id: String, key: String, address: Address): Outcome<Receipt, WalletProblem> = ask {
        askNode(Function.CHECK_TRANSACTION_KEY, Request().text(id).text(key).text(address.toString())) { receipt() }
    }

    /**
     * Proves that a transaction has paid to [address]. For one that this wallet has sent, that has to be somebody
     * else's address. The proof is good for exactly this [message], which can be empty.
     */
    public fun transactionProof(id: String, address: Address, message: String): Outcome<String, WalletProblem> = ask {
        askNode(Function.TRANSACTION_PROOF, Request().text(id).text(address.toString()).text(message)) { text() }
    }

    /** Null if the proof is wrong. */
    public fun checkTransactionProof(
        id: String, address: Address, message: String, proof: String,
    ): Outcome<Receipt?, WalletProblem> = ask {
        val request = Request().text(id).text(address.toString()).text(message).text(proof)
        askNode(Function.CHECK_TRANSACTION_PROOF, request) {
            val isGood = flag()
            receipt().takeIf { isGood }
        }
    }

    /** Proves that this wallet has sent a transaction. */
    public fun spendProof(id: String, message: String): Outcome<String, WalletProblem> = ask {
        if (isWatchOnly) throw ProblemException(WalletProblem.WatchOnly)
        askNode(Function.SPEND_PROOF, Request().text(id).text(message)) { text() }
    }

    public fun checkSpendProof(id: String, message: String, proof: String): Outcome<Boolean, WalletProblem> = ask {
        askNode(Function.CHECK_SPEND_PROOF, Request().text(id).text(message).text(proof)) { flag() }
    }

    /** Proves that [account] has at least [amount]. */
    public fun reserveProof(account: Int, amount: Amount, message: String): Outcome<String, WalletProblem> =
        reserveProof(Request().flag(false).number(account).number(amount.atomic).text(message))

    /** Proves how much the whole wallet has. */
    public fun reserveProof(message: String): Outcome<String, WalletProblem> =
        reserveProof(Request().flag(true).number(0).number(0).text(message))

    private fun reserveProof(request: Request): Outcome<String, WalletProblem> = ask {
        if (isWatchOnly) throw ProblemException(WalletProblem.WatchOnly)
        askNode(Function.RESERVE_PROOF, request) { text() }
    }

    /** What the owner of [address], a standard address, had when he made the proof; null if the proof is wrong. */
    public fun checkReserveProof(
        address: Address, message: String, proof: String,
    ): Outcome<Reserve?, WalletProblem> = ask {
        val request = Request().text(address.toString()).text(message).text(proof)
        askNode(Function.CHECK_RESERVE_PROOF, request) {
            val isGood = flag()
            Reserve(amount(), amount()).takeIf { isGood }
        }
    }

    /** Signs a message with the key of one of the wallet's own addresses. */
    public fun sign(message: String, address: Address): Outcome<String, WalletProblem> = ask {
        if (isWatchOnly) throw ProblemException(WalletProblem.WatchOnly)
        owner.call(Function.SIGN, Request().text(message).text(address.toString())) { text() }
    }

    public fun isSignature(
        message: String, address: Address, signature: String,
    ): Outcome<Boolean, WalletProblem> = ask {
        owner.call(Function.IS_SIGNATURE, Request().text(message).text(address.toString()).text(signature)) { flag() }
    }

    // ---------------------------------------------------------------- keys and files

    /** The 25 words; null if the wallet has none, because it can only watch or was made from keys without words. */
    public fun words(): Outcome<List<String>?, WalletProblem> = keys { viewKey, spendKey ->
        val publicViewKey = viewKey.publicKey()
        spendKey?.takeIf { key -> WalletKeys.viewKeyOf(key).use { it.publicKey() } == publicViewKey }?.let(Seed::wordsOf)
    }

    /** Lends the private keys to [use] and overwrites them as soon as that is done. The second one is the spend key. */
    public fun <T> keys(use: (SecretKey, SecretKey?) -> T): Outcome<T, WalletProblem> =
        ask { owner.lendKeys(isWatchOnly, use) }

    /** The wallet does not look for coins before this height. Whoever restores it needs to know that. */
    public fun restoreHeight(): Outcome<Long, WalletProblem> = ask { owner.call(Function.RESTORE_HEIGHT) { number() } }

    /** From now on, the files need this password. */
    public fun setPassword(password: ByteArray): Outcome<Unit, WalletProblem> = ask {
        saving { owner.call(Function.SET_PASSWORD, Request().text(password)) { } }
    }

    public fun save(): Outcome<Unit, WalletProblem> = ask { saving { owner.call(Function.SAVE) { } } }

    /** Saves the wallet and closes it. It is closed even if it could not be saved. */
    public fun close(): Outcome<Unit, WalletProblem> = ask {
        try {
            saving { owner.close(save = true) }
        } catch (e: Refusal) {
            owner.close(save = false)
            throw e
        } finally {
            owner.end()
            relay?.close()
        }
    }

    private inline fun saving(how: () -> Unit) {
        isSaved = false
        how()
        sync()
        isSaved = true
    }

    /**
     * Waits until the phone has really written the files. The library leaves it to Android when that happens, and if
     * the phone goes off before, they can be empty.
     */
    internal fun sync(): Unit = try {
        for (one in listOf(file, keysOf(file))) RandomAccessFile(one, "rw").use { it.fd.sync() }
    } catch (e: IOException) {
        throw Refusal("the phone did not write the files: ${e.message}")
    }

    // ---------------------------------------------------------------- helpers

    private fun <T> ask(what: () -> T): Outcome<T, WalletProblem> = attempt { owner.run(what) }

    /** For what the chain does not know. It is saved at once, whether [what] has got to its end or not. */
    private fun <T> change(what: () -> T): Outcome<T, WalletProblem> = ask {
        try {
            what()
        } finally {
            try {
                saving { owner.call(Function.SAVE) { } }
            } catch (_: Refusal) {
                // isSaved says so
            }
        }
    }

    private fun Answer.receipt(): Receipt = Receipt(amount(), flag(), number())

    internal companion object {
        private const val CONNECTED = 1
        private const val OTHER_VERSION = 2
        private const val NO_PAYMENT_ID = "0000000000000000"

        /** How the library begins to say that. It has no other way. */
        private const val NOT_ENOUGH = "not enough money to transfer"

        /** Makes a [Wallet] of the one that [owner] has opened, if its address and its keys belong together. */
        fun verified(owner: Owner, file: File, network: Network, expected: Address?): Wallet {
            val isWatchOnly = owner.call(Function.IS_WATCH_ONLY) { flag() }
            val address = Address.parse(
                owner.call(Function.ADDRESS, Request().number(0).number(0)) { text() }, network,
            ).orMismatch()
            val isRight = owner.lendKeys(isWatchOnly) { viewKey, spendKey ->
                WalletKeys.problemWith(address, viewKey, spendKey) == null
            }
            if (!isRight || expected != null && expected != address) throw ProblemException(WalletProblem.Mismatch)
            return Wallet(owner, file, network, address, isWatchOnly, owner.call(Function.HEIGHT) { number() })
        }

        private fun <T> Owner.lendKeys(isWatchOnly: Boolean, use: (SecretKey, SecretKey?) -> T): T =
            call(Function.VIEW_KEY) { secretKey() }.use { viewKey ->
                if (isWatchOnly) use(viewKey, null)
                else call(Function.SPEND_KEY) { secretKey() }.use { spendKey -> use(viewKey, spendKey) }
            }
    }
}

/** The file of a wallet that has its keys. */
internal fun keysOf(file: File) = File(file.path + ".keys")

/** An amount that the library gives. There is none above the supply. */
private fun Answer.amount(): Amount = Amount.ofAtomic(number()) ?: throw ProblemException(WalletProblem.Mismatch)
