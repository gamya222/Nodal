package com.nodal.app.presentation.backup

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.data.backup.BackupAutomation
import java.text.DateFormat
import java.util.Date

@Composable
internal fun BackupScreen(vm: BackupViewModel, hasProfile: Boolean, close: () -> Unit, stop: suspend () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val config by vm.settings.collectAsStateWithLifecycle()
    var backupAfterConfigure by rememberSaveable { mutableStateOf(false) }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        it?.let(vm::backup)
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(vm::selectSource)
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        it?.let(vm::folder)
    }

    LaunchedEffect(config.configured, state.configure, state.busy) {
        if (backupAfterConfigure && config.configured && !state.configure && !state.busy) {
            backupAfterConfigure = false
            saveFile.launch("Nodal.nodalbackup")
        }
    }
    BackHandler { if (!state.busy) close() }
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = close, enabled = !state.busy) { Text("Back") }
            Text("Backup & Restore", style = MaterialTheme.typography.headlineMedium)
            if (state.busy) CircularProgressIndicator()
            state.notice?.let { Text(it) }
            if (hasProfile) {
                Button(enabled = !state.busy, onClick = {
                    if (config.configured) saveFile.launch("Nodal.nodalbackup") else {
                        backupAfterConfigure = true
                        vm.showConfigure(true)
                    }
                }) { Text("Backup Now") }
                TextButton(onClick = { vm.showConfigure(true) }, enabled = !state.busy) {
                    Text(if (config.configured) "Change Backup Password" else "Configure Backup Password")
                }
                Text("Automatic backups", style = MaterialTheme.typography.titleMedium)
                Text("Android may delay scheduled backups.")
                Text(if (config.folder == null) "No backup folder selected" else "Backup folder selected")
                TextButton(onClick = { folder.launch(config.folder) }, enabled = !state.busy) { Text("Choose Backup Folder") }
                Text("Backup frequency")
                for (days in BackupAutomation.FREQUENCIES) {
                    TextButton(onClick = { vm.frequency(days) }, enabled = !state.busy && days != config.days) {
                        Text(if (days == 1) "Daily" else "Every $days days")
                    }
                }
                Button(enabled = !state.busy && (config.enabled || (config.configured && config.folder != null)),
                    onClick = { if (config.enabled) vm.disable() else vm.enable() }) {
                    Text(if (config.enabled) "Disable Automatic Backups" else "Enable Automatic Backups")
                }
                val last = config.lastSuccess.takeIf { it > 0 }
                    ?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "Never"
                Text("Last successful backup: $last")
                config.status?.let { Text(it) }
            }
            Button(enabled = !state.busy, onClick = { openFile.launch(arrayOf("*/*")) }) {
                Text(if (hasProfile) "Restore Backup" else "Restore Identity & Chats")
            }
            Text("Use a .nodalbackup file. Nodal cannot recover a forgotten backup password.")
            Text("Backups keep attachment names, sizes, integrity hashes and delivery history. Attachment files are excluded. Save important files outside Nodal before restoring a backup.")
        }
    }
    if (state.configure) {
        PasswordDialog(true, state, {
            backupAfterConfigure = false
            vm.showConfigure(false)
        }, vm::configure)
    }
    if (state.source != null) {
        PasswordDialog(false, state, { vm.selectSource(null) }, vm::unlock)
    }
    if (state.confirmRestore) {
        AlertDialog(
            onDismissRequest = { vm.selectSource(null) },
            title = { Text(if (hasProfile) "Replace local data?" else "Restore this backup?") },
            text = { Text(if (hasProfile)
                "This replaces your current profile, contacts, and chat history. Attachment files are excluded. Save any files you need before restoring. Contacts will need fresh approval."
                else "Your Nodal ID and chats will be restored. Attachment files are excluded. Contacts will need fresh approval.") },
            confirmButton = { TextButton(onClick = { vm.restore(hasProfile, stop) }) {
                Text(if (hasProfile) "Replace and restore" else "Restore")
            } },
            dismissButton = { TextButton(onClick = { vm.selectSource(null) }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PasswordDialog(configure: Boolean, state: BackupUi, dismiss: () -> Unit, submit: (CharArray) -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val transformation = if (visible) VisualTransformation.None else PasswordVisualTransformation()
    AlertDialog(
        onDismissRequest = { if (!state.busy) dismiss() },
        title = { Text(if (configure) "Backup password" else "Unlock backup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (configure) Text("Use at least 12 characters. A Keystore-protected backup key is retained on this phone.")
                OutlinedTextField(password, { if (it.length <= 1024) password = it }, label = { Text("Password") },
                    enabled = !state.busy, singleLine = true, visualTransformation = transformation,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                if (configure) OutlinedTextField(confirmation, { if (it.length <= 1024) confirmation = it },
                    label = { Text("Confirm password") }, enabled = !state.busy, singleLine = true,
                    visualTransformation = transformation, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide password" else "Show password") }
                state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.busy) CircularProgressIndicator()
            }
        },
        confirmButton = {
            TextButton(enabled = !state.busy && password.isNotEmpty() &&
                (!configure || (password.length >= 12 && password == confirmation)), onClick = {
                val chars = password.toCharArray()
                password = ""
                confirmation = ""
                submit(chars)
            }) { Text(if (configure) "Configure" else "Unlock") }
        },
        dismissButton = { TextButton(onClick = dismiss, enabled = !state.busy) { Text("Cancel") } },
    )
}
