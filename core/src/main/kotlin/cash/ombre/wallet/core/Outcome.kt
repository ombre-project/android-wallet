// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.core

/**
 * What a check of untrusted input gives: a value, or the reason why there is none.
 *
 * A reason never quotes the input. The input can be a secret, and messages end up in logs. The app has the sentences
 * that people read.
 */
public sealed interface Outcome<out T, out E> {
    public data class Ok<out T>(public val value: T) : Outcome<T, Nothing>
    public data class Bad<out E>(public val reason: E) : Outcome<Nothing, E>
}
