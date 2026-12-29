package com.nodal.app.data.connection

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

internal data class TlsPeer(val id: UUID, val fingerprint: String, val contactsProtocol: Boolean = false,
    val wifiHandoffProtocol: Boolean = false, val deletionProtocol: Boolean = false, val attachmentProtocol: Boolean = false,
    val relayProtocol: Boolean = false)

internal fun tlsPeer(certificate: X509Certificate): TlsPeer {
    val subject = certificate.subjectX500Principal.getName(X500Principal.RFC2253)
    val id = runCatching { UUID.fromString(subject.removePrefix("CN=")) }.getOrNull()
        ?: throw CertificateException("Invalid Nodal identity certificate")
    if (subject != "CN=$id" || certificate.issuerX500Principal != certificate.subjectX500Principal ||
        certificate.publicKey.algorithm != "EC") throw CertificateException("Invalid Nodal identity certificate")
    certificate.verify(certificate.publicKey)
    val digest = MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
    return TlsPeer(id, digest.joinToString("") { "%02x".format(it) })
}

/** A self-signed certificate supplies a key and UUID. The session layer enforces the stored binding. */
internal fun nodalTlsContext(key: PrivateKey, certificate: X509Certificate): SSLContext {
    val keys = object : X509ExtendedKeyManager() {
        private fun alias(type: String?) = "identity".takeIf { type == "EC" }
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = alias(type)?.let { arrayOf(it) }
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = getClientAliases(type, issuers)
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            types?.firstNotNullOfOrNull(::alias)
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(type)
        override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
            types?.firstNotNullOfOrNull(::alias)
        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(type)
        override fun getCertificateChain(alias: String?) = if (alias == "identity") arrayOf(certificate) else null
        override fun getPrivateKey(alias: String?) = key.takeIf { alias == "identity" }
    }
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = check(chain)
        private fun check(chain: Array<out X509Certificate>) {
            val leaf = chain.singleOrNull() ?: throw CertificateException("Expected one identity certificate")
            try { tlsPeer(leaf) } catch (e: Exception) { throw CertificateException("Invalid Nodal certificate", e) }
        }
    }
    return SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(keys), arrayOf(trust), null) }
}

@Singleton
internal class DeviceTlsIdentity @Inject constructor() {
    fun newContext(id: UUID, generation: UUID? = null): SSLContext {
        val identity = entry(id, generation)
        // A new context per connection keeps TLS session resumption outside this protocol.
        return nodalTlsContext(identity.privateKey, identity.certificate as X509Certificate)
    }

    @Synchronized
    fun entry(id: UUID, generation: UUID?): KeyStore.PrivateKeyEntry {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = if (generation == null) "nodal-tls-v1-$id" else "nodal-tls-v1-$id-$generation"
        if (!store.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setCertificateSubject(X500Principal("CN=$id"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .build())
                generateKeyPair()
            }
        }
        return store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    }
}
