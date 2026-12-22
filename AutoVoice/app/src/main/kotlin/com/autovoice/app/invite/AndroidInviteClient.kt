package com.autovoice.app.invite

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.autovoice.common.invite.HttpInviteClient
import com.autovoice.common.invite.InstallationStore
import com.autovoice.common.invite.InviteClient
import com.autovoice.common.invite.inviteOrigin
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID

object AndroidInviteClient {
    private val clients = mutableMapOf<String, InviteClient>()

    /** First use reads installation metadata and Keystore. Call off the main thread. */
    @Synchronized
    fun create(context: Context, origin: String): InviteClient {
        val canonical = inviteOrigin(origin)
        return clients.getOrPut(canonical) {
            val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            val name = "invite-" + Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
            HttpInviteClient(canonical, AndroidStore(File(context.noBackupFilesDir, name), name))
        }
    }
}

private class AndroidStore(path: File, private val alias: String) : InstallationStore {
    private val file = AtomicFile(path)
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override var installationId = UUID.randomUUID().toString()
        private set
    @Volatile override var deviceId: String? = null
        private set

    init {
        try {
            DataInputStream(file.openRead()).use {
                installationId = UUID.fromString(it.readUTF()).toString()
                deviceId = it.readUTF().ifEmpty { null }
            }
            if (keys() == null) clear()
        } catch (_: FileNotFoundException) {
            // No persisted installation. Never reuse an orphaned signing key.
            if (keyStore.containsAlias(alias)) clear()
        }
    }

    override fun keys(): KeyPair? {
        val entry = keyStore.getEntry(alias, null) as? KeyStore.PrivateKeyEntry ?: return null
        return KeyPair(entry.certificate.publicKey, entry.privateKey)
    }

    override fun generate(): KeyPair {
        // Persist before redemption so a lost activation response can be retried after restart.
        persist("")
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            .apply { initialize(spec) }.generateKeyPair()
    }

    override fun bind(deviceId: String) {
        persist(deviceId)
        this.deviceId = deviceId
    }

    private fun persist(id: String) {
        val output = file.startWrite()
        try {
            DataOutputStream(output).apply {
                writeUTF(installationId)
                writeUTF(id)
                flush()
            }
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    override fun clear() {
        deviceId = null
        installationId = UUID.randomUUID().toString()
        keyStore.deleteEntry(alias)
        file.delete()
    }
}
