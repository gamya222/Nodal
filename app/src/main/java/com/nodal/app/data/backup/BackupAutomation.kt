package com.nodal.app.data.backup

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class BackupSettings(
    val configured: Boolean, val enabled: Boolean, val folder: Uri?,
    val days: Int, val lastSuccess: Long, val status: String?,
)

internal interface BackupScheduling {
    fun schedule(days: Int): Boolean
    fun cancel()
    fun hasFolderGrant(uri: Uri): Boolean
}

@Singleton
internal class BackupAutomation(
    context: Context,
    private val repository: NodalBackupRepository,
    private val prefs: SharedPreferences,
    private val scheduling: BackupScheduling,
    private val alias: String,
) {
    @Inject constructor(@ApplicationContext context: Context, repository: NodalBackupRepository) : this(
        context, repository, context.getSharedPreferences("nodal_backup", Context.MODE_PRIVATE),
        AndroidBackupScheduling(context), "nodal-backup-wrapping-v1",
    )

    private val resolver = context.contentResolver
    private val operations = Mutex()
    private val mutableSettings = MutableStateFlow(readSettings())
    val settings = mutableSettings.asStateFlow()

    suspend fun configure(password: CharArray) = update {
        require(password.size in 12..1024)
        pause("Automatic backups paused.")
        persist { remove("credential") }
        BackupContainer.credential(password).use {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey(create = true))
            val plain = it.salt + it.key
            val wrapped = try { cipher.iv + cipher.doFinal(plain) } finally { plain.fill(0) }
            persist {
                putString("credential", Base64.encodeToString(wrapped, Base64.NO_WRAP))
                putString("status", "Backup password configured.")
            }
        }
    }

    suspend fun folder(uri: Uri) = update {
        require(DocumentsContract.isTreeUri(uri))
        resolver.takePersistableUriPermission(uri, GRANTS)
        val old = readSettings().folder
        pause("Backup folder selected.")
        persist { putString("folder", uri.toString()) }
        if (old != null && old != uri) runCatching { resolver.releasePersistableUriPermission(old, GRANTS) }
    }

    suspend fun frequency(days: Int) = update {
        require(days in FREQUENCIES)
        val enabled = readSettings().enabled
        persist { putInt("days", days) }
        if (enabled) schedule(days)
    }

    suspend fun enable() = update {
        val state = readSettings()
        requireFolder(state.folder)
        loadCredential().close()
        val installation = repository.installation()
        schedule(state.days)
        persist {
            putBoolean("enabled", true).putString("installation", installation)
                .putString("status", "Automatic backups scheduled.")
        }
    }

    suspend fun disable() {
        scheduling.cancel()
        update {
            persist {
                putBoolean("enabled", false).remove("credential")
                    .putString("status", "Automatic backups disabled. Configure a password to back up again.")
            }
            keyStore().deleteEntry(alias)
        }
        scheduling.cancel()
    }

    suspend fun manual(destination: Uri) = update {
        loadCredential().use { repository.export(destination, it) }
        success("Backup saved.")
    }

    suspend fun runScheduled() = update {
        val state = readSettings()
        if (!state.enabled || repository.recoveryPending()) return@update
        val folder = try {
            requireFolder(state.folder)
        } catch (_: SecurityException) {
            pause("Folder access lost. Choose a backup folder again.")
            return@update
        }
        val installation = prefs.getString("installation", null)
        if (installation == null || installation != repository.installation()) {
            pause("Profile restored or changed. Enable automatic backups for this installation.")
            return@update
        }
        val credential = try {
            loadCredential()
        } catch (_: Exception) {
            pause("Backup key unavailable. Configure your password again.")
            return@update
        }
        credential.use {
            var partial: Uri? = null
            try {
                val prefix = prefs.getString("prefix", null) ?: ("Nodal-" + UUID.randomUUID() + "-").also { value ->
                    persist { putString("prefix", value) }
                }
                if (!prune(folder, prefix, completed = null)) {
                    pause("Could not remove an interrupted backup. Check the selected folder.")
                    return@use
                }
                val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
                val name = prefix + System.currentTimeMillis() + "-" + UUID.randomUUID()
                val staged = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", "$name.partial")
                    ?: throw IOException("Document creation failed")
                partial = staged
                repository.export(staged, it, installation)
                currentCoroutineContext().ensureActive()
                val completed = DocumentsContract.renameDocument(resolver, staged, "$name.nodalbackup")
                    ?: throw IOException("Document finalization failed")
                partial = null
                success("Automatic backup saved.")
                if (!prune(folder, prefix, completed)) {
                    pause("Backup saved. Automatic backups paused because older backups could not be removed.")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: BackupInstallationChanged) {
                pause("Profile restored or changed. Enable automatic backups for this installation.")
            } catch (_: SecurityException) {
                pause("Folder access lost. Choose a backup folder again.")
            } catch (_: Exception) {
                persist { putString("status", "Automatic backup failed. Check folder access, provider support, and free space.") }
            } finally {
                partial?.let { file -> runCatching { DocumentsContract.deleteDocument(resolver, file) } }
            }
        }
    }

    private fun requireFolder(uri: Uri?): Uri {
        if (uri == null || !scheduling.hasFolderGrant(uri)) {
            throw SecurityException("Choose a writable backup folder.")
        }
        return uri
    }

    private fun prune(folder: Uri, prefix: String, completed: Uri?): Boolean = runCatching {
        var ok = true
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val cursor = resolver.query(children, columns, null, null, null) ?: return@runCatching false
        cursor.use {
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (!name.startsWith(prefix) || !(name.endsWith(".partial") ||
                        (completed != null && name.endsWith(".nodalbackup")))) continue
                val old = DocumentsContract.buildDocumentUriUsingTree(folder, it.getString(0))
                if (completed == null || DocumentsContract.getDocumentId(old) != DocumentsContract.getDocumentId(completed)) {
                    ok = runCatching { DocumentsContract.deleteDocument(resolver, old) }.getOrDefault(false) && ok
                }
            }
        }
        ok
    }.getOrDefault(false)

    private fun schedule(days: Int) {
        if (!scheduling.schedule(days)) {
            pause("Android could not schedule automatic backups.")
            throw IOException("Scheduling failed")
        }
    }

    private fun pause(message: String) {
        persist { putBoolean("enabled", false).putString("status", message) }
        scheduling.cancel()
    }

    private fun loadCredential(): BackupContainer.Credential {
        val encoded = prefs.getString("credential", null) ?: error("Configure a backup password first.")
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        require(blob.size == 76)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(create = false), GCMParameterSpec(128, blob, 0, 12))
        val plain = cipher.doFinal(blob, 12, blob.size - 12)
        return try {
            BackupContainer.Credential(plain.copyOfRange(0, 16), plain.copyOfRange(16, 48))
        } finally {
            plain.fill(0)
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun wrappingKey(create: Boolean): SecretKey {
        val existing = keyStore().getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        check(create) { "Backup key unavailable." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun success(status: String) = persist {
        putLong("lastSuccess", System.currentTimeMillis()).putString("status", status)
    }

    private fun persist(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        check(prefs.edit().apply(edit).commit()) { "Could not save backup settings." }
        mutableSettings.value = readSettings()
    }

    private fun readSettings() = BackupSettings(
        prefs.contains("credential"), prefs.getBoolean("enabled", false),
        prefs.getString("folder", null)?.let(Uri::parse), prefs.getInt("days", 1),
        prefs.getLong("lastSuccess", 0L), prefs.getString("status", null),
    )

    private suspend fun <T> update(action: suspend () -> T): T =
        withContext(Dispatchers.IO) { operations.withLock { action() } }

    companion object {
        val FREQUENCIES = listOf(1, 3, 7)
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

private class AndroidBackupScheduling(private val context: Context) : BackupScheduling {
    private val scheduler = context.getSystemService(JobScheduler::class.java)

    override fun schedule(days: Int): Boolean {
        val info = JobInfo.Builder(JOB, ComponentName(context, BackupJob::class.java))
            .setPersisted(true).setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true)
            .setPeriodic(TimeUnit.DAYS.toMillis(days.toLong())).build()
        return scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
    }

    override fun cancel() = scheduler.cancel(JOB)

    override fun hasFolderGrant(uri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }

    private companion object {
        const val JOB = 901
    }
}
