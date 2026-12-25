// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.DeviceKey
import cash.ombre.wallet.logic.KeyPlace
import cash.ombre.wallet.logic.NodeAddress
import cash.ombre.wallet.logic.ProxyAddress
import cash.ombre.wallet.logic.Sealed
import cash.ombre.wallet.logic.SettingsFile
import cash.ombre.wallet.logic.Vault
import cash.ombre.wallet.logic.VaultProblem
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineDispatcher

fun address(text: String): NodeAddress =
    (NodeAddress.parse(text, Network.TESTNET.rpcPort) as Outcome.Ok).value

fun temporaryFile(): File = File(Files.createTempDirectory("ombre").toFile(), "file")

/** Nodes that say what [answers] has for them. */
class TestNodes(private val file: File = temporaryFile(), private val build: BuildKind = BuildKind.DEBUG) {
    val answers = HashMap<String, Outcome<NodeVerdict, ConnectionProblem>>()
    val asked = ArrayList<Triple<String, Network, ProxyAddress?>>()

    val stored get() = SettingsFile(file, build).read()

    fun model(io: CoroutineDispatcher) = NodesModel(SettingsFile(file, build), build, { node, network, proxy ->
        asked.add(Triple("$node", network, proxy))
        answers["$node"] ?: Outcome.Bad(ConnectionProblem.UNREACHABLE)
    }, io)
}

/** A phone that keeps a key in memory, needs its owner for every use, and can lose the key. It encrypts nothing. */
class TestPhone : DeviceKey {
    var problem: VaultProblem? = null
    var hasKey = false
    var isUnlocked = false
    val file = temporaryFile()

    fun model(io: CoroutineDispatcher) = PhoneModel(Vault(file, this), io)

    override fun make(): Outcome<KeyPlace, VaultProblem> {
        problem?.let { return Outcome.Bad(it) }
        hasKey = true
        return place()
    }

    override fun place(): Outcome<KeyPlace, VaultProblem> =
        if (hasKey) Outcome.Ok(KeyPlace.STRONGBOX) else Outcome.Bad(VaultProblem.KEY_LOST)

    override fun encrypt(plain: ByteArray, label: ByteArray): Outcome<Sealed, VaultProblem> =
        use { Sealed(ByteArray(Sealed.NONCE_SIZE), plain + ByteArray(Sealed.PROOF_SIZE)) }

    override fun decrypt(sealed: Sealed, label: ByteArray): Outcome<ByteArray, VaultProblem> =
        use { sealed.data.copyOf(sealed.data.size - Sealed.PROOF_SIZE) }

    private fun <T> use(what: () -> T): Outcome<T, VaultProblem> = when {
        !hasKey -> Outcome.Bad(VaultProblem.KEY_LOST)
        !isUnlocked -> Outcome.Bad(VaultProblem.OWNER_NEEDED)
        else -> Outcome.Ok(what())
    }

    override fun delete() {
        hasKey = false
    }
}
