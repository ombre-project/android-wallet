// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.Node
import cash.ombre.wallet.logic.NodeAddress
import cash.ombre.wallet.logic.ProxyAddress
import cash.ombre.wallet.logic.Settings
import cash.ombre.wallet.logic.SettingsFile
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a node said when it was asked; null while it is being asked. */
typealias NodeAnswer = Outcome<NodeVerdict, ConnectionProblem>?

/** The network, the nodes and the proxy that the user chooses, and what the nodes say. */
class NodesModel(
    private val file: SettingsFile,
    private val build: BuildKind,
    private val ask: (NodeAddress, Network, ProxyAddress?) -> Outcome<NodeVerdict, ConnectionProblem>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val currentSettings = MutableStateFlow<Settings?>(null)
    private val currentAnswers = MutableStateFlow(emptyMap<NodeAddress, NodeAnswer>())
    private val couldSave = MutableStateFlow(true)
    private val running = HashMap<NodeAddress, Job>()

    /** Null until they have been read from their file. */
    val settings: StateFlow<Settings?> = currentSettings.asStateFlow()

    /** Only the nodes that have been asked. */
    val answers: StateFlow<Map<NodeAddress, NodeAnswer>> = currentAnswers.asStateFlow()

    /** False if the last change did not get into the file. */
    val isSaved: StateFlow<Boolean> = couldSave.asStateFlow()

    init {
        viewModelScope.launch {
            currentSettings.value = withContext(io) { file.read() }
            checkUsed()
            currentSettings.filterNotNull().drop(1).collect { changed ->
                couldSave.value = withContext(NonCancellable + io) {
                    try {
                        file.write(changed)
                        true
                    } catch (_: IOException) {
                        false
                    }
                }
            }
        }
    }

    /** Whether the app offers a network. Mainnet waits for its launch, and regtest is for debug builds. */
    fun mayUse(network: Network): Boolean = network.isAllowedIn(build)

    fun use(network: Network) {
        if (!mayUse(network)) return
        forgetAnswers()
        change { it.copy(network = network) }
        checkUsed()
    }

    fun use(proxy: ProxyAddress?) {
        forgetAnswers()
        change { it.copy(proxy = proxy) }
    }

    fun use(node: NodeAddress) {
        change { it.using(node) }
        check(node)
    }

    /** Adds a node, or changes the one with the same address. */
    fun save(node: Node) {
        change { it.with(node) }
        check(node.address)
    }

    fun remove(node: NodeAddress) {
        change { it.without(node) }
        running.remove(node)?.cancel()
        currentAnswers.update { it - node }
    }

    fun check(node: NodeAddress) {
        currentAnswers.update { it - node }
        start(node)
    }

    /**
     * For as long as people can see the app. It asks again wherever the answer can be another one by now: Orbot has been
     * started, Android has given its permission, or the node has loaded more blocks. Besides, Android cuts the
     * connections of an app in the background, and when the app comes back, that can still hit its first new one.
     */
    suspend fun watch(): Nothing {
        while (true) {
            for ((node, answer) in currentAnswers.value) {
                if (answer != null && canChange(answer) && running[node]?.isActive != true) start(node)
            }
            delay(PAUSE_MILLIS)
        }
    }

    private fun canChange(answer: Outcome<NodeVerdict, ConnectionProblem>) = when (answer) {
        is Outcome.Ok -> answer.value is NodeVerdict.Syncing
        is Outcome.Bad -> answer.reason in PASSING
    }

    /** An answer that is there already stays until the new one has come. */
    private fun start(node: NodeAddress) {
        val settings = currentSettings.value ?: return
        running.remove(node)?.cancel()
        currentAnswers.update { if (node in it) it else it + (node to null) }
        running[node] = viewModelScope.launch {
            val answer = withContext(io) { ask(node, settings.network, settings.proxy) }
            currentAnswers.update { it + (node to answer) }
        }
    }

    private fun checkUsed() {
        currentSettings.value?.node?.let { check(it.address) }
    }

    private fun change(how: (Settings) -> Settings) = currentSettings.update { it?.let(how) }

    /** With another network or proxy, what the nodes said before means nothing. */
    private fun forgetAnswers() {
        for (job in running.values) job.cancel()
        running.clear()
        currentAnswers.value = emptyMap()
    }

    private companion object {
        const val PAUSE_MILLIS = 5000L

        /** With the others, something did answer, and will most likely say the same again. */
        val PASSING = setOf(
            ConnectionProblem.PERMISSION, ConnectionProblem.PROXY, ConnectionProblem.NAME, ConnectionProblem.UNREACHABLE,
            ConnectionProblem.TIMEOUT,
        )
    }
}
