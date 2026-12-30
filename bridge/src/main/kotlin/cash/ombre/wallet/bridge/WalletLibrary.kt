// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Address
import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.core.SecretKey
import cash.ombre.wallet.core.Seed
import cash.ombre.wallet.core.WalletKeys
import java.io.File

/**
 * Ombre's wallet library. It makes, restores and opens wallets. There is one for the whole app.
 *
 * A wallet has two files, and the password encrypts both. The one with `.keys` at the end of its name has the keys. The
 * other one has what the wallet has found in the chain, and what its owner has written to it.
 *
 * All functions take a second or more on a phone.
 */
public class WalletLibrary internal constructor(private val calls: Calls, private val build: BuildKind) {
    /**
     * The files of the wallets that are open. The library's own lock is no help: it only keeps other processes out, and
     * [Wallet.sync] ends it. No other process gets to these files, because the app has only one.
     */
    private val inUse = HashSet<File>()

    /**
     * Makes a new wallet. It does not look for coins before [height], which is the chain's height today. The words of
     * the wallet, [Wallet.words], are the only way back if the phone is lost.
     */
    public fun create(file: File, password: ByteArray, network: Network, height: Long): Outcome<Wallet, WalletProblem> =
        begin(file, network, isNew = true) { number ->
            open(Function.CREATE, Request().number(number).text(file.path).text(password))
            // With the password, the library writes the height into the file with the keys, too.
            call(Function.SET_RESTORE_HEIGHT, Request().number(height)) { }
            call(Function.SET_PASSWORD, Request().text(password)) { }
            call(Function.WORDS) { secret { Seed.parse(it) } }.orMismatch().use { addressOf(network, it) }
        }

    /** Brings back a wallet from the [spendKey] that its words stand for. It looks for coins from [height] on. */
    public fun restore(
        file: File, password: ByteArray, network: Network, spendKey: SecretKey, height: Long,
    ): Outcome<Wallet, WalletProblem> = begin(file, network, isNew = true) { number ->
        // The library reads the words, too, and the address shows whether it has read the same as the core.
        val words = Seed.wordsOf(spendKey).toBytes()
        val request = Request().number(number).text(file.path).text(password).text(words).number(height)
        try {
            open(Function.RESTORE, request)
        } finally {
            words.fill(0)
        }
        addressOf(network, spendKey)
    }

    /** Brings back a wallet from its address and its keys. Without a [spendKey], it can only watch. */
    public fun restore(
        file: File, password: ByteArray, address: Address, viewKey: SecretKey, spendKey: SecretKey?, height: Long,
    ): Outcome<Wallet, WalletProblem> = begin(file, address.network, isNew = true) { number ->
        if (WalletKeys.problemWith(address, viewKey, spendKey) != null) throw ProblemException(WalletProblem.Mismatch)
        val view = viewKey.toBytes()
        val spend = spendKey?.toBytes() ?: ByteArray(0)
        val request = Request().number(number).text(file.path).text(password).text(address.toString())
        try {
            open(Function.RESTORE_FROM_KEYS, request.text(view).text(spend).number(height))
        } finally {
            view.fill(0)
            spend.fill(0)
        }
        address
    }

    public fun open(file: File, password: ByteArray, network: Network): Outcome<Wallet, WalletProblem> =
        begin(file, network, isNew = false) { number ->
            openFiles(file, password, number)
            null
        }

    /**
     * Opens a wallet that [open] does not open because the file without `.keys` is damaged. That file is kept under
     * another name, and the wallet looks for its coins in the chain again. What the chain does not know is lost: notes,
     * labels, and where payments went.
     */
    public fun rebuild(file: File, password: ByteArray, network: Network): Outcome<Wallet, WalletProblem> =
        begin(file, network, isNew = false) { number ->
            val damaged = File(file.path + ".damaged")
            damaged.delete()
            val hasMoved = file.renameTo(damaged)
            try {
                openFiles(file, password, number)
            } catch (e: Exception) {
                if (hasMoved) damaged.renameTo(file)
                throw e
            }
            null
        }

    private fun Owner.openFiles(file: File, password: ByteArray, network: Int) {
        try {
            open(Function.OPEN, Request().number(network).text(file.path).text(password))
        } catch (e: Refusal) {
            val isPassword = try {
                callWithout(Function.IS_PASSWORD, Request().text(keysOf(file).path).text(password)) { flag() }
            } catch (_: Refusal) {
                true   // the password is not the problem, then
            }
            throw if (isPassword) e else ProblemException(WalletProblem.WrongPassword)
        }
    }

    /** Lets [how] open a wallet in a thread of its own. It says which address the wallet has to have, if it knows. */
    private fun begin(
        file: File, network: Network, isNew: Boolean, how: Owner.(Int) -> Address?,
    ): Outcome<Wallet, WalletProblem> {
        if (!network.isAllowedIn(build)) return Outcome.Bad(WalletProblem.NetworkNotAllowed)
        val place = file.absoluteFile.normalize()
        if (!synchronized(inUse) { inUse.add(place) }) return Outcome.Bad(WalletProblem.InUse)
        val owner = Owner(calls) { synchronized(inUse) { inUse.remove(place) } }
        return attempt {
            owner.run {
                try {
                    val hasKeys = keysOf(file).exists()
                    if (isNew && (hasKeys || file.exists())) throw ProblemException(WalletProblem.Exists)
                    if (!isNew && !hasKeys) throw ProblemException(WalletProblem.Missing)
                    val expected = owner.how(numberOf(network))
                    if (isNew) File(file.path + ".address.txt").delete()   // the address, for everybody to read
                    Wallet.verified(owner, file, network, expected).also { if (isNew) it.sync() }
                } catch (e: Exception) {
                    owner.close(save = false)
                    owner.end()
                    throw e
                }
            }
        }
    }

    private fun addressOf(network: Network, spendKey: SecretKey): Address =
        WalletKeys.viewKeyOf(spendKey).use { WalletKeys.standardAddress(network, spendKey.publicKey(), it) }

    /** Regtest is mainnet for the library: it has no network of its own for that. */
    private fun numberOf(network: Network): Int = when (network) {
        Network.MAINNET, Network.REGTEST -> 0
        Network.TESTNET -> 1
        Network.STAGENET -> 2
    }

    public companion object {
        /**
         * Loads the library from [file]. In [folder], it keeps something for all wallets together: among which coins of
         * others it has hidden each one that it spent. If it has to spend that one again, because the first payment
         * never got into a block, it takes the same ones. Two different groups would show which coin is in both.
         */
        public fun load(file: File, folder: File, build: BuildKind): WalletLibrary {
            Native.load(file)
            Native.call(Function.START, 0, Request().text(folder.absolutePath)) { }
            return WalletLibrary(Native, build)
        }
    }
}
