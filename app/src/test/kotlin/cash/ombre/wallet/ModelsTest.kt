// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.NodeVerdict
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.KeyPlace
import cash.ombre.wallet.logic.Node
import cash.ombre.wallet.logic.ProxyAddress
import cash.ombre.wallet.logic.VaultProblem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class ModelsTest {
    /** Everything waits until [settle] lets it run. */
    private val dispatcher = StandardTestDispatcher()
    private fun settle() = dispatcher.scheduler.advanceUntilIdle()

    @BeforeTest
    fun begin() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun end() = Dispatchers.resetMain()

    private val good = "http://192.168.1.10:29744"
    private val nodes = TestNodes().apply { answers[good] = Outcome.Ok(NodeVerdict.Ready) }

    @Test
    fun `a new node is asked, used and stored, and not trusted by itself`() {
        val model = nodes.model(dispatcher)
        assertNull(model.settings.value, "not read yet")
        settle()
        assertEquals(emptyList(), nodes.asked)
        model.save(Node(address(good)))
        assertEquals(mapOf(address(good) to null), model.answers.value, "it is being asked")
        settle()
        assertEquals(mapOf(address(good) to Outcome.Ok(NodeVerdict.Ready)), model.answers.value)
        assertEquals(address(good), nodes.stored.node?.address)
        assertEquals(false, nodes.stored.node?.isMine)
        model.save(Node(address(good), isMine = true))
        settle()
        assertEquals(true, nodes.stored.node?.isMine)
        assertTrue(model.isSaved.value)
        val next = nodes.model(dispatcher).also { settle() }
        assertEquals(model.settings.value, next.settings.value)
        assertEquals(3, nodes.asked.size, "the node in use is asked at every start")
    }

    @Test
    fun `answers are forgotten with another network or proxy`() {
        val model = nodes.model(dispatcher).also { settle() }
        model.save(Node(address(good)))
        settle()
        model.use(ProxyAddress.ORBOT)
        assertEquals(emptyMap(), model.answers.value)
        model.check(address(good))
        model.use(Network.STAGENET)   // while the node is still being asked
        settle()
        assertEquals(emptyMap(), model.answers.value)
        assertEquals(Network.STAGENET, nodes.stored.network)
        model.use(Network.TESTNET)
        settle()
        assertEquals(Outcome.Ok(NodeVerdict.Ready), model.answers.value[address(good)])
        assertEquals(Triple(good, Network.TESTNET, ProxyAddress.ORBOT), nodes.asked.last())
        model.remove(address(good))
        settle()
        assertEquals(emptyMap(), model.answers.value)
        assertNull(nodes.stored.node)
    }

    @Test
    fun `while people see the app, it asks again where the answer can change`() {
        val lasting = "https://node.example.org:29744"
        nodes.answers[good] = Outcome.Bad(ConnectionProblem.UNREACHABLE)
        nodes.answers[lasting] = Outcome.Bad(ConnectionProblem.CERTIFICATE)
        val model = nodes.model(dispatcher).also { settle() }
        model.save(Node(address(good)))
        model.save(Node(address(lasting)))
        settle()
        assertEquals(listOf(good, lasting), nodes.asked.map { it.first })

        val visible = CoroutineScope(dispatcher)
        visible.launch { model.watch() }
        for ((answer, time) in listOf(NodeVerdict.Syncing(5, 9) to 1L, NodeVerdict.Ready to 5000L)) {
            nodes.answers[good] = Outcome.Ok(answer)
            dispatcher.scheduler.advanceTimeBy(time)
            assertEquals(Outcome.Ok(answer), model.answers.value[address(good)])
        }
        assertEquals(listOf(good, lasting, good, good), nodes.asked.map { it.first })
        dispatcher.scheduler.advanceTimeBy(60_000)
        assertEquals(4, nodes.asked.size, "a good answer is good enough")

        nodes.answers[good] = Outcome.Bad(ConnectionProblem.PROXY)
        model.check(address(good))
        assertEquals(setOf(address(good), address(lasting)), model.answers.value.keys)
        assertNull(model.answers.value[address(good)], "the user has asked, and sees that")
        dispatcher.scheduler.runCurrent()
        assertEquals(5, nodes.asked.size)
        visible.cancel()
        settle()
        assertEquals(5, nodes.asked.size, "nobody sees the app any more")
    }

    @Test
    fun `no build opens mainnet, and only debug builds open regtest`() {
        for ((build, open) in listOf(
            BuildKind.RELEASE to setOf(Network.TESTNET, Network.STAGENET),
            BuildKind.DEBUG to setOf(Network.TESTNET, Network.STAGENET, Network.REGTEST),
        )) {
            val model = TestNodes(build = build).model(dispatcher).also { settle() }
            assertEquals(open, Network.entries.filter { model.mayUse(it) }.toSet())
            for (network in Network.entries) {
                model.use(network)
                assertEquals(network in open, model.settings.value?.network == network, "$network in a $build build")
            }
        }
    }

    @Test
    fun `it says so when the settings cannot be saved`() {
        val file = temporaryFile()
        val model = TestNodes(file).model(dispatcher).also { settle() }
        assertTrue(file.mkdir())   // now nothing can be written there
        assertTrue(java.io.File(file, "x").createNewFile())
        model.use(Network.STAGENET)
        settle()
        assertFalse(model.isSaved.value)
        assertEquals(Network.STAGENET, model.settings.value?.network)
    }

    @Test
    fun `the phone test needs the owner`() {
        val phone = TestPhone()
        val model = phone.model(dispatcher)
        model.create()
        assertTrue(model.state.value.isBusy)
        settle()
        assertEquals(PhoneState(isBusy = false, place = KeyPlace.STRONGBOX, waiting = PhoneState.Step.CREATE), model.state.value)
        model.answer(isOwner = false)
        settle()
        assertEquals(VaultProblem.OWNER_NEEDED, model.state.value.problem)
        assertFalse(model.state.value.exists)
        assertFalse(phone.hasKey, "a key without a password is of no use")
        model.create()
        settle()
        phone.isUnlocked = true
        model.answer(isOwner = true)
        settle()
        val good = PhoneState(isBusy = false, exists = true, place = KeyPlace.STRONGBOX, hasOpened = true)
        assertEquals(good, model.state.value)
        model.create()
        settle()
        assertEquals(good, model.state.value, "there is a password already")
        phone.isUnlocked = false
        model.refresh()
        settle()
        assertEquals(good, model.state.value, "that it is locked again is no problem")
        model.open()
        model.answer(isOwner = true)   // but the phone does not agree
        settle()
        assertEquals(VaultProblem.OWNER_NEEDED, model.state.value.problem)
        model.delete()
        settle()
        assertEquals(PhoneState(isBusy = false), model.state.value)
        assertFalse(phone.file.exists() || phone.hasKey)
    }

    @Test
    fun `one step waits for the other`() {
        val phone = TestPhone().apply { isUnlocked = true }
        val model = phone.model(dispatcher)
        model.create()
        model.open()
        assertEquals(PhoneState(isBusy = true), model.state.value, "it is still making the key")
        settle()
        model.open()
        assertEquals(PhoneState.Step.CREATE, model.state.value.waiting, "the owner is being asked for something else")
        model.answer(isOwner = true)
        settle()
        assertEquals(PhoneState(isBusy = false, exists = true, place = KeyPlace.STRONGBOX, hasOpened = true), model.state.value)
        model.open()
        assertEquals(PhoneState.Step.OPEN, model.state.value.waiting)
    }

    @Test
    fun `it finds out by itself that the key is gone`() {
        val phone = TestPhone().apply { isUnlocked = true }
        val model = phone.model(dispatcher)
        model.create()
        settle()
        model.answer(isOwner = true)
        settle()
        phone.hasKey = false   // the owner has removed the screen lock
        for (each in listOf(model, phone.model(dispatcher))) {
            each.refresh()
            settle()
            assertEquals(PhoneState(isBusy = false, exists = true, problem = VaultProblem.KEY_LOST), each.state.value)
        }
    }

    @Test
    fun `without a screen lock, there is no key`() {
        val phone = TestPhone().apply { problem = VaultProblem.NO_SCREEN_LOCK }
        val model = phone.model(dispatcher)
        model.create()
        settle()
        assertEquals(PhoneState(isBusy = false, problem = VaultProblem.NO_SCREEN_LOCK), model.state.value)
        model.refresh()   // the user comes back from the settings
        settle()
        assertEquals(PhoneState(isBusy = false), model.state.value)
    }
}
