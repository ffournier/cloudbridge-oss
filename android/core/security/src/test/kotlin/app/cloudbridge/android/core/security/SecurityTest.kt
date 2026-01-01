// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class SecurityTest {
    @get:Rule val tmp = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmCipher { key }

    @Test
    fun encryptedStore_roundTrips_andNeverWritesPlaintext() {
        val file = File(tmp.root, "creds.bin")
        val store = EncryptedFileStore(file, cipher, "aad".toByteArray())
        val secret = "token-ABCDEFGHIJKLMNOP".toByteArray()
        store.write(secret)
        assertArrayEquals(secret, store.read())
        val raw = file.readBytes().decodeToString(throwOnInvalidSequence = false)
        assertFalse(raw.contains("token-ABCDEFGHIJKLMNOP"))
    }

    @Test(expected = javax.crypto.AEADBadTagException::class)
    fun encryptedStore_rejectsTamperedFile() {
        val file = File(tmp.root, "creds.bin")
        val store = EncryptedFileStore(file, cipher, "aad".toByteArray())
        store.write("hello".toByteArray())
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        store.read()
    }

    @Test
    fun credentialStore_treatsUndecryptableAsUnpaired() {
        val file = File(tmp.root, "creds.bin")
        EncryptedFileStore(file, cipher, "aad".toByteArray()).write("{}".toByteArray())
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = CredentialStore(EncryptedFileStore(file, AesGcmCipher { otherKey }, "aad".toByteArray()))
        assertNull(store.current)
    }

    @Test
    fun appLock_locksOnColdStartAndAfterTimeout() {
        var now = 0L
        val lock = AppLockManager { now }
        lock.setPolicy(enabled = true, timeoutMs = 1_000)
        assertTrue(lock.locked.value)
        lock.unlock()
        lock.onBackground(); now += 500; lock.onForeground()
        assertFalse(lock.locked.value)
        lock.onBackground(); now += 1_000; lock.onForeground()
        assertTrue(lock.locked.value)
        lock.setPolicy(enabled = false, timeoutMs = 1_000)
        assertEquals(false, lock.locked.value)
    }
}
