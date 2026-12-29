package com.nodal.app.domain.connection

import java.util.UUID
import kotlinx.coroutines.flow.Flow

internal data class PeerTrust(
    val id: UUID,
    val fingerprint: String,
    val name: String,
    val revoked: Boolean,
    val created: Long,
    val updated: Long,
    val revision: String,
    val keyVersion: Int = 1,
)

internal interface PeerTrustStore {
    fun observe(peer: UUID): Flow<PeerTrust?>
    suspend fun read(peer: UUID): PeerTrust?
    suspend fun approve(peer: UUID, fingerprint: String, name: String, previous: PeerTrust?): Boolean
    suspend fun revoke(peer: UUID)
    suspend fun updateProfile(peer: UUID, revision: String, name: String): Boolean = false
    suspend fun revokeCurrent(peer: UUID, revision: String): Boolean = false
}

/** TLS has proven possession of this key. Permissions come from the pin and local consent. */
internal class SessionTrust(
    val peer: UUID,
    val fingerprint: String,
    val previous: PeerTrust?,
    val store: PeerTrustStore,
    val contactsProtocol: Boolean = false,
    val wifiHandoffProtocol: Boolean = false,
    val deletionProtocol: Boolean = false,
    val attachmentProtocol: Boolean = false,
    val relayProtocol: Boolean = false,
) {
    val trusted get() = previous?.let { !it.revoked && it.keyVersion == 1 && it.fingerprint == fingerprint } == true
    val keyConflict get() = previous?.let { !it.revoked && !trusted } == true
}
