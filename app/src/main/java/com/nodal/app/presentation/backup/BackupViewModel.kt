package com.nodal.app.presentation.backup

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nodal.app.data.backup.BackupAutomation
import com.nodal.app.data.backup.BackupSnapshot
import com.nodal.app.data.backup.NodalBackupRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.crypto.AEADBadTagException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class BackupUi(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val notice: String? = null,
    val source: Uri? = null,
    val confirmRestore: Boolean = false,
    val configure: Boolean = false,
    val foregroundGeneration: Int = 0,
)

@HiltViewModel
internal class BackupViewModel @Inject constructor(
    private val repository: NodalBackupRepository,
    private val automation: BackupAutomation,
) : ViewModel() {
    private val mutable = MutableStateFlow(BackupUi())
    val state = mutable.asStateFlow()
    val settings = automation.settings
    private var staged: BackupSnapshot? = null

    init { recover() }

    fun recover() = run("Local storage is unavailable. Retry to finish opening Nodal.") {
        repository.recover()
        mutable.update { it.copy(ready = true) }
    }

    fun showConfigure(show: Boolean) = mutable.update { it.copy(configure = show, notice = null) }
    fun configure(password: CharArray) = run("Could not configure the backup password.", password) {
        automation.configure(password)
        showConfigure(false)
    }
    fun folder(uri: Uri) = run("Could not retain access to that folder.") { automation.folder(uri) }
    fun frequency(days: Int) = run("Could not change the backup frequency.") { automation.frequency(days) }
    fun enable() = run("Check folder access and configure a backup password before enabling.") { automation.enable() }
    fun disable() = run("Could not remove the retained backup key.") { automation.disable() }
    fun backup(uri: Uri) = run("Backup failed. Check the password setup, folder access, free space, and backup size.") {
        automation.manual(uri)
    }
    fun selectSource(uri: Uri?) {
        staged = null
        mutable.update { it.copy(source = uri, confirmRestore = false, notice = null) }
    }

    fun unlock(password: CharArray) = run("Could not read this backup. Check the file format and size.", password) {
        staged = repository.read(checkNotNull(state.value.source), password)
        mutable.update { it.copy(source = null, confirmRestore = true) }
    }

    fun restore(replaceConfirmed: Boolean, stopCommunication: suspend () -> Unit) =
        run("Restore could not complete. Check local storage and try again.") {
            val snapshot = checkNotNull(staged)
            staged = null
            mutable.update { it.copy(confirmRestore = false) }
            stopCommunication()
            try {
                repository.restore(snapshot, replaceConfirmed)
                mutable.update { it.copy(notice = "Restored. Contacts require renewed verification.") }
            } catch (error: Exception) {
                val pending = try { repository.recoveryPending() } catch (_: Exception) { true }
                if (pending) mutable.update { it.copy(ready = false) }
                throw error
            } finally {
                mutable.update { it.copy(foregroundGeneration = it.foregroundGeneration + 1) }
            }
        }

    private fun run(failure: String, secret: CharArray? = null, action: suspend () -> Unit) {
        if (state.value.busy) {
            secret?.fill(0.toChar())
            return
        }
        mutable.update { it.copy(busy = true, notice = null) }
        viewModelScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: AEADBadTagException) {
                mutable.update { it.copy(notice = "Incorrect password or damaged backup.") }
            } catch (_: Exception) {
                mutable.update { it.copy(notice = failure) }
            } finally {
                secret?.fill(0.toChar())
                mutable.update { it.copy(busy = false) }
            }
        }
    }
}
