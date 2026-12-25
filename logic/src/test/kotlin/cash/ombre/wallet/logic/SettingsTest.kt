// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.BuildKind
import cash.ombre.wallet.core.Network
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsTest {
    private val nas = Node(node("nas"))
    private val far = Node(node("node.example.org"))

    private fun Settings.addresses() = nodesOf(network).all.map { it.address.toString() }

    @Test
    fun `nobody's node is trusted, not even one at home, until the user says so`() {
        assertFalse(Node(node("127.0.0.1")).isMine)
        val settings = Settings().with(nas).with(far)
        assertTrue(settings.nodesOf(Network.TESTNET).all.none { it.isMine })
        assertTrue(Settings.fromJson(settings.toJson(), BuildKind.RELEASE).nodesOf(Network.TESTNET).all.none { it.isMine })
        val text = """{"network":"testnet","nodes":{"testnet":{"all":[{"address":"http://127.0.0.1:1"}]}}}"""
        assertFalse(Settings.fromJson(text, BuildKind.RELEASE).node!!.isMine)
        assertEquals(listOf(nas.copy(isMine = true), far), settings.with(nas.copy(isMine = true)).nodesOf(Network.TESTNET).all)
    }

    @Test
    fun `one node of the list is in use`() {
        assertNull(Settings().node)
        val both = Settings().with(nas).with(far)
        assertEquals(nas, both.node)
        assertEquals(far, both.using(far.address).node)
        assertEquals(nas, both.using(node("somebody.example.org")).node, "only one of the list")
        assertEquals(far, both.without(nas.address).node)
        assertEquals(nas, both.without(far.address).node)
        assertNull(both.without(far.address).without(nas.address).node)
        assertEquals(both, both.without(node("somebody.example.org")))
    }

    @Test
    fun `every network has its own nodes`() {
        val settings = Settings().with(nas).copy(network = Network.STAGENET).with(far)
        assertEquals(far, settings.node)
        assertEquals(nas, settings.copy(network = Network.TESTNET).node)
        assertEquals(emptyList(), settings.nodesOf(Network.REGTEST).all)
    }

    @Test
    fun `settings come back from their file`() {
        val file = File(temporaryFolder(), "settings.json")
        val settings = Settings().with(nas.copy(isMine = true)).with(far).using(far.address).copy(network = Network.STAGENET)
            .with(Node(node("[fd00::1]:5"))).copy(proxy = ProxyAddress.ORBOT)
        val stored = SettingsFile(file, BuildKind.RELEASE)
        assertEquals(Settings(), stored.read(), "no file yet")
        stored.write(Settings())
        assertEquals(Settings(), stored.read())
        stored.write(settings)
        assertEquals(settings, stored.read())
        assertEquals(listOf(file.name), file.parentFile.list()!!.asList())
    }

    @Test
    fun `a changed file brings nothing in that the user could not type`() {
        val text = """{"network":"mainnet","proxy":"proxy.example.org:9050","more":[1,{"a":null}],"nodes":{
            "mainnet":{"all":[{"address":"https://a.example.org:1"}],"chosen":"https://a.example.org:1"},
            "fakechain":{"all":[{"address":"http://127.0.0.1:1"}]},
            "testnet":{"all":[{"address":"http://b.example.org:1"},{"address":"https://c.example.org:1","isMine":true},
                {"address":"https://c.example.org:1"},{"address":"nonsense nonsense"}],"chosen":"http://b.example.org:1"},
            "other":{"all":[]}}}"""
        val release = Settings.fromJson(text, BuildKind.RELEASE)
        assertEquals(Network.TESTNET, release.network)
        assertNull(release.proxy)
        assertEquals(listOf("https://c.example.org:1"), release.addresses())
        assertEquals("https://c.example.org:1", release.node?.address.toString())
        assertEquals(emptyList(), release.nodesOf(Network.MAINNET).all)
        assertEquals(emptyList(), release.nodesOf(Network.REGTEST).all)
        val debug = Settings.fromJson(text.replace("mainnet", "fakechain"), BuildKind.DEBUG)
        assertEquals(Network.REGTEST, debug.network)
        assertEquals("http://127.0.0.1:1", debug.node?.address.toString())
        for (nonsense in listOf("", "{", "[]", "null", "{}", """{"network":5}""", """{"network":"testnet","nodes":[]}""", "\u0000", "x".repeat(99))) {
            assertEquals(Settings(), Settings.fromJson(nonsense, BuildKind.RELEASE), nonsense)
        }
    }
}
