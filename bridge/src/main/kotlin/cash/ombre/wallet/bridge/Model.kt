// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Address
import cash.ombre.wallet.core.Amount
import cash.ombre.wallet.logic.ConnectionProblem

/** Why something with a wallet did not work. */
public sealed interface WalletProblem {
    /** This build of the app may not use the network: mainnet has not launched, and regtest is for debug builds. */
    public data object NetworkNotAllowed : WalletProblem

    /** There is a file with this name already. It has not been touched. */
    public data object Exists : WalletProblem

    /** There is no such wallet. */
    public data object Missing : WalletProblem

    /** The app has this wallet open already. Two of them would overwrite each other's files. */
    public data object InUse : WalletProblem

    public data object WrongPassword : WalletProblem

    /**
     * What the library says cannot be right: the core calculates another address for these keys, a payment has another
     * amount than it should, or there are more coins than Ombre will ever have. Nobody should trust this wallet with
     * coins, or the node that it uses.
     */
    public data object Mismatch : WalletProblem

    /** Without the spend key, a wallet can only watch. */
    public data object WatchOnly : WalletProblem

    /** The node cannot be reached. */
    public data class Connection(public val reason: ConnectionProblem) : WalletProblem

    /** The node follows other rules than this app: one of them is too old. */
    public data object NodeVersion : WalletProblem

    /** The account does not have so much. [available] can be spent now, [total] has what is still locked, too. */
    public data class NotEnough(public val available: Amount, public val total: Amount) : WalletProblem

    /** An address with a payment ID has to be the only recipient of a payment. */
    public data object IntegratedNotAlone : WalletProblem

    /**
     * The payment, or a part of it, was not sent. [sent] has the IDs of the transactions that are on their way, [left]
     * has the others. If the connection broke off, one of those can have got to the node all the same: refresh first.
     */
    public data class NotSent(
        public val sent: List<String>, public val left: List<String>, public val text: String,
    ) : WalletProblem

    /** The wallet has been closed. */
    public data object Closed : WalletProblem

    /** Anything else, in the library's words, which are English. */
    public data class Other(public val text: String) : WalletProblem
}

/** How far a wallet is. It has read all blocks up to [height], and the node has [nodeHeight]. */
public class Progress(
    public val height: Long,
    public val nodeHeight: Long,
    /** Whether anything can have changed: there are new blocks, or a payment that waits for one. */
    public val hasNews: Boolean,
)

/** A part of a wallet with coins of its own. Payments do not mix the coins of two accounts. */
public class Account(
    public val number: Int,
    public val label: String,
    public val balance: Amount,
    /** What can be spent now. New coins are locked for 10 blocks, mined ones for 60. */
    public val available: Amount,
)

/** One of the many addresses of an account. */
public class OwnAddress(public val number: Int, public val label: String, public val address: Address)

/** Where coins go, and how many. */
public class Destination(public val address: Address, public val amount: Amount)

public enum class Priority {
    /** Low if the node has room for everything that waits, medium otherwise. */
    AUTOMATIC,
    LOW,
    MEDIUM,
    HIGH,
}

/** A payment that is ready, but has not been sent. */
public class Payment internal constructor(
    internal val number: Long,
    /** What the recipients get. */
    public val amount: Amount,
    public val fee: Amount,
    /** The IDs of its transactions. It has several if the coins do not fit into one. */
    public val ids: List<String>,
)

/** A payment in the history of a wallet. */
public class Transaction(
    public val id: String,
    public val isIncoming: Boolean,
    public val state: State,
    /** Whether the wallet got these coins as the reward for a block. */
    public val isMined: Boolean,
    /** Without the fee. */
    public val amount: Amount,
    /** What the sender paid. The recipient of a transaction that waits does not know it yet. */
    public val fee: Amount,
    /** The block that has it; 0 if none does. */
    public val height: Long,
    /** How many blocks have been added since, that one included. */
    public val confirmations: Long,
    /** A height, or a time in seconds since 1970 if it is 500,000,000 or more. Before that, nobody can spend it. */
    public val unlockTime: Long,
    /** In seconds since 1970. */
    public val time: Long,
    public val note: String,
    /** In 16 hex digits; null if there is none. */
    public val paymentId: String?,
    public val account: Int,
    /** The numbers of the wallet's own addresses that received it, or whose coins were spent. */
    public val addresses: Set<Int>,
    /** Where it went. Only the wallet that has sent it knows, and it does not get that back from its seed. */
    public val destinations: List<Pair<String, Amount>>,
) {
    public enum class State {
        /** On its way: no block has it yet. */
        WAITING,
        CONFIRMED,

        /** The network has dropped it. The coins are still there. */
        FAILED,
    }
}

/** What a transaction has brought to an address, as a transaction key or a proof shows. */
public class Receipt(
    public val received: Amount,
    /** Whether no block has it yet. */
    public val isWaiting: Boolean,
    public val confirmations: Long,
)

/** What somebody owned when he made a reserve proof, and how much of it he has spent since. */
public class Reserve(public val total: Amount, public val spent: Amount)
