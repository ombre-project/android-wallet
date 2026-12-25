// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import cash.ombre.wallet.core.Outcome
import cash.ombre.wallet.logic.DeviceKey
import cash.ombre.wallet.logic.KeyPlace
import cash.ombre.wallet.logic.Sealed
import cash.ombre.wallet.logic.VaultProblem
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * A key of the Android Keystore. For [OWNER_SECONDS] seconds after the owner has unlocked it, the app can use it, but
 * never read it. It is not the app that enforces this, but the phone's secure hardware.
 *
 * The time limit has a reason: on Android 9 and 10, a key that has to be unlocked for every single use takes no PIN.
 */
class AndroidKey(private val context: Context, private val name: String) : DeviceKey {
    override fun make(): Outcome<KeyPlace, VaultProblem> {
        if (!context.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            return Outcome.Bad(VaultProblem.NO_SCREEN_LOCK)
        }
        val made = attempt {
            val hasStrongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
            if (hasStrongBox) {
                try {
                    generate(inStrongBox = true)
                } catch (_: ProviderException) {   // StrongBoxUnavailableException, and what some phones throw instead
                    generate(inStrongBox = false)
                }
            } else {
                generate(inStrongBox = false)
            }
        }
        return if (made is Outcome.Bad) made else place()
    }

    private fun generate(inStrongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setIsStrongBoxBacked(inStrongBox)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(
                OWNER_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(OWNER_SECONDS)
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(spec.build())
        generator.generateKey()
    }

    /** Before Android 12, a phone does not say whether it is the StrongBox: that counts as secure hardware, too. */
    override fun place(): Outcome<KeyPlace, VaultProblem> = attempt {
        val info = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .getKeySpec(key(), KeyInfo::class.java) as KeyInfo
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeyPlace.STRONGBOX
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE ->
                    KeyPlace.SECURE_HARDWARE
                else -> KeyPlace.SOFTWARE
            }
        } else {
            @Suppress("DEPRECATION")
            if (info.isInsideSecureHardware) KeyPlace.SECURE_HARDWARE else KeyPlace.SOFTWARE
        }
    }

    override fun encrypt(plain: ByteArray, label: ByteArray): Outcome<Sealed, VaultProblem> = attempt {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key())   // the Keystore makes the nonce
        cipher.updateAAD(label)
        Sealed(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(sealed: Sealed, label: ByteArray): Outcome<ByteArray, VaultProblem> = attempt {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(8 * Sealed.PROOF_SIZE, sealed.nonce))
        cipher.updateAAD(label)
        cipher.doFinal(sealed.data)
    }

    override fun delete() {
        attempt { store().deleteEntry(name) }
    }

    private fun store() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    /** When the screen lock is removed, Android 12 and later delete the key; before that, it stays and is useless. */
    private fun key() = store().getKey(name, null) as SecretKey? ?: throw UnrecoverableKeyException()

    private inline fun <T> attempt(block: () -> T): Outcome<T, VaultProblem> = try {
        Outcome.Ok(block())
    } catch (_: UserNotAuthenticatedException) {
        Outcome.Bad(VaultProblem.OWNER_NEEDED)
    } catch (_: KeyPermanentlyInvalidatedException) {
        Outcome.Bad(VaultProblem.KEY_LOST)
    } catch (_: UnrecoverableKeyException) {
        Outcome.Bad(VaultProblem.KEY_LOST)
    } catch (_: AEADBadTagException) {
        Outcome.Bad(VaultProblem.DAMAGED)
    } catch (_: GeneralSecurityException) {
        Outcome.Bad(VaultProblem.PHONE)
    } catch (_: ProviderException) {
        Outcome.Bad(VaultProblem.PHONE)
    } catch (_: IOException) {
        Outcome.Bad(VaultProblem.PHONE)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val CIPHER = "AES/GCM/NoPadding"

        /** Long enough for a slow StrongBox to use the key twice, as [cash.ombre.wallet.logic.Vault.create] does. */
        const val OWNER_SECONDS = 15
    }
}
