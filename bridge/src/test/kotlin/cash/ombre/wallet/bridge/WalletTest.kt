// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.bridge

import cash.ombre.wallet.core.Address
import cash.ombre.wallet.core.Amount
import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.core.SecretKey
import cash.ombre.wallet.core.Seed
import cash.ombre.wallet.core.WalletKeys
import cash.ombre.wallet.logic.ConnectionProblem
import cash.ombre.wallet.logic.NodeAddress
import cash.ombre.wallet.logic.Relay
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "b79c6340b929fd35d96c7072f616a0aac723eb386f19972ee0b994f4c2e80d05"
private const val OTHER_KEY = "0200000000000000000000000000000000000000000000000000000000000000"

/**
 * The rules of [WalletLibrary] and [Wallet], without the wallet library itself: a stand-in plays it, with the same
 * bytes as bridge.cpp. tests/bridge_check.py has the real one.
 */
class WalletTest {
    private val folder = Files.createTempDirectory("ombre").toFile().apply { deleteOnExit() }
    private val file = File(folder, "one")
    private val password = "secret".encodeToByteArray()

    /** What the library would say. Tests change [answers] to make it lie or refuse. */
    private inner class StandIn(network: Network = Network.TESTNET, spendKey: String? = KEY) : Calls {
        val key = SecretKey.fromHex(KEY)!!
        val viewKey = WalletKeys.viewKeyOf(key)
        val address = WalletKeys.standardAddress(network, key.publicKey(), viewKey)

        /** Every call so far, and every byte that has gone over the border. */
        val calls: MutableList<Function> = Collections.synchronizedList(ArrayList())
        val bytes: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        val threads: MutableSet<Thread> = Collections.synchronizedSet(HashSet())

        /** What it refuses, and how it says that. */
        val refused = HashMap<Function, String>()
        val opened = CountDownLatch(1)

        @Volatile
        var isOpen = false

        @Volatile
        var stops = 0
        val answers = HashMap<Function, Request.(Answer) -> Unit>()

        init {
            for (open in listOf(Function.CREATE, Function.RESTORE, Function.RESTORE_FROM_KEYS, Function.OPEN)) answers[open] = {
                file.writeText("cache")
                keysOf(file).writeText("keys")
                File(file.path + ".address.txt").writeText("$address")
                isOpen = true
                number(WALLET)
            }
            answers[Function.CLOSE] = { isOpen = false }
            answers[Function.IS_PASSWORD] = { flag(true) }
            answers[Function.IS_WATCH_ONLY] = { flag(spendKey == null) }
            answers[Function.WORDS] = { text(Seed.wordsOf(key).toBytes()) }
            answers[Function.VIEW_KEY] = { text(viewKey.toBytes()) }
            answers[Function.SPEND_KEY] = { text(spendKey!!) }
            answers[Function.ADDRESS] = { text("${WalletKeys.subaddress(network, key.publicKey(), viewKey, it.index(), it.index())}") }
            answers[Function.LABEL] = { text("label") }
            answers[Function.ACCOUNTS] = { number(1) }
            answers[Function.HEIGHT] = { number(100) }
            answers[Function.CONNECTION] = { number(1) }
            answers[Function.NODE_HEIGHT] = { number(120) }
            answers[Function.CHANGES] = { number(0) }
            answers[Function.BALANCE] = { number(7).number(3) }
        }

        override fun call(function: Int, wallet: Long, request: ByteArray): ByteArray? {
            val what = Function.entries[function]
            calls.add(what)
            bytes.add(request)
            threads.add(Thread.currentThread())
            val isForWallet = what >= Function.CLOSE
            assertEquals(if (isForWallet) WALLET else 0, wallet, "$what")
            if (isForWallet) assertTrue(isOpen, "$what after closing")
            val answer = refused[what]?.let { byteArrayOf(0) + Request().text(it).toBytes() }
                ?: (byteArrayOf(1) + Request().apply { answers[what]?.invoke(this, Answer(request)) }.toBytes())
            return answer.also { bytes.add(it) }
        }

        override fun stop(wallet: Long) {
            assertTrue(isOpen, "stop after closing")
            stops++
        }

        override fun height(wallet: Long): Long = if (isOpen) 0 else error("height after closing")

        fun library(build: BuildKind = BuildKind.RELEASE) = WalletLibrary(this, build)
        fun wallet(): Wallet = library().open(file.also { keysOf(it).writeText("keys") }, password, address.network).good()
    }

