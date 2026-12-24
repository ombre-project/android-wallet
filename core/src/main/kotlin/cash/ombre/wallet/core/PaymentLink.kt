// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/**
 * An `ombre:` link, which asks for a payment. Ombre's wallets show it as a QR code.
 *
 * Whoever made the link chose everything in it. The app shows [recipient] and [description] as the link's words, not as
 * facts, and [unknown] as something that it does not understand.
 */
public class PaymentLink(
    public val address: Address,
    /** Null if the payer decides. */
    public val amount: Amount? = null,
    public val recipient: String = "",
    public val description: String = "",
    /** Parts of a link that this version does not know, as they were in it. [toString] leaves them out. */
    public val unknown: List<String> = emptyList(),
) {
    /** The link, as Ombre's other wallets write it. */
    override fun toString(): String {
        val parts = buildList {
            if (amount != null && amount > Amount.ZERO) add("$AMOUNT=${amount.toExactString()}")
            if (recipient.isNotEmpty()) add("$RECIPIENT=${escape(recipient)}")
            if (description.isNotEmpty()) add("$DESCRIPTION=${escape(description)}")
        }
        return SCHEME + address + if (parts.isEmpty()) "" else parts.joinToString("&", prefix = "?")
    }

    public companion object {
        public const val SCHEME: String = "ombre:"
        private const val AMOUNT = "tx_amount"
        private const val RECIPIENT = "recipient_name"
        private const val DESCRIPTION = "tx_description"
        private const val PAYMENT_ID = "tx_payment_id"

        /** Reads a link for [network], by the rules of Ombre's wallets (wallet2::parse_uri). */
        public fun parse(text: String, network: Network): Outcome<PaymentLink, LinkProblem> {
            if (!text.startsWith(SCHEME)) return Outcome.Bad(LinkProblem.Scheme)
            val addressText = text.substring(SCHEME.length).substringBefore('?')
            val address = when (val found = Address.parse(addressText, network)) {
                is Outcome.Ok -> found.value
                is Outcome.Bad -> return Outcome.Bad(LinkProblem.InAddress(found.reason))
            }
            val query = text.substringAfter('?', "")
            val values = HashMap<String, String>()
            val unknown = ArrayList<String>()
            for (part in if (query.isEmpty()) emptyList() else query.split('&')) {
                val (name, value) = part.split('=').takeIf { it.size == 2 } ?: return Outcome.Bad(LinkProblem.Part)
                if (values.put(name, value) != null) return Outcome.Bad(LinkProblem.Part)
                if (name !in KNOWN) unknown.add(part)
            }
            if (PAYMENT_ID in values) return Outcome.Bad(LinkProblem.PaymentId)
            val amount = when (val found = values[AMOUNT]?.let { Amount.parse(it) }) {
                null -> null
                is Outcome.Ok -> found.value
                is Outcome.Bad -> return Outcome.Bad(LinkProblem.InAmount(found.reason))
            }
            return Outcome.Ok(
                PaymentLink(
                    address, amount, unescape(values[RECIPIENT].orEmpty()), unescape(values[DESCRIPTION].orEmpty()),
                    unknown,
                ),
            )
        }

        private val KNOWN = setOf(AMOUNT, RECIPIENT, DESCRIPTION, PAYMENT_ID)

        /**
         * Characters that become % and two hex digits, besides everything up to the space and from `{` on. The list is
         * that of Ombre's wallets, and `=`. The wallets do not escape that one, and then cannot read their own link.
         */
        private const val ESCAPED = "\"<>%\\^[]`+$,@:;!#&="

        private fun escape(text: String) = buildString {
            for (byte in text.encodeToByteArray()) {
                val code = byte.toInt() and 0xff
                if (code <= ' '.code || code >= '{'.code || code.toChar() in ESCAPED) {
                    append('%').append(Hex.encode(byteArrayOf(byte)).concatToString().uppercase())
                } else {
                    append(code.toChar())
                }
            }
        }

        /** What is not % and two hex digits stays as it is. Bytes that are no UTF-8 become U+FFFD. */
        private fun unescape(text: String): String {
            val bytes = text.encodeToByteArray()
            var size = 0
            var i = 0
            while (i < bytes.size) {
                val count = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) 3 else 1
                val high = if (count == 3) Hex.valueOf(bytes[i + 1].toInt().toChar()) else -1
                val low = if (count == 3) Hex.valueOf(bytes[i + 2].toInt().toChar()) else -1
                if (high >= 0 && low >= 0) {
                    bytes[size++] = (high shl 4 or low).toByte()
                } else {
                    for (k in 0 until count) bytes[size++] = bytes[i + k]
                }
                i += count
            }
            return bytes.decodeToString(0, size)
        }
    }
}

public sealed interface LinkProblem {
    /** It does not begin with `ombre:`. */
    public data object Scheme : LinkProblem

    public data class InAddress(public val reason: AddressProblem) : LinkProblem

    public data class InAmount(public val reason: AmountProblem) : LinkProblem

    /** A part is not `name=value`, or a name comes twice. */
    public data object Part : LinkProblem

    /**
     * It asks for a payment ID next to the address. Ombre's wallets no longer send such payments, and without the ID
     * the receiver may not know whose payment it is. An integrated address has the ID in it instead.
     */
    public data object PaymentId : LinkProblem
}
