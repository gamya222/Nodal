package com.nodal.app.presentation.screens.discovery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.domain.messaging.MessageEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@Composable
internal fun ChatScreen(vm: NearbyDevicesViewModel, conversation: Conversation, back: () -> Unit, details: () -> Unit) {
    BackHandler(onBack = back)
    val connection by vm.connection.state.collectAsStateWithLifecycle()
    val online = connection.messagingSession != null && connection.peer?.deviceId.toString() == conversation.peer
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val contact = contacts[UUID.fromString(conversation.peer)]
    var limit by rememberSaveable(conversation.peer) { mutableIntStateOf(50) }
    val rows by remember(conversation.owner, conversation.peer, limit) {
        vm.messages.history(conversation.owner, conversation.peer, limit)
    }.collectAsStateWithLifecycle(emptyList())
    val list = rememberLazyListState()
    LaunchedEffect(rows.firstOrNull()?.seq) { if (rows.isNotEmpty()) list.scrollToItem(0) }
    var draft by rememberSaveable(conversation.peer) { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val deliveryError by vm.delivery.error.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(rows.firstOrNull()?.seq) {
        val through = rows.firstOrNull()?.seq ?: return@LaunchedEffect
        try { vm.messages.markRead(conversation.owner, conversation.peer, through) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "Could not update the read status." }
    }
    // NodalTheme consumes the safe drawing insets, including the keyboard.
    Column(Modifier.fillMaxSize().padding(start = 12.dp, top = 12.dp, end = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("Back") }
            TextButton(onClick = details, modifier = Modifier.weight(1f)) {
                Text(contact?.name ?: conversation.name, style = MaterialTheme.typography.titleLarge)
            }
            if (online) TextButton(onClick = vm.connection::disconnect) { Text("Disconnect") }
        }
        Text(if (online) "Connected over ${connection.transport?.label ?: "approved transport"}" else "Offline · Messages will queue")
        if (!online) {
            vm.transportStatus?.let { Text(it) }
            if (contact?.revoked == true) Text("Contact removed. Approve again to deliver queued messages.")
        }
        Text("Development chat · No end-to-end encryption", style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true) {
            items(rows, key = { it.seq }) { row ->
                val outgoing = row.sender == conversation.owner
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
                    Surface(shape = MaterialTheme.shapes.medium, color = if (outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer) {
                        Text(row.body, Modifier.padding(10.dp))
                    }
                    Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.stored)),
                        style = MaterialTheme.typography.labelSmall)
                    if (outgoing) Text(when (row.status) {
                        "DELIVERED" -> "Delivered"
                        "SENDING" -> "Sending"
                        "SENT" -> "Sent"
                        "RETRY_REQUIRED" -> "Retry required"
                        else -> "Queued"
                    }, style = MaterialTheme.typography.labelMedium)
                    if (row.status == "RETRY_REQUIRED") TextButton(onClick = {
                        scope.launch { try { vm.messages.transition(row.seq, "RETRY_REQUIRED", "QUEUED") }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { error = "Could not queue retry." } }
                    }) { Text("Retry") }
                }
            }
            if (rows.size == limit) item { TextButton(onClick = { limit += 50 }) { Text("Older messages") } }
        }
        (error ?: deliveryError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val bytes = draft.encodeToByteArray().size
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), enabled = !saving,
                label = { Text("Message") }, maxLines = 4, isError = bytes > MessageEnvelope.MAX_TEXT,
                supportingText = { Text("$bytes / ${MessageEnvelope.MAX_TEXT} UTF-8 bytes") })
            Button(onClick = {
                if (!saving && MessageEnvelope.valid(draft)) {
                    saving = true
                    val body = draft
                    scope.launch {
                        try { vm.messages.enqueue(conversation.owner, conversation.peer, body); draft = ""; error = null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "Could not save message. Try again." }
                        finally { saving = false }
                    }
                }
            }, enabled = !saving && MessageEnvelope.valid(draft)) { Text("Send") }
        }
    }
}