    private fun <T> Outcome<T, WalletProblem>.good(): T = assertIs<Outcome.Ok<T>>(this, "$this").value
    private fun Outcome<*, WalletProblem>.problem(): WalletProblem = assertIs<Outcome.Bad<WalletProblem>>(this, "$this").reason

    private fun relay(node: String = "http://127.0.0.1:9") =
        Relay((NodeAddress.parse(node, 9) as Outcome.Ok).value)

    private fun Relay.open() = address.split(':').let { (host, port) -> Socket(host, port.toInt()) }

    /** For a moment after its end, a relay can still take a connection. It ends that at once. */
    private fun Relay.hasEnded() = try {
        open().use { it.soTimeout = 5000; it.getInputStream().read() < 0 }
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    // ---------------------------------------------------------------- opening

    @Test
    fun `a new wallet has the address and the words that the core calculates`() {
        val library = StandIn()
        val heights = ArrayList<Long>()
        library.answers[Function.SET_RESTORE_HEIGHT] = { heights.add(it.number()) }
        val wallet = library.library().create(file, password, Network.TESTNET, 4711).good()
        assertEquals(library.address, wallet.address)
        assertFalse(wallet.isWatchOnly)
        assertEquals(Seed.wordsOf(library.key), wallet.words().good())
        assertEquals(KEY to KEY.length, wallet.keys { _, key -> key!!.toHex().concatToString() to 64 }.good())
        assertEquals(listOf(4711L), heights)
        // The height gets into the file with the keys only when the password is set.
        assertTrue(library.calls.indexOf(Function.SET_PASSWORD) > library.calls.indexOf(Function.SET_RESTORE_HEIGHT))
        assertFalse(File(file.path + ".address.txt").exists(), "nobody needs to read the address there")
    }

    @Test
    fun `a wallet is not used if anything about it is wrong`() {
        val other = WalletKeys.standardAddress(Network.TESTNET, SecretKey.fromHex(OTHER_KEY)!!.publicKey(), SecretKey.fromHex(OTHER_KEY)!!)
        val words = Seed.wordsOf(SecretKey.fromHex(OTHER_KEY)!!).toBytes().decodeToString()
        val lies = listOf<Pair<Function, Request.(Answer) -> Unit>>(
            Function.ADDRESS to { text("$other") },
            Function.ADDRESS to { text("") },
            Function.ADDRESS to { text("${StandIn(Network.STAGENET).address}") },
            Function.ADDRESS to { text("${WalletKeys.subaddress(Network.TESTNET, other.spendKey, SecretKey.fromHex(KEY)!!, 0, 1)}") },
            Function.VIEW_KEY to { text(OTHER_KEY) },
            Function.VIEW_KEY to { text("0".repeat(64)) },
            Function.SPEND_KEY to { text(OTHER_KEY) },
            Function.SPEND_KEY to { text(KEY.dropLast(1)) },
            Function.WORDS to { text(words) },
            Function.WORDS to { text(words.replace(' ', 'x')) },
        )
        for ((number, lie) in lies.withIndex()) {
            folder.listFiles()!!.forEach { it.delete() }
            val library = StandIn()
            library.answers[lie.first] = lie.second
            val problem = library.library().create(file, password, Network.TESTNET, 0).problem()
            assertEquals(WalletProblem.Mismatch, problem, "lie $number")
            assertEquals(1, library.calls.count { it == Function.CLOSE }, "lie $number")
            assertFalse(library.isOpen)
            if (lie.first == Function.WORDS) continue
            assertEquals(WalletProblem.Mismatch, library.library().open(file, password, Network.TESTNET).problem(), "open: lie $number")
        }
    }

    @Test
    fun `restoring, from words and from keys`() {
        var request = emptyList<String>()
        var height = 0L
        val library = StandIn()
        library.answers[Function.RESTORE] = library.answers[Function.OPEN]!!.let { open ->
            {
                request = listOf("${it.number()}", it.text(), it.text(), it.text())
                height = it.number()
                open(it)
            }
        }
        library.library().restore(file, password, Network.TESTNET, library.key, 99).good().close().good()
        assertEquals(listOf("1", file.path, "secret", Seed.wordsOf(library.key).joinToString(" ")), request)
        assertEquals(99, height)
        folder.listFiles()!!.forEach { it.delete() }
        library.answers[Function.RESTORE_FROM_KEYS] = library.answers[Function.OPEN]!!.let { open ->
            {
                request = listOf("${it.number()}", it.text(), it.text(), it.text(), it.text(), it.text())
                height = it.number()
                open(it)
            }
        }
        library.library().restore(file, password, library.address, library.viewKey, library.key, 5).good().close().good()
        val viewKey = library.viewKey.toHex().concatToString()
        assertEquals(listOf("1", file.path, "secret", "${library.address}", viewKey, KEY), request)
        assertEquals(5, height)
        folder.listFiles()!!.forEach { it.delete() }

        // Without the spend key, it can only watch.
        val watching = StandIn(spendKey = null)
        val wallet = watching.library().restore(file, password, watching.address, watching.viewKey, null, 5).good()
        assertTrue(wallet.isWatchOnly)
        assertNull(wallet.words().good())
        assertTrue(wallet.keys { _, spendKey -> spendKey == null }.good())
        assertEquals(WalletProblem.WatchOnly, wallet.prepare(listOf(Destination(watching.address, Amount.MAX))).problem())
        assertEquals(WalletProblem.WatchOnly, wallet.sign("", watching.address).problem())
        assertFalse(Function.SPEND_KEY in watching.calls || Function.PAY in watching.calls || Function.SIGN in watching.calls)
        wallet.close().good()
        folder.listFiles()!!.forEach { it.delete() }

        // Keys of something else do not even get to the library.
        watching.calls.clear()
        val wrong = watching.library().restore(file, password, watching.address, watching.key, null, 5).problem()
        assertEquals(WalletProblem.Mismatch, wrong)
        assertEquals(emptyList(), watching.calls)
    }

    @Test
    fun `a wallet with a view key of its own has no words`() {
        val library = StandIn()
        val viewKey = SecretKey.fromHex(OTHER_KEY)!!
        val address = WalletKeys.standardAddress(Network.TESTNET, library.key.publicKey(), viewKey)
        library.answers[Function.VIEW_KEY] = { text(viewKey.toBytes()) }
        library.answers[Function.ADDRESS] = { text("$address") }
        val wallet = library.library().restore(file, password, address, viewKey, library.key, 0).good()
        assertEquals(address, wallet.address)
        assertNull(wallet.words().good(), "they would bring back a wallet with another address")
    }

    @Test
    fun `a build opens wallets of its networks only`() {
        val library = StandIn()
        for (build in BuildKind.entries) for (network in listOf(Network.MAINNET, Network.REGTEST)) {
            if (network.isAllowedIn(build)) continue
            val wallets = library.library(build)
            assertEquals(WalletProblem.NetworkNotAllowed, wallets.create(file, password, network, 0).problem())
            assertEquals(WalletProblem.NetworkNotAllowed, wallets.open(file, password, network).problem())
            assertEquals(WalletProblem.NetworkNotAllowed, wallets.restore(file, password, network, library.key, 0).problem())
        }
        assertEquals(emptyList(), library.calls)
        val numbers = ArrayList<Long>()
        for (network in listOf(Network.TESTNET, Network.STAGENET, Network.REGTEST)) {
            folder.listFiles()!!.forEach { it.delete() }
            val good = StandIn(network)
            good.answers[Function.CREATE] = good.answers[Function.CREATE]!!.let { create -> { numbers.add(it.number()); create(it) } }
            good.library(BuildKind.DEBUG).create(file, password, network, 0).good().close().good()
        }
        assertEquals(listOf(1L, 2L, 0L), numbers, "for the library, regtest is mainnet")
    }

    @Test
    fun `files that are there, missing or in use`() {
        val library = StandIn()
        val wallets = library.library()
        assertEquals(WalletProblem.Missing, wallets.open(file, password, Network.TESTNET).problem())
        for (one in listOf(file, keysOf(file))) {
            one.writeText("precious")
            assertEquals(WalletProblem.Exists, wallets.create(file, password, Network.TESTNET, 0).problem())
            assertEquals(WalletProblem.Exists, wallets.restore(file, password, Network.TESTNET, library.key, 0).problem())
            assertEquals("precious", one.readText())
            one.delete()
        }
        assertEquals(emptyList(), library.calls)
        val wallet = wallets.create(file, password, Network.TESTNET, 0).good()
        assertEquals(WalletProblem.InUse, wallets.open(File(folder, "x/../one"), password, Network.TESTNET).problem())
        wallet.close().good()
        assertEquals(WalletProblem.Closed, wallet.close().problem())
        assertEquals(WalletProblem.Closed, wallet.accounts().problem())
        library.refused[Function.OPEN] = "no"
        assertEquals(WalletProblem.Other("no"), wallets.open(file, password, Network.TESTNET).problem())
        library.answers[Function.IS_PASSWORD] = { assertEquals(keysOf(file).path, it.text()); flag(false) }
        assertEquals(WalletProblem.WrongPassword, wallets.open(file, password, Network.TESTNET).problem())
        library.refused.clear()
        wallets.open(file, password, Network.TESTNET).good()
    }

    @Test
    fun `a wallet without its damaged file`() {
        val library = StandIn()
        val wallets = library.library()
        wallets.create(file, password, Network.TESTNET, 0).good().close().good()
        file.writeText("damaged")
        library.refused[Function.OPEN] = "no"
        assertEquals(WalletProblem.Other("no"), wallets.rebuild(file, password, Network.TESTNET).problem())
        assertEquals("damaged", file.readText(), "it is as before")
        library.refused.clear()
        library.answers[Function.OPEN] = library.answers[Function.OPEN]!!.let { open -> { assertFalse(file.exists()); open(it) } }
        repeat(2) {
            wallets.rebuild(file, password, Network.TESTNET).good().close().good()
            assertEquals("cache", file.readText())
        }
    }

    // ---------------------------------------------------------------- one thread

    @Test
    fun `one thread makes all calls, and overwrites all bytes`() {
        val library = StandIn()
        val wallet = library.library().create(file, password, Network.TESTNET, 0).good()
        val results = Collections.synchronizedList(ArrayList<Outcome<*, WalletProblem>>())
        List(8) { number ->
            thread { repeat(20) { results.add(if (number % 2 == 0) wallet.accounts() else wallet.words()) } }
        }.forEach { it.join() }
        assertEquals(160, results.count { it is Outcome.Ok })
        wallet.close().good()
        assertEquals(1, library.threads.size)
        assertTrue(Thread.currentThread() !in library.threads)
        assertTrue(library.bytes.size > 100)
        assertTrue(library.bytes.all { bytes -> bytes.all { it.toInt() == 0 } })
        assertContentEquals("secret".encodeToByteArray(), password, "that is the caller's")
    }

    @Test
    fun `whoever borrows the keys cannot wait for the wallet`() {
        val wallet = StandIn().wallet()
        assertFailsWith<IllegalStateException> { wallet.keys { _, _ -> wallet.accounts() } }
        wallet.accounts().good()
    }

    @Test
    fun `a refresh makes way for others and goes on after them`() {
        val library = StandIn()
        val wallet = library.wallet()
        wallet.connect(relay(), false).good()
        val order = Collections.synchronizedList(ArrayList<String>())
        val hasBegun = CountDownLatch(1)
        library.answers[Function.REFRESH] = {
            order.add("refresh")
            hasBegun.countDown()
            val before = library.stops
            if (order.count { one -> one == "refresh" } == 1) while (library.stops < before + 3) Thread.sleep(1)   // it did not hear the first two
        }
        library.answers[Function.ACCOUNTS] = { order.add("accounts"); number(0) }
        var progress: Progress? = null
        val refresh = thread { progress = wallet.refresh().good() }
        assertTrue(hasBegun.await(5, TimeUnit.SECONDS))
        wallet.accounts().good()
        refresh.join(5000)
        assertEquals(listOf("refresh", "accounts", "refresh"), order)
        assertEquals(120, progress!!.nodeHeight)
        assertEquals(100, wallet.height)
        // Nobody interrupts a wallet that does not refresh.
        val stops = library.stops
        List(4) { thread { wallet.accounts() } }.forEach { it.join() }
        assertEquals(stops, library.stops)
    }

    @Test
    fun `a refresh that hangs loses its connection`() {
        val library = StandIn()
        val wallet = library.wallet()
        TestNode().use { node ->
            val relay = relay("http://127.0.0.1:${node.port}")
            wallet.connect(relay, false).good()
            var refreshes = 0
            library.answers[Function.REFRESH] = {
                if (refreshes++ == 0) relay.open().use { socket ->   // the library waits for an answer and hears nothing else
                    socket.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".encodeToByteArray())
                    try {
                        assertEquals(-1, socket.getInputStream().read())
                    } catch (_: IOException) {
                        // cut
                    }
                    throw Refusal("no connection to daemon")
                }
            }
            val refresh = thread { wallet.refresh().good() }
            assertTrue(node.hasRequest.await(5, TimeUnit.SECONDS))
            val begin = System.nanoTime()
            wallet.accounts().good()
            assertTrue(System.nanoTime() - begin in 900_000_000..4_000_000_000)
            refresh.join(5000)
            assertEquals(2, refreshes)
        }
        // Closing works in the same way, and the refresh learns of it.
        val hasBegun = CountDownLatch(1)
        library.answers[Function.REFRESH] = {
            hasBegun.countDown()
            val before = library.stops
            while (library.stops == before) Thread.sleep(1)
        }
        var result: Outcome<Progress, WalletProblem>? = null
        val refresh = thread { result = wallet.refresh() }
        assertTrue(hasBegun.await(5, TimeUnit.SECONDS))
        wallet.close().good()
        refresh.join(5000)
        assertEquals(WalletProblem.Closed, result!!.problem())
        assertEquals(100, wallet.height)
    }

    @Test
    fun `reading the chain again begins at the start, but only once`() {
        val library = StandIn()
        val wallet = library.wallet()
        wallet.connect(relay(), false).good()
        val calls = Collections.synchronizedList(ArrayList<String>())
        val hasBegun = CountDownLatch(1)
        library.answers[Function.SET_RESTORE_HEIGHT] = { calls.add("from ${it.number()} on") }
        library.answers[Function.REFRESH] = {
            calls.add("refresh, from the start: ${it.flag()}, at ${wallet.height}")
            hasBegun.countDown()
            val before = library.stops
            if (calls.size == 2) while (library.stops == before) Thread.sleep(1)
        }
        val rescan = thread { wallet.rescan(50).good() }
        assertTrue(hasBegun.await(5, TimeUnit.SECONDS))
        wallet.accounts().good()
        rescan.join(5000)
        assertEquals(
            listOf("from 50 on", "refresh, from the start: true, at 1", "refresh, from the start: false, at 100"), calls,
        )
        library.answers[Function.CONNECTION] = { number(0) }
        assertEquals(WalletProblem.Connection(ConnectionProblem.UNREACHABLE), wallet.rescan(50).problem())
        assertEquals(100, wallet.height, "it has not forgotten anything")
    }

    /** A node that takes one request and does not answer. */
    private class TestNode : AutoCloseable {
        private val listener = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = listener.localPort
        val hasRequest = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                try {
                    listener.accept().getInputStream().read()
                    hasRequest.countDown()
                } catch (_: IOException) {
                    // closed
                }
            }
        }

