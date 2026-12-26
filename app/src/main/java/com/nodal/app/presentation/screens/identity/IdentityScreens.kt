package com.nodal.app.presentation.screens.identity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.presentation.identity.IdentityViewModel
import com.nodal.app.domain.model.shortNodalId

@Composable
fun IdentityRoute(onBack: () -> Unit, viewModel: IdentityViewModel = hiltViewModel(), restore: (() -> Unit)? = null) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val identity = state.identity
    when {
        state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        identity == null -> ProfileForm("Welcome to Nodal", "Choose a local display name. Nodal works without internet.",
            "Create New Profile", "", state.saving, state.error, restore = restore, save = viewModel::save)
        else -> Home(identity.username, identity.deviceId.toString().shortNodalId(),
            state.saving, state.error, state.saveVersion, viewModel::save, onBack)
    }
}

@Composable
private fun Home(name: String, shortId: String, saving: Boolean, error: String?, saveVersion: Long, save: (String) -> Unit, onBack: () -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var editVersion by rememberSaveable { mutableLongStateOf(saveVersion) }
    LaunchedEffect(saveVersion) { if (editing && saveVersion > editVersion) editing = false }
    if (editing) {
        ProfileForm("Edit profile", "Your device identity stays unchanged.", "Save", name, saving, error) {
            save(it)
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            TextButton(onClick = onBack) { Text("Back") }
            Text("Profile", style = MaterialTheme.typography.displaySmall)
            Text(name, style = MaterialTheme.typography.headlineSmall)
            Text("Nodal ID: $shortId")
            Button(onClick = { editVersion = saveVersion; editing = true }) { Text("Edit profile") }
        }
    }
}

@Composable
private fun ProfileForm(title: String, description: String, action: String, initialName: String,
    saving: Boolean, error: String?, restore: (() -> Unit)? = null, save: (String) -> Unit) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(description, modifier = Modifier.padding(vertical = 16.dp))
        OutlinedTextField(name, { name = it }, label = { Text("Username") }, singleLine = true)
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        Button(onClick = { save(name) }, enabled = !saving, modifier = Modifier.padding(top = 16.dp)) {
            Text(if (saving) "Saving…" else action)
        }
        restore?.let { TextButton(onClick = it, enabled = !saving) { Text("Restore Identity & Chats") } }
    }
}
