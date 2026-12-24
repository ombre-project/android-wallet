// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/**
 * A private key: a number from 1 to L - 1, with L the order of the curve's main group.
 *
 * [close] overwrites it. Keep a key no longer than needed: `key.use { ... }`. Its text never shows it. Only one thread
 * at a time may use a key.
 */
public class SecretKey private constructor(private val bytes: ByteArray) : AutoCloseable {
    private var isClosed = false

    public fun publicKey(): PublicKey {
        val point = Ed25519.multiplyBase(bytes())
        return PublicKey.ofPoint(point).also { point.wipe() }
    }

    /** The 64 hex digits that Ombre's wallets show. Overwrite the array after use. */
    public fun toHex(): CharArray = Hex.encode(bytes())

    /** The key itself, not a copy. */
    internal fun bytes(): ByteArray {
        check(!isClosed) { "this key has been closed" }
        return bytes
    }

    override fun close() {
        bytes.fill(0)
        isClosed = true
    }

    override fun toString(): String = "SecretKey(hidden)"

    public companion object {
        /** Reads the 64 hex digits that Ombre's wallets show; null if they are not a private key. */
        public fun fromHex(text: CharSequence): SecretKey? {
            val bytes = Hex.decode(text) ?: return null
            if (bytes.size == 32 && Ed25519.isScalar(bytes)) return SecretKey(bytes)
            bytes.fill(0)
            return null
        }

        /** The key that 32 bytes give modulo L; null for a multiple of L. */
        internal fun reduced(bytes: ByteArray): SecretKey? {
            val key = Ed25519.reduce(bytes)
            return if (Ed25519.isScalar(key)) SecretKey(key) else null
        }
    }
}

/** A public key as addresses have it: a point of the curve's main group other than the neutral one. */
public class PublicKey private constructor(private val bytes: ByteArray) {
    internal fun toBytes(): ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean = other is PublicKey && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = Hex.encode(bytes).concatToString()

    internal companion object {
        /** The key that 32 bytes stand for; null if Ombre's core would refuse an address with it. */
        fun of(bytes: ByteArray): PublicKey? {
            val point = Ed25519.decode(bytes) ?: return null
            return if (Ed25519.isKey(point)) PublicKey(bytes.copyOf()) else null
        }

        /** The key of a point that was calculated from keys, and so needs no check. */
        fun ofPoint(point: Ed25519.Point): PublicKey = PublicKey(Ed25519.encode(point))
    }
}

/** What belongs to what in a wallet: the view key and the addresses that follow from its keys. */
public object WalletKeys {
    private val SUBADDRESS_TAG = "SubAddr\u0000".encodeToByteArray()

    /** The private view key of a wallet that has a seed. It follows from the spend key. */
    public fun viewKeyOf(spendKey: SecretKey): SecretKey {
        val hash = Keccak.hash(spendKey.bytes())
        return checkNotNull(SecretKey.reduced(hash)).also { hash.fill(0) }
    }

    /** The address with number 0 in account 0, which a wallet shows first. */
    public fun standardAddress(network: Network, spendKey: PublicKey, viewKey: SecretKey): Address =
        Address(network, Address.Kind.STANDARD, spendKey, viewKey.publicKey())

    /** The address with number [index] in account number [account]. Number 0 in account 0 is the standard address. */
    public fun subaddress(
        network: Network, spendKey: PublicKey, viewKey: SecretKey, account: Int, index: Int,
    ): Address {
        require(account >= 0 && index >= 0)
        if (account == 0 && index == 0) return standardAddress(network, spendKey, viewKey)
        val hash = Keccak.hash(SUBADDRESS_TAG, viewKey.bytes(), littleEndian(account), littleEndian(index))
        val offset = Ed25519.reduce(hash)
        val spendPoint = checkNotNull(Ed25519.decode(spendKey.toBytes()))
        Ed25519.addTo(spendPoint, Ed25519.multiplyBase(offset))
        val viewPoint = Ed25519.multiply(viewKey.bytes(), spendPoint)
        hash.fill(0)
        offset.fill(0)
        return Address(
            network, Address.Kind.SUBADDRESS, PublicKey.ofPoint(spendPoint), PublicKey.ofPoint(viewPoint),
        )
    }

    /**
     * What is wrong with an address and private keys that are meant to be one wallet; null if they belong together.
     * Without a spend key, the wallet can only watch.
     *
     * Nothing else is sure to notice it: `generate_from_keys` of ombre-wallet-rpc takes an address that does not
     * belong to the keys, and coins sent to such an address can be lost.
     */
    public fun problemWith(address: Address, viewKey: SecretKey, spendKey: SecretKey?): KeyProblem? = when {
        address.kind != Address.Kind.STANDARD -> KeyProblem.NOT_STANDARD
        viewKey.publicKey() != address.viewKey -> KeyProblem.VIEW_KEY
        spendKey != null && spendKey.publicKey() != address.spendKey -> KeyProblem.SPEND_KEY
        else -> null
    }

    private fun littleEndian(number: Int) = ByteArray(4) { (number ushr (8 * it)).toByte() }
}

public enum class KeyProblem {
    /** A subaddress or an integrated address. A wallet is restored from its standard address. */
    NOT_STANDARD,

    /** The private view key belongs to another address. */
    VIEW_KEY,

    /** The private spend key belongs to another address. */
    SPEND_KEY,
}
