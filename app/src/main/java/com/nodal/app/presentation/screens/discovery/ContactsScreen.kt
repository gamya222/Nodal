package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.communication.CommunicationRuntime

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.data.messaging.ConversationSummary
import com.nodal.app.domain.model.shortNodalId
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationsScreen(
    vm: CommunicationRuntime,
    add: () -> Unit,
    profile: () -> Unit,
    settings: () -> Unit,
    open: (UUID) -> Unit,
) {
    val owner = vm.localIdentity?.deviceId?.toString().orEmpty()
    var loadFailed by remember(owner) { mutableStateOf(false) }
    val rows by remember(vm, owner) {
        vm.messages.summaries(owner).catch { loadFailed = true; emit(emptyList()) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val trustError by vm.contactError.collectAsStateWithLifecycle()
    val connection by vm.connection.state.collectAsStateWithLifecycle()
    val collisions = remember(rows) {
        rows.groupingBy { it.conversation.peer.shortNodalId() }.eachCount().filterValues { it > 1 }.keys
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Nodal") }, actions = {
            TextButton(onClick = profile) { Text("Profile") }
            TextButton(onClick = settings) { Text("Settings") }
        })
    }, floatingActionButton = { ExtendedFloatingActionButton(onClick = add) { Text("Add Contact") } }) { insets ->
        LazyColumn(Modifier.fillMaxSize().padding(insets), contentPadding = PaddingValues(bottom = 84.dp)) {
            if (trustError != null) item { Text(trustError.orEmpty(), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
            if (loadFailed) item { Text("Could not load conversations.", Modifier.padding(16.dp)) }
            if (!loadFailed && rows.isEmpty()) item {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("No conversations yet", style = MaterialTheme.typography.titleLarge)
                    Text("Add a nearby contact to start an offline conversation.")
                }
            }
            items(rows, key = { it.conversation.peer }) { row ->
                val peer = UUID.fromString(row.conversation.peer)
                val trust = contacts[peer]
                val shortId = row.conversation.peer.shortNodalId()
                val available = when {
                    connection.peer?.deviceId == peer && connection.messagingSession != null -> "Online"
                    vm.connectingContact == peer -> "Connecting"
                    else -> "Offline"
                }
                ConversationRow(row, trust?.name ?: row.conversation.name,
                    if (shortId in collisions) peer.toString() else shortId,
                    if (trust?.revoked == true) "$available · Removed" else available) { open(peer) }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun ConversationRow(row: ConversationSummary, name: String, id: String, status: String, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            row.lastMessageAt?.let { Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)), style = MaterialTheme.typography.labelSmall) }
        }
        row.preview?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        val indicators = listOfNotNull(status, "${row.unread} unread".takeIf { row.unread > 0 },
            "Retry required".takeIf { row.failed }, "Pending".takeIf { row.pending })
        Text(indicators.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
        Text("Nodal ID $id", style = MaterialTheme.typography.labelSmall)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContactDetails(
    vm: CommunicationRuntime,
    conversation: Conversation,
    back: () -> Unit,
    chat: () -> Unit,
) {
    val peer = remember(conversation.peer) { UUID.fromString(conversation.peer) }
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val connection by vm.connection.state.collectAsStateWithLifecycle()
    val trust = contacts[peer]
    var confirming by rememberSaveable { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Scaffold(topBar = { TopAppBar(title = { Text("Contact details") }, navigationIcon = {
        TextButton(onClick = back) { Text("Back") }
    }) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(trust?.name ?: conversation.name, style = MaterialTheme.typography.headlineSmall)
            Text("Nodal ID ${conversation.peer.shortNodalId()}")
            Text(when (trust?.revoked) { false -> "Trusted on this device"; true -> "Trust revoked"; null -> "Trust not established" })
            Text(when {
                connection.peer?.deviceId == peer && connection.messagingSession != null -> "Online over ${connection.transport?.label.orEmpty()}"
                vm.connectingContact == peer -> "Connecting"
                else -> "Offline"
            })
            Button(onClick = chat) { Text("Open Chat") }
            if (trust?.revoked == false) OutlinedButton(onClick = { confirming = true }, enabled = !removing) {
                Text(if (removing) "Removing…" else "Remove Contact")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Remove contact?") },
        text = { Text("Chat history stays on this device. Queued messages need fresh approval before delivery. An offline contact may not learn about removal immediately.") },
        confirmButton = { TextButton(onClick = {
            confirming = false
            removing = true
            error = null
            vm.removeContact(peer) { result ->
                removing = false
                if (!result) error = "Could not remove the contact. Try again."
            }
        }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
    )
}
