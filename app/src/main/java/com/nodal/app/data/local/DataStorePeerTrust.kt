package com.nodal.app.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.nodal.app.domain.connection.PeerTrust
import com.nodal.app.domain.connection.PeerTrustStore
import com.nodal.app.domain.messaging.RelayCard
import java.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.peerTrust by preferencesDataStore("nodal_peer_trust")

@Singleton
internal class DataStorePeerTrust(private val store: DataStore<Preferences>) : PeerTrustStore {
    @Inject constructor(@ApplicationContext context: Context) : this(context.peerTrust)

    override fun observe(peer: UUID) = store.data.map { record(it, peer) }
    fun observeContacts() = store.data.map(::contacts)
    private fun contacts(preferences: Preferences): Map<UUID, PeerTrust> = preferences.asMap().keys.asSequence()
        .filter { it.name.endsWith(".revision") }
        .mapNotNull { runCatching { UUID.fromString(it.name.removeSuffix(".revision")) }.getOrNull() }
        .mapNotNull { record(preferences, it) }.associateBy { it.id }

    internal suspend fun <T : Any> withBackupContacts(block: suspend (List<PeerTrust>) -> T): T {
        var result: T? = null
        store.updateData { current ->
            result = block(contacts(current).values.toList())
            current
        }
        return checkNotNull(result)
    }

    internal suspend fun restoreContacts(records: List<PeerTrust>, requireApproval: Boolean) {
        store.edit { preferences ->
            preferences.clear()
            for (record in records) {
                val peer = record.id
                preferences[stringPreferencesKey("$peer.key")] = record.fingerprint
                preferences[stringPreferencesKey("$peer.name")] = record.name
                preferences[booleanPreferencesKey("$peer.revoked")] = requireApproval || record.revoked
                preferences[longPreferencesKey("$peer.created")] = record.created
                preferences[longPreferencesKey("$peer.updated")] = record.updated
                preferences[intPreferencesKey("$peer.version")] = record.keyVersion
                preferences[stringPreferencesKey("$peer.revision")] = record.revision
            }
        }
    }
    override suspend fun read(peer: UUID) = observe(peer).first()

    suspend fun relayCard(peer: UUID, pin: String): RelayCard? {
        val preferences = store.data.first()
        val contact = record(preferences, peer) ?: return null
        if (contact.revoked || contact.keyVersion != 1 || contact.fingerprint != pin) return null
        val raw = preferences[stringPreferencesKey("$peer.relayCard")] ?: return null
        return withContext(Dispatchers.Default) {
            runCatching { RelayCard.decode(Base64.getDecoder().decode(raw)) }.getOrNull()?.takeIf { it.pin == pin }
        }
    }

    suspend fun saveRelayCard(peer: UUID, pin: String, card: RelayCard) {
        store.edit {
            val current = record(it, peer) ?: return@edit
            if (!current.revoked && current.keyVersion == 1 && current.fingerprint == pin && card.pin == pin)
                it[stringPreferencesKey("$peer.relayCard")] = Base64.getEncoder().encodeToString(card.encode())
        }
    }

    override suspend fun approve(peer: UUID, fingerprint: String, name: String, previous: PeerTrust?): Boolean {
        var saved = false
        store.edit { preferences ->
            val now = System.currentTimeMillis()
            val current = record(preferences, peer)
            if (current?.revision != previous?.revision ||
                (current != null && !current.revoked && (current.fingerprint != fingerprint || current.keyVersion != 1))) return@edit
            if (current != null && !current.revoked && current.name == name) {
                saved = true
                return@edit
            }
            if (current?.fingerprint != fingerprint || current.revoked) preferences.remove(stringPreferencesKey("$peer.relayCard"))
            preferences[stringPreferencesKey("$peer.key")] = fingerprint
            preferences[stringPreferencesKey("$peer.name")] = name
            preferences[booleanPreferencesKey("$peer.revoked")] = false
            preferences[longPreferencesKey("$peer.created")] = current?.created?.takeIf { it > 0 } ?: now
            preferences[longPreferencesKey("$peer.updated")] = now
            preferences[intPreferencesKey("$peer.version")] = 1
            preferences[stringPreferencesKey("$peer.revision")] = UUID.randomUUID().toString()
            saved = true
        }
        return saved
    }

    override suspend fun revoke(peer: UUID) {
        store.edit {
            markRevoked(it, peer)
        }
    }

    override suspend fun updateProfile(peer: UUID, revision: String, name: String): Boolean =
        editBinding(peer, revision) {
            val key = stringPreferencesKey("$peer.name")
            if (it[key] != name) {
                it[key] = name
                it[longPreferencesKey("$peer.updated")] = System.currentTimeMillis()
            }
        }

    override suspend fun revokeCurrent(peer: UUID, revision: String): Boolean =
        editBinding(peer, revision) { markRevoked(it, peer) }

    private suspend fun editBinding(peer: UUID, revision: String,
        change: (androidx.datastore.preferences.core.MutablePreferences) -> Unit): Boolean {
        var changed = false
        store.edit { preferences ->
            val current = record(preferences, peer) ?: return@edit
            if (current.revoked || current.revision != revision) return@edit
            change(preferences)
            changed = true
        }
        return changed
    }

    private fun markRevoked(preferences: androidx.datastore.preferences.core.MutablePreferences, peer: UUID) {
        preferences.remove(stringPreferencesKey("$peer.relayCard"))
        preferences[booleanPreferencesKey("$peer.revoked")] = true
        preferences[longPreferencesKey("$peer.updated")] = System.currentTimeMillis()
        preferences[stringPreferencesKey("$peer.revision")] = UUID.randomUUID().toString()
    }

    private fun record(p: Preferences, peer: UUID): PeerTrust? {
        val revision = p[stringPreferencesKey("$peer.revision")] ?: return null
        return PeerTrust(
            peer, p[stringPreferencesKey("$peer.key")].orEmpty(), p[stringPreferencesKey("$peer.name")].orEmpty(),
            p[booleanPreferencesKey("$peer.revoked")] ?: true, p[longPreferencesKey("$peer.created")] ?: 0,
            p[longPreferencesKey("$peer.updated")] ?: 0, revision, p[intPreferencesKey("$peer.version")] ?: 0,
        )
    }
}
