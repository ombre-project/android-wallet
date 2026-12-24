// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/** An address that coins can be sent to. There is none with a wrong checksum or with keys that cannot receive. */
public class Address internal constructor(
    public val network: Network,
    public val kind: Kind,
    public val spendKey: PublicKey,
    public val viewKey: PublicKey,
    private val paymentIdBytes: ByteArray? = null,
) {
    public enum class Kind {
        STANDARD,

        /** One of the many further addresses of a wallet. */
        SUBADDRESS,

        /** A standard address with a payment ID in it, by which its owner tells payments apart. */
        INTEGRATED,
    }

    init {
        require((paymentIdBytes != null) == (kind == Kind.INTEGRATED))
    }

    private val text: String = run {
        val body = byteArrayOf(network.prefixOf(kind).toByte()) + spendKey.toBytes() + viewKey.toBytes() +
            (paymentIdBytes ?: ByteArray(0))
        Base58.encode(body + checksumOf(body))
    }

    /** The payment ID of an integrated address, in 16 hex digits. */
    public val paymentId: String? = paymentIdBytes?.let { Hex.encode(it).concatToString() }

    /** The integrated address with a payment ID of 16 hex digits; null if this address or the ID does not allow it. */
    public fun withPaymentId(paymentId: String): Address? {
        val bytes = Hex.decode(paymentId)
        if (kind != Kind.STANDARD || bytes?.size != PAYMENT_ID_SIZE) return null
        return Address(network, Kind.INTEGRATED, spendKey, viewKey, bytes)
    }

    /** The address as people pass it on. */
    override fun toString(): String = text

    override fun equals(other: Any?): Boolean = other is Address && network == other.network && text == other.text

    override fun hashCode(): Int = text.hashCode()

    public companion object {
        private const val KEY_SIZE = 32
        private const val PAYMENT_ID_SIZE = 8
        private const val CHECKSUM_SIZE = 4

        /** Reads an address of [network]. It takes the exact text, without spaces around it. */
        public fun parse(text: String, network: Network): Outcome<Address, AddressProblem> {
            val data = Base58.decode(text)
            if (data == null || data.size <= CHECKSUM_SIZE) return Outcome.Bad(AddressProblem.FORMAT)
            val body = data.copyOf(data.size - CHECKSUM_SIZE)
            if (!data.copyOfRange(body.size, data.size).contentEquals(checksumOf(body))) {
                return Outcome.Bad(AddressProblem.CHECKSUM)
            }
            // Every prefix of Ombre's is below 128. The first byte of a longer one is not, and so matches none.
            val prefix = body[0].toInt() and 0xff
            val kind = network.kindOf(prefix) ?: return Outcome.Bad(
                if (Network.entries.any { it.kindOf(prefix) != null }) AddressProblem.OTHER_NETWORK
                else AddressProblem.OTHER_COIN,
            )
            val idSize = if (kind == Kind.INTEGRATED) PAYMENT_ID_SIZE else 0
            if (body.size != 1 + 2 * KEY_SIZE + idSize) return Outcome.Bad(AddressProblem.FORMAT)
            val spendKey = PublicKey.of(body.copyOfRange(1, 1 + KEY_SIZE))
            val viewKey = PublicKey.of(body.copyOfRange(1 + KEY_SIZE, 1 + 2 * KEY_SIZE))
            if (spendKey == null || viewKey == null) return Outcome.Bad(AddressProblem.KEYS)
            val paymentId = if (idSize > 0) body.copyOfRange(1 + 2 * KEY_SIZE, body.size) else null
            return Outcome.Ok(Address(network, kind, spendKey, viewKey, paymentId))
        }

        private fun checksumOf(body: ByteArray) = Keccak.hash(body).copyOf(CHECKSUM_SIZE)

        private fun Network.prefixOf(kind: Kind) = when (kind) {
            Kind.STANDARD -> standardPrefix
            Kind.SUBADDRESS -> subaddressPrefix
            Kind.INTEGRATED -> integratedPrefix
        }

        private fun Network.kindOf(prefix: Int) = Kind.entries.find { prefixOf(it) == prefix }
    }
}

public enum class AddressProblem {
    /** Not an address: a wrong character, or a length that no address has. */
    FORMAT,

    /** The check digits do not fit: a character is wrong, missing or too many. */
    CHECKSUM,

    /** An Ombre address, but of another network. */
    OTHER_NETWORK,

    /** An address of another coin. */
    OTHER_COIN,

    /** The keys in it cannot receive coins. Whoever made it, made it wrong. */
    KEYS,
}