        override fun close() = listener.close()
    }

    // ---------------------------------------------------------------- the node

    @Test
    fun `the wallet has one relay and ends it`() {
        val library = StandIn()
        val asked = ArrayList<Pair<String, Boolean>>()
        library.answers[Function.SET_NODE] = { asked.add(it.text() to it.flag()) }
        val wallet = library.wallet()
        val relays = List(3) { relay() }
        wallet.connect(relays[0], true).good()
        wallet.connect(relays[1], false).good()
        assertEquals(listOf(relays[0].address to true, relays[1].address to false), asked)
        assertTrue(relays[0].hasEnded())
        library.refused[Function.SET_NODE] = "no"
        assertEquals(WalletProblem.Other("no"), wallet.connect(relays[2], false).problem())
        assertTrue(relays[2].hasEnded())
        relays[1].open().use {
            it.soTimeout = 200
            assertFailsWith<SocketTimeoutException>("this one still waits for a request") { it.getInputStream().read() }
        }
        wallet.close().good()
        assertTrue(relays[1].hasEnded())
    }

    @Test
    fun `without a connection, nothing pretends to work`() {
        val library = StandIn()
        val wallet = library.wallet()
        library.answers[Function.CONNECTION] = { number(0) }
        val nowhere = WalletProblem.Connection(ConnectionProblem.UNREACHABLE)
        assertEquals(nowhere, wallet.refresh().problem())
        assertEquals(nowhere, wallet.prepare(listOf(Destination(library.address, Amount.MAX))).problem())
        assertEquals(nowhere, wallet.prepareAll(library.address).problem())
        assertEquals(nowhere, wallet.checkSpendProof("", "", "").problem())
        library.answers[Function.CONNECTION] = { number(2) }
        assertEquals(WalletProblem.NodeVersion, wallet.refresh().problem())
        assertFalse(Function.REFRESH in library.calls || Function.PAY in library.calls || Function.CHECK_SPEND_PROOF in library.calls)
    }

    @Test
    fun `the relay says why there is no connection`() {
        val library = StandIn()
        val wallet = library.wallet()
        val relay = relay("http://${"a".repeat(55)}7.onion")
        wallet.connect(relay, false).good()
        fun askInVain() = relay.open().use { socket ->
            socket.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".encodeToByteArray())
            try {
                assertEquals(-1, socket.getInputStream().read())
            } catch (_: IOException) {
                // that is an end, too
            }
        }
        val reason = WalletProblem.Connection(ConnectionProblem.NO_PROXY)
        library.answers[Function.CONNECTION] = { askInVain(); number(0) }
        assertEquals(reason, wallet.refresh().problem())

        // There was a connection, but it ends in the middle of something.
        library.answers[Function.CONNECTION] = { number(1) }
        for (function in listOf(Function.REFRESH, Function.PAY, Function.CHECK_SPEND_PROOF)) {
            library.answers[function] = { askInVain(); throw Refusal("no connection to daemon") }
        }
        assertEquals(reason, wallet.refresh().problem())
        assertEquals(reason, wallet.prepareAll(library.address).problem())
        assertEquals(reason, wallet.checkSpendProof("", "", "").problem())
        assertEquals(100, wallet.height)
    }

    @Test
    fun `a refresh says whether there is news`() {
        val library = StandIn()
        val wallet = library.wallet()
        assertFalse(wallet.refresh().good().hasNews)
        library.answers[Function.HEIGHT] = { number(101) }
        assertTrue(wallet.refresh().good().hasNews)
        assertFalse(wallet.refresh().good().hasNews)
        library.answers[Function.CHANGES] = { number(1) }
        assertTrue(wallet.refresh().good().hasNews)
        assertFalse(wallet.refresh().good().hasNews)
        library.refused[Function.REFRESH] = "Genesis block mismatch"
        assertEquals(WalletProblem.Other("Genesis block mismatch"), wallet.refresh().problem())
    }

    // ---------------------------------------------------------------- what the library gives

    @Test
    fun `an address that the core does not calculate is not shown`() {
        val library = StandIn()
        library.answers[Function.ADDRESSES] = { number(3) }
        val wallet = library.wallet()
        val expected = List(3) { WalletKeys.subaddress(Network.TESTNET, library.key.publicKey(), library.viewKey, 7, it) }
        assertEquals(expected, wallet.addresses(7).good().map { it.address })
        val calls = library.calls.count { it == Function.VIEW_KEY }
        wallet.addresses(7).good()
        assertEquals(calls, library.calls.count { it == Function.VIEW_KEY }, "it is calculated once")
        library.answers[Function.ADDRESS] = { text("${expected[0]}") }
        assertEquals(WalletProblem.Mismatch, wallet.addresses(8).problem())
        assertEquals(WalletProblem.Mismatch, wallet.addAddress(8, "").problem())
    }

    @Test
    fun `amounts that cannot be`() {
        val library = StandIn()
        val wallet = library.wallet()
        assertEquals(7L to 3L, wallet.accounts().good().single().let { it.balance.atomic to it.available.atomic })
        for (amount in listOf(-1, Amount.MAX.atomic + 1, Long.MIN_VALUE)) {
            library.answers[Function.BALANCE] = { number(amount).number(0) }
            assertEquals(WalletProblem.Mismatch, wallet.accounts().problem())
        }
    }

    @Test
    fun `texts get through as they are`() {
        val library = StandIn()
        val heard = ArrayList<String>()
        library.answers[Function.SET_NOTE] = { heard.add(it.text()); heard.add(it.text()) }
        library.answers[Function.SET_LABEL] = { heard.add("${it.number()} ${it.number()} ${it.text()}") }
        val wallet = library.wallet()
        val text = "Büro 🐘 سلام\u0000\n"
        wallet.setNote("abc", text).good()
        wallet.setLabel(1, 2, text).good()
        assertEquals(listOf("abc", text, "1 2 $text"), heard)
        library.answers[Function.LABEL] = { text(text) }
        library.answers[Function.ADDRESSES] = { number(1) }
        assertEquals(text, wallet.addresses(0).good().single().label)
    }

    // ---------------------------------------------------------------- payments

    private fun destinations(library: StandIn, vararg amounts: Long) =
        amounts.map { Destination(library.address, Amount.ofAtomic(it)!!) }

    @Test
    fun `a payment has to have the amount that the user wants`() {
        val library = StandIn()
        var paid = 30L
        library.answers[Function.PAY] = { number(5).number(paid).number(2).number(1).text("abc") }
        val wallet = library.wallet()
        val payment = wallet.prepare(destinations(library, 10, 20)).good()
        assertEquals(listOf<Any>(30L, 2L, listOf("abc")), listOf(payment.amount.atomic, payment.fee.atomic, payment.ids))
        for (wrong in listOf(29L, 31L)) {
            paid = wrong
            library.calls.clear()
            assertEquals(WalletProblem.Mismatch, wallet.prepare(destinations(library, 10, 20)).problem())
            assertEquals(Function.DROP, library.calls.last())
        }
        wallet.prepareAll(library.address).good()   // there, nobody can know it before
        paid = 30
        val integrated = Destination(library.address.withPaymentId("0123456789abcdef")!!, Amount.ofAtomic(30)!!)
        wallet.prepare(listOf(integrated)).good()
        library.calls.clear()
        val together = wallet.prepare(destinations(library, 10) + integrated).problem()
        assertEquals(WalletProblem.IntegratedNotAlone, together)
        assertEquals(emptyList(), library.calls)
        library.answers[Function.PAY] = { number(5).number(30).number(2).number(0) }
        assertEquals(WalletProblem.Mismatch, wallet.prepare(destinations(library, 30)).problem(), "without a transaction")
    }

    @Test
    fun `more than there is`() {
        val library = StandIn()
        library.refused[Function.PAY] = "not enough money to transfer, available only 0.000000003, sent amount 0.000000010"
        val wallet = library.wallet()
        val problem = WalletProblem.NotEnough(Amount.ofAtomic(3)!!, Amount.ofAtomic(7)!!)
        assertEquals(problem, wallet.prepare(destinations(library, 10)).problem())
        assertEquals(problem, wallet.prepareAll(library.address).problem())
        library.calls.clear()
        assertEquals(problem, wallet.prepare(destinations(library, Amount.MAX.atomic, Amount.MAX.atomic)).problem())
        assertFalse(Function.PAY in library.calls)
        library.refused[Function.PAY] = "something else"
        assertEquals(WalletProblem.Other("something else"), wallet.prepare(destinations(library, 10)).problem())
        assertFailsWith<IllegalArgumentException> { wallet.prepare(emptyList()) }
        assertFailsWith<IllegalArgumentException> { wallet.prepareAll(StandIn(Network.STAGENET).address) }
    }

    @Test
    fun `a payment that is sent, not sent, or sent in part`() {
        val library = StandIn()
        library.answers[Function.PAY] = { number(5).number(10).number(2).number(3).text("a").text("b").text("c") }
        val wallet = library.wallet()
        val payment = wallet.prepare(destinations(library, 10)).good()
        library.answers[Function.SEND] = { assertEquals(5, it.number()); number(2).text("a").text("b").text("rejected") }
        assertEquals(WalletProblem.NotSent(listOf("c"), listOf("a", "b"), "rejected"), wallet.send(payment).problem())
        assertEquals(Function.SAVE, library.calls.last(), "a part is on its way")
        library.answers[Function.SEND] = { number(0).text("") }
        wallet.send(payment).good()
        assertEquals(Function.SAVE, library.calls.last())
        assertTrue(wallet.isSaved)
        library.refused[Function.SAVE] = "no room"
        wallet.send(payment).good()   // it is on its way, saved or not
        assertFalse(wallet.isSaved)
        assertEquals(WalletProblem.Other("no room"), wallet.save().problem())
        library.refused.clear()
        wallet.save().good()
        assertTrue(wallet.isSaved)
    }

    @Test
    fun `a wallet that cannot be saved is closed all the same`() {
        val library = StandIn()
        val wallet = library.wallet()
        val flags = ArrayList<Boolean>()
        library.answers[Function.CLOSE] = {
            flags.add(it.flag())
            if (flags.last()) throw Refusal("no room")
            library.isOpen = false
        }
        assertEquals(WalletProblem.Other("no room"), wallet.close().problem())
        assertEquals(listOf(true, false), flags)
        assertFalse(library.isOpen)
        library.library().open(file, password, Network.TESTNET).good()
    }

    // ---------------------------------------------------------------- the bytes

    @Test
    fun `requests and answers`() {
        val bytes = Request().number(-2).number(1).flag(true).text("é").text(byteArrayOf(-1, 0)).toBytes()
        val expected = listOf(255, 255, 255, 255, 255, 255, 255, 254) + List(7) { 0 } + 1 + List(7) { 0 } + 1 +
            List(7) { 0 } + 2 + 0xc3 + 0xa9 + List(7) { 0 } + 2 + 255 + 0
        assertEquals(expected, bytes.map { it.toInt() and 0xff })
        val answer = Answer(byteArrayOf(1) + bytes)
        assertTrue(answer.isDone())
        assertEquals(-2, answer.number())
        assertEquals(1, answer.index())
        assertTrue(answer.flag())
        assertFailsWith<IllegalStateException> { answer.end() }
        assertEquals("é", answer.text())
        assertContentEquals(byteArrayOf(-1, 0), answer.bytes())
        answer.end()
        assertFalse(Answer(byteArrayOf(0)).isDone())
        assertFailsWith<IllegalStateException> { Answer(Request().number(-1).toBytes()).index() }
        assertFailsWith<IllegalStateException> { Answer(Request().number(1L shl 31).toBytes()).index() }
        // Nobody overlooks that both sides have a different idea of an answer.
        val library = StandIn()
        library.answers[Function.ACCOUNTS] = { number(0).number(0) }
        assertFailsWith<IllegalStateException> { library.wallet().accounts() }
    }

    private companion object {
        const val WALLET = 4711L
    }
}
