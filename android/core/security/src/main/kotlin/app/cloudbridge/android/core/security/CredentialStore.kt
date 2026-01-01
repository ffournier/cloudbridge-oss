// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Everything the device holds about its hub pairing. Stored only encrypted (see [CredentialStore]). */
@Serializable
data class HubCredentials(
    val host: String,
    val port: Int,
    @SerialName("ca_fingerprint") val caFingerprint: String,
    /** CA certificate DER, base64. Re-checked against [caFingerprint] every time a client is built. */
    @SerialName("ca_der_b64") val caDerBase64: String,
    @SerialName("client_id") val clientId: String,
    val token: String,
    @SerialName("paired_at") val pairedAtEpochMs: Long,
) {
    override fun toString(): String =
        "HubCredentials(host=$host, port=$port, ca=$caFingerprint, clientId=$clientId, token=<redacted>)"
}

/**
 * Small encrypted file: `version(1) || AES-GCM(iv || ct)`. Writes go to a temp file that is fsynced and renamed so a
 * crash never leaves a half-written credential.
 */
class EncryptedFileStore(
    private val file: File,
    private val cipher: AeadCipher,
    private val associatedData: ByteArray,
) {
    fun read(): ByteArray? {
        if (!file.exists()) return null
        val blob = file.readBytes()
        if (blob.isEmpty() || blob[0] != VERSION) return null
        return cipher.decrypt(blob.copyOfRange(1, blob.size), associatedData)
    }

    fun write(plaintext: ByteArray) {
        val blob = byteArrayOf(VERSION) + cipher.encrypt(plaintext, associatedData)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(blob)
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Could not replace ${file.name}")
        }
    }

    fun delete() {
        file.delete()
        File(file.parentFile, file.name + ".tmp").delete()
    }

    private companion object {
        const val VERSION: Byte = 1
    }
}

/** Holds the hub credentials in memory and persists them through an [EncryptedFileStore]. */
class CredentialStore(private val store: EncryptedFileStore) {
    private val json = Json { ignoreUnknownKeys = true }
    private val _credentials = MutableStateFlow(loadOrNull())
    val credentials: StateFlow<HubCredentials?> = _credentials.asStateFlow()

    val current: HubCredentials? get() = _credentials.value

    private fun loadOrNull(): HubCredentials? = try {
        store.read()?.let { json.decodeFromString(HubCredentials.serializer(), it.decodeToString()) }
    } catch (_: Exception) {
        // Undecryptable (key lost after a device restore) or corrupt: treat as unpaired.
        null
    }

    @Synchronized
    fun save(credentials: HubCredentials) {
        store.write(json.encodeToString(HubCredentials.serializer(), credentials).encodeToByteArray())
        _credentials.value = credentials
    }

    @Synchronized
    fun clear() {
        store.delete()
        _credentials.value = null
    }
}
