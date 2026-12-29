package com.nodal.app.data.connection

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.google.crypto.tink.Aead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.nodal.app.domain.messaging.RelayCrypto
import com.nodal.app.domain.model.DeviceIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class DeviceRelayIdentity @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tls: DeviceTlsIdentity,
) {
    private var cached: Pair<String, RelayCrypto>? = null

    @Synchronized
    fun load(identity: DeviceIdentity): RelayCrypto {
        val entry = tls.entry(identity.deviceId, identity.keyGeneration)
        val pin = tlsPeer(entry.certificate as java.security.cert.X509Certificate).fingerprint
        val alias = "nodal-relay-v1-$pin"
        cached?.takeIf { it.first == alias }?.let { return it.second }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val file = AtomicFile(File(context.noBackupFilesDir, "$alias.keyset"))
        val existing = if (file.baseFile.exists() || store.containsAlias(alias)) {
            try { file.readFully() } catch (_: java.io.FileNotFoundException) { null }
        } else null
        if (!store.containsAlias(alias)) {
            check(existing == null) { "Relay encryption key cannot be opened" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
        val key = store.getKey(alias, null) as SecretKey
        val aead = object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.ENCRYPT_MODE, key)
                    check(iv.size == 12)
                    updateAAD(associatedData)
                    iv + doFinal(plaintext)
                }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    require(ciphertext.size > 28)
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext, 0, 12))
                    updateAAD(associatedData)
                    doFinal(ciphertext, 12, ciphertext.size - 12)
                }
        }
        com.google.crypto.tink.hybrid.HybridConfig.register()
        val binding = alias.encodeToByteArray()
        val keyset = if (existing != null) {
            TinkProtoKeysetFormat.parseEncryptedKeyset(existing, aead, binding)
        } else {
            RelayCrypto.generateKeyset().also {
                val output = file.startWrite()
                try {
                    output.write(TinkProtoKeysetFormat.serializeEncryptedKeyset(it, aead, binding))
                    file.finishWrite(output)
                } catch (e: Exception) {
                    file.failWrite(output)
                    throw e
                }
            }
        }
        return RelayCrypto(entry.certificate.publicKey.encoded, entry.privateKey, keyset)
            .also { cached = alias to it }
    }
}
