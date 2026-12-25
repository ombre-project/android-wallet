// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.Outcome
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/** Where a phone keeps a key. */
public enum class KeyPlace {
    /** A chip of its own that does nothing else. */
    STRONGBOX,

    /** A part of the processor that Android itself cannot look into. */
    SECURE_HARDWARE,

    /** Android's own memory. Whoever controls Android can copy the key. */
    SOFTWARE,
}

public enum class VaultProblem {
    /** The phone has no PIN, pattern or password. Android makes no key for its owner then. */
    NO_SCREEN_LOCK,

    /** The owner has to unlock the key now, with a fingerprint, a face, or what unlocks the screen. */
    OWNER_NEEDED,

    /**
     * The key is gone for good. Android destroys it when the screen lock is removed or the phone is reset. Nothing can
     * open the vault then; a wallet comes back from its 25 words or from a backup.
     */
    KEY_LOST,

    /** The file has been changed or cut off. */
    DAMAGED,

    /** The phone's key store did not work. */
    PHONE,
}

/**
 * An AES-256 key that never leaves the phone, and that works only for some seconds after the owner has unlocked it.
 * The app has the one of the Android Keystore.
 */
public interface DeviceKey {
    /** Makes a new key in the safest place that the phone has. The one before it is lost. */
    public fun make(): Outcome<KeyPlace, VaultProblem>

    /** Where the key is, or that it is gone. */
    public fun place(): Outcome<KeyPlace, VaultProblem>

    /** Encrypts with AES-256-GCM. [label] says what for: it has to be the same for decryption. */
    public fun encrypt(plain: ByteArray, label: ByteArray): Outcome<Sealed, VaultProblem>

    public fun decrypt(sealed: Sealed, label: ByteArray): Outcome<ByteArray, VaultProblem>

    public fun delete()
}

/** What AES-256-GCM gives: the nonce, and the encrypted bytes with their 16 bytes of proof. */
public class Sealed(public val nonce: ByteArray, public val data: ByteArray) {
    init {
        require(nonce.size == NONCE_SIZE)
    }

    public companion object {
        public const val NONCE_SIZE: Int = 12
        public const val PROOF_SIZE: Int = 16
    }
}

/**
 * Keeps the password of the wallet's files: 32 random bytes that nobody has to know or remember. In the file, they are
 * encrypted with a key of the phone.
 *
 * All of this can take a second or more on a phone, so it is not for the main thread.
 */
public class Vault(private val file: File, private val key: DeviceKey, private val random: SecureRandom = SecureRandom()) {
    public val exists: Boolean get() = file.isFile

    /** Where the key is, or that it is gone. */
    public fun place(): Outcome<KeyPlace, VaultProblem> = key.place()

    /**
     * Makes the key for a new password. It is an error to call this while there is a password: with its key, that one
     * would be lost.
     */
    public fun prepare(): Outcome<KeyPlace, VaultProblem> {
        check(!exists) { "there is a password already" }
        return key.make()
    }

    /**
     * Makes a new password and stores it. [prepare] comes before it, and the owner has to unlock the key. It opens the
     * vault once: one that does not open again would lock the user out.
     */
    public fun create(): Outcome<Unit, VaultProblem> {
        check(!exists) { "there is a password already" }
        val password = ByteArray(PASSWORD_SIZE).also { random.nextBytes(it) }
        try {
            val sealed = when (val result = key.encrypt(password, LABEL)) {
                is Outcome.Ok -> result.value
                is Outcome.Bad -> return result
            }
            file.replaceWith(byteArrayOf(VERSION) + sealed.nonce + sealed.data)
            val result = open { MessageDigest.isEqual(it, password) }
            if (result == Outcome.Ok(true)) return Outcome.Ok(Unit)
            file.delete()
            return if (result is Outcome.Bad) result else Outcome.Bad(VaultProblem.PHONE)
        } catch (_: IOException) {
            return Outcome.Bad(VaultProblem.PHONE)
        } finally {
            password.fill(0)
        }
    }

    /** Lends the password to [use]. It is overwritten as soon as that is done. */
    public fun <T> open(use: (ByteArray) -> T): Outcome<T, VaultProblem> {
        val content = try {
            file.readBytes()
        } catch (_: IOException) {
            return Outcome.Bad(VaultProblem.DAMAGED)
        }
        val start = 1 + Sealed.NONCE_SIZE
        if (content.size != start + PASSWORD_SIZE + Sealed.PROOF_SIZE || content[0] != VERSION) {
            return Outcome.Bad(VaultProblem.DAMAGED)
        }
        val sealed = Sealed(content.copyOfRange(1, start), content.copyOfRange(start, content.size))
        val password = when (val result = key.decrypt(sealed, LABEL)) {
            is Outcome.Ok -> result.value
            is Outcome.Bad -> return result
        }
        try {
            return Outcome.Ok(use(password))
        } finally {
            password.fill(0)
        }
    }

    /** Deletes the file and the key. */
    public fun delete() {
        file.delete()
        key.delete()
    }

    private companion object {
        const val PASSWORD_SIZE = 32
        const val VERSION: Byte = 1
        val LABEL = "Ombre Android Wallet, wallet password, version 1".encodeToByteArray()
    }
}
