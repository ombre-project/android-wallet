// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkTest {
    private fun allowed(build: BuildKind, launched: Boolean) =
        Network.entries.filter { it.isAllowedIn(build, launched) }

    @Test
    fun `mainnet waits for its launch, and regtest is for developers`() {
        val open = listOf(Network.TESTNET, Network.STAGENET)
        assertEquals(open, allowed(BuildKind.RELEASE, launched = false))
        assertEquals(open + Network.REGTEST, allowed(BuildKind.DEBUG, launched = false))
        assertEquals(listOf(Network.MAINNET) + open, allowed(BuildKind.RELEASE, launched = true))
        assertEquals(Network.entries, allowed(BuildKind.DEBUG, launched = true))
    }

    /** A release build has no network with mainnet's block 0 until mainnet has launched. */
    @Test
    fun `this version keeps mainnet closed`() {
        assertFalse(MAINNET_HAS_LAUNCHED)
        for (build in BuildKind.entries) assertFalse(Network.MAINNET.isAllowedIn(build))
        val chains = Network.entries.filter { it.isAllowedIn(BuildKind.RELEASE) }.map { it.genesisHash }
        assertFalse(Network.MAINNET.genesisHash in chains)
        assertTrue(chains.isNotEmpty())
    }

    @Test
    fun `nothing but the name tells regtest from mainnet`() {
        assertEquals(Network.MAINNET.genesisHash, Network.REGTEST.genesisHash)
        assertEquals(Network.entries.size, Network.entries.map { it.nettype }.distinct().size)
        val prefixes = (Network.entries - Network.REGTEST).flatMap {
            listOf(it.standardPrefix, it.integratedPrefix, it.subaddressPrefix)
        }
        assertEquals(prefixes.size, prefixes.distinct().size)
        assertTrue(prefixes.all { it in 1..127 }, "Address.parse() reads one byte")
    }
}
