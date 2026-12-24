// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** The networks of Ombre 2.0.0, with the values of src/cryptonote_config.h in Ombre's source. */
public enum class Network(
    /** What a node of this network calls itself: the field `nettype` of its answer to `get_info`. */
    public val nettype: String,
    /** The first byte of a standard address, of an integrated address and of a subaddress. */
    internal val standardPrefix: Int,
    internal val integratedPrefix: Int,
    internal val subaddressPrefix: Int,
    public val p2pPort: Int,
    public val rpcPort: Int,
    /** The hash of block 0, in the hex digits that a node gives. */
    public val genesisHash: String,
) {
    MAINNET("mainnet", 7, 8, 13, 19743, 19744, MAINNET_GENESIS),
    TESTNET(
        "testnet", 85, 86, 91, 29743, 29744,
        "d482cf7fd283590e41da304e6b5c539be31449a59e1c8dcdbf44287eb87f0a1b",
    ),
    STAGENET(
        "stagenet", 109, 110, 115, 39743, 39744,
        "2c6413edda8886b2d0ee333c9bd5ea126d29686421a0725edc82299831973044",
    ),

    /**
     * A private chain on one computer, for developers. Its addresses and its block 0 are those of mainnet, so only
     * [nettype] tells the two apart, and that is nothing but what a node says. See [isAllowedIn].
     */
    REGTEST("fakechain", 7, 8, 13, 19743, 19744, MAINNET_GENESIS),
    ;

    /**
     * Whether a build of the app may use this network. Until Ombre's mainnet has launched, no build uses it. Regtest is
     * for debug builds only: a release build must not take a node's word for it that its chain is not mainnet.
     */
    public fun isAllowedIn(build: BuildKind): Boolean = isAllowedIn(build, MAINNET_HAS_LAUNCHED)

    internal fun isAllowedIn(build: BuildKind, mainnetHasLaunched: Boolean): Boolean = when (this) {
        MAINNET -> mainnetHasLaunched
        TESTNET, STAGENET -> true
        REGTEST -> build == BuildKind.DEBUG
    }
}

public enum class BuildKind { RELEASE, DEBUG }

/** Becomes true in a release that is made after Ombre's mainnet has launched. No setting changes it. */
public const val MAINNET_HAS_LAUNCHED: Boolean = false

private const val MAINNET_GENESIS = "2332d5cb4390d0b05b54181b2ee43784092ec963cb417d5c291df69e68832a26"
