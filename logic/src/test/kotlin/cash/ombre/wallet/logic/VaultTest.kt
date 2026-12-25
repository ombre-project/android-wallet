// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import cash.ombre.wallet.core.Outcome
import java.io.File
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultTest {
    /** An AES key in memory. It says no when it is told to, and remembers every password that it saw. */
    private class TestKey : DeviceKey {
        var key: SecretKey? = null
        var problem: VaultProblem? = null
        var isForgetful = false
        val seen = ArrayList<ByteArray>()

        override fun make(): Outcome<KeyPlace, VaultProblem> {
            key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
            return Outcome.Ok(KeyPlace.SOFTWARE)
        }

        override fun place(): Outcome<KeyPlace, VaultProblem> =
            if (key == null) Outcome.Bad(VaultProblem.KEY_LOST) else Outcome.Ok(KeyPlace.SOFTWARE)

        override fun encrypt(plain: ByteArray, label: ByteArray): Outcome<Sealed, VaultProblem> = with(Cipher.ENCRYPT_MODE, null) {
            seen.add(plain)
            it.updateAAD(label)
            Sealed(it.iv, it.doFinal(plain))
        }

        override fun decrypt(sealed: Sealed, label: ByteArray): Outcome<ByteArray, VaultProblem> =
            with(Cipher.DECRYPT_MODE, sealed.nonce) {
                it.updateAAD(label)
                it.doFinal(sealed.data).also { plain -> seen.add(plain); if (isForgetful) plain[0]++ }
            }

        private fun <T> with(mode: Int, nonce: ByteArray?, block: (Cipher) -> T): Outcome<T, VaultProblem> {
            problem?.let { return Outcome.Bad(it) }
            val key = key ?: return Outcome.Bad(VaultProblem.KEY_LOST)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            return try {
                if (nonce == null) cipher.init(mode, key) else cipher.init(mode, key, GCMParameterSpec(128, nonce))
                Outcome.Ok(block(cipher))
            } catch (_: GeneralSecurityException) {
                Outcome.Bad(VaultProblem.DAMAGED)
            }
        }

        override fun delete() {
            key = null
        }
    }

    private val file = File(temporaryFolder(), "vault")
    private val key = TestKey()
    private val vault = Vault(file, key)

    private fun make() {
        assertEquals(KeyPlace.SOFTWARE, vault.prepare().value())
        assertEquals(Outcome.Ok(Unit), vault.create())
    }

    private fun password() = vault.open { it.copyOf() }.value()

    @Test
    fun `a password comes back, and is a new one every time`() {
        val passwords = List(3) {
            vault.delete()
            assertFalse(vault.exists)
            make()
            assertTrue(vault.exists)
            assertContentEquals(password(), password())
            assertContentEquals(password(), Vault(file, key).open { it.copyOf() }.value())
            password()
        }
        assertEquals(3, passwords.map { it.asList() }.distinct().size)
        assertTrue(passwords.all { it.size == 32 })
        assertEquals(1 + 12 + 32 + 16, file.length().toInt())
        assertEquals(listOf(file.name), file.parentFile.list()!!.asList())
    }

    @Test
    fun `a password is never replaced`() {
        make()
        val old = password()
        assertFailsWith<IllegalStateException> { vault.prepare() }
        assertFailsWith<IllegalStateException> { vault.create() }
        assertContentEquals(old, password())
    }

    @Test
    fun `every copy of the password is overwritten`() {
        make()
        var lent: ByteArray? = null
        assertEquals(32, vault.open { lent = it; it.count { byte -> byte in Byte.MIN_VALUE..Byte.MAX_VALUE } }.value())
        assertFailsWith<IllegalStateException> { vault.open { lent = it; error("something went wrong") } }
        assertContentEquals(ByteArray(32), lent)
        vault.delete()
        assertEquals(KeyPlace.SOFTWARE, vault.prepare().value())
        key.problem = VaultProblem.OWNER_NEEDED
        assertEquals(VaultProblem.OWNER_NEEDED, vault.create().reason())
        key.problem = null
        key.isForgetful = true
        assertEquals(VaultProblem.PHONE, vault.create().reason())
        assertEquals(6, key.seen.size)
        for (copy in key.seen) assertContentEquals(ByteArray(32), copy)
    }

    @Test
    fun `a vault that would not open again is not kept`() {
        assertEquals(KeyPlace.SOFTWARE, vault.prepare().value())
        key.isForgetful = true
        assertEquals(VaultProblem.PHONE, vault.create().reason())
        assertFalse(vault.exists)
    }

    @Test
    fun `any change of the file is noticed`() {
        make()
        val good = file.readBytes()
        for (i in good.indices) {
            file.writeBytes(good.copyOf().also { it[i] = (it[i] + 1).toByte() })
            assertEquals(VaultProblem.DAMAGED, vault.open { }.reason(), "byte $i")
        }
        for (size in listOf(0, 1, 12, 13, 60)) {
            file.writeBytes(good.copyOf(size))
            assertEquals(VaultProblem.DAMAGED, vault.open { }.reason(), "$size bytes")
        }
        file.writeBytes(good + 0)
        assertEquals(VaultProblem.DAMAGED, vault.open { }.reason())
        file.writeBytes(good)
        assertEquals(Outcome.Ok(Unit), vault.open { })
    }

    @Test
    fun `what the key says is passed on`() {
        assertEquals(VaultProblem.KEY_LOST, vault.create().reason())
        assertFalse(vault.exists)
        assertEquals(VaultProblem.DAMAGED, vault.open { }.reason(), "no file")
        make()
        for (problem in VaultProblem.entries) {
            key.problem = problem
            assertEquals(problem, vault.open { }.reason())
        }
        key.problem = null
        assertEquals(KeyPlace.SOFTWARE, key.make().value())
        assertEquals(VaultProblem.DAMAGED, vault.open { }.reason(), "another key")
        key.delete()
        assertEquals(VaultProblem.KEY_LOST, vault.place().reason())
        assertEquals(VaultProblem.KEY_LOST, vault.open { }.reason())
        vault.delete()
        assertFalse(vault.exists)
        assertEquals(null, key.key)
    }
}
