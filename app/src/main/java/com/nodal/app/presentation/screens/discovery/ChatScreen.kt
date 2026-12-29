package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.communication.CommunicationRuntime

import androidx.activity.compose.BackHandler
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.platform.LocalContext
 import com.nodal.app.domain.messaging.SendTime
import kotlinx.coroutines.delay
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.nodal.app.data.communication.ChatTarget
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.domain.connection.SessionAuthentication
import com.nodal.app.domain.messaging.MessageEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@Composable
internal fun ChatScreen(vm: CommunicationRuntime, conversation: Conversation, back: () -> Unit, details: () -> Unit) {
    BackHandler(onBack = back)
    val connection by vm.connection.state.collectAsStateWithLifecycle()
    val online = connection.messagingSession != null && connection.peer?.deviceId.toString() == conversation.peer
    val contacts by vm.contacts.collectAsStateWithLifecycle()
    val routing by vm.relay.routing.collectAsStateWithLifecycle()
    val contact = contacts[UUID.fromString(conversation.peer)]
    var limit by rememberSaveable(conversation.peer) { mutableIntStateOf(50) }
    val rows by remember(conversation.owner, conversation.peer, limit) {
        vm.messages.history(conversation.owner, conversation.peer, limit)
    }.collectAsStateWithLifecycle(emptyList())
    val attachmentRows by remember(conversation.owner, conversation.peer) {
        vm.messages.attachments(conversation.owner, conversation.peer)
    }.collectAsStateWithLifecycle(emptyList())
    val attachmentByKey = remember(attachmentRows) { attachmentRows.associateBy { it.sender to it.id } }
    val attachmentError by vm.attachments.error.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    LaunchedEffect(rows.firstOrNull()?.seq) { if (rows.isNotEmpty()) list.scrollToItem(0) }
    var draft by rememberSaveable(conversation.peer) { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val deliveryError by vm.delivery.error.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val boot = remember(context) {
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
    }
    fun sendTime() = SendTime(System.currentTimeMillis(), SystemClock.elapsedRealtime(), boot)
    var menu by rememberSaveable(conversation.peer) { mutableStateOf<String?>(null) }
    var confirm by rememberSaveable(conversation.peer) { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_500)
            notice = null
        }
    }
    var now by remember { mutableStateOf(sendTime()) }
    LaunchedEffect(menu) {
        while (menu != null) {
            now = sendTime()
            delay(250)
        }
    }
    val trustedPin = contact?.takeUnless { it.revoked }?.fingerprint
    fun delete(sender: String, id: String, everyone: Boolean) {
        scope.launch {
            try {
                val ok = if (everyone) vm.delivery.deleteForEveryone(conversation.owner, conversation.peer, id, ::sendTime)
                else vm.delivery.deleteForMe(conversation.owner, conversation.peer, sender, id)
                if (ok && attachmentByKey[sender to id] != null) vm.attachments.deleted(sender, id)
                error = if (ok) null else "This message can no longer be deleted with that action."
                if (ok && !everyone) notice = "Message deleted for you."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Could not delete the message."
            }
        }
    }
    confirm?.let { id ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Delete for Everyone?") },
            text = { Text("The recipient may already have seen or copied the message. Delivery of the deletion request can take time.") },
            confirmButton = { TextButton(onClick = { confirm = null; delete(conversation.owner, id, true) }) { Text("Delete for Everyone") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var visible by remember(conversation.owner, conversation.peer) { mutableStateOf(false) }
    DisposableEffect(lifecycle, vm, conversation.owner, conversation.peer) {
        val token = Any()
        val target = ChatTarget(UUID.fromString(conversation.owner), UUID.fromString(conversation.peer))
        fun updateVisibility(active: Boolean) {
            visible = active
            if (active) vm.notifications.chatVisible(token, target) else vm.notifications.chatHidden(token)
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) updateVisibility(true)
            if (event == Lifecycle.Event.ON_PAUSE) updateVisibility(false)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            updateVisibility(false)
        }
    }
    LaunchedEffect(visible, rows.firstOrNull()?.seq) {
        if (!visible) return@LaunchedEffect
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
        if (online && connection.authentication == SessionAuthentication.AUTHENTICATED) {
            Text("Authenticated TLS connection", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true) {
            items(rows, key = { it.seq }) { row ->
                val outgoing = row.sender == conversation.owner
                val attachment = attachmentByKey[row.sender to row.id]
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
                    Box {
                        val key = "${row.sender}:${row.id}"
                        val openActions = { now = sendTime(); menu = key }
                        Surface(shape = MaterialTheme.shapes.medium,
                            color = if (outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.combinedClickable(onClick = openActions,
                                onLongClickLabel = "Message actions", onLongClick = openActions)) {
                            Text(if (row.deletion != null) "Message deleted" else if (attachment != null) "Attachment" else row.body, Modifier.padding(10.dp))
                        }
                        MessageActionsMenu(
                            expanded = menu == key,
                            allowRemote = row.canDeleteForEveryone(now, trustedPin),
                            dismiss = { menu = null },
                            deleteLocally = { menu = null; delete(row.sender, row.id, false) },
                            deleteRemotely = { menu = null; confirm = row.id },
                        )
                    }
                    if (attachment != null && row.deletion == null) {
                        AttachmentMessage(vm, attachment, contact?.name ?: conversation.name, trustedPin != null) { error = it }
                    }
                    Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.stored)),
                        style = MaterialTheme.typography.labelSmall)
                    if (outgoing && (attachment == null || row.deletion != null)) Text(when (row.deletion) {
                        "CONFIRMED" -> "Deletion confirmed"
                        "CANCELED" -> "Canceled before sending"
                        "UNCONFIRMED", "REJECTED" -> "Unable to confirm deletion"
                        "PENDING" -> if (contact?.revoked == true || contact?.fingerprint != row.peerPin ||
                            (online && !connection.deletionSupported)) "Unable to confirm deletion" else "Deletion pending"
                        else -> when (row.status) {
                            "DELIVERED" -> "Delivered"
                            "SENDING" -> if (routing == row.id) "Routing" else "Sending"
                            "SENT" -> "Sent"
                            "RETRY_REQUIRED" -> "Retry required"
                            else -> "Queued"
                        }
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
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        (error ?: attachmentError ?: deliveryError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (attachmentRows.any { !it.archived && it.size > com.nodal.app.domain.messaging.AttachmentPolicy.BLE_LIMIT &&
                it.state !in setOf("DELIVERED", "REJECTED", "CANCELLED") }) AttachmentWifiPermissions(vm)
        val wifi by vm.wifiState.collectAsStateWithLifecycle()
        if (attachmentRows.any { it.size > com.nodal.app.domain.messaging.AttachmentPolicy.BLE_LIMIT &&
                it.state in setOf("ACCEPTED", "TRANSFERRING", "RETRY") } &&
            wifi.status != "Wi-Fi Direct is idle") Text(wifi.status, style = MaterialTheme.typography.bodySmall)
        val bytes = draft.encodeToByteArray().size
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AttachmentPicker(vm, conversation, trustedPin != null && (!online || connection.attachmentSupported), ::sendTime)
            OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), enabled = !saving,
                label = { Text("Message") }, maxLines = 4, isError = bytes > MessageEnvelope.MAX_TEXT,
                supportingText = { Text("$bytes / ${MessageEnvelope.MAX_TEXT} UTF-8 bytes") })
            Button(onClick = {
                if (!saving && trustedPin != null && MessageEnvelope.valid(draft)) {
                    saving = true
                    val body = draft
                    val time = sendTime()
                    scope.launch {
                        try { vm.messages.enqueue(conversation.owner, conversation.peer, body, time, trustedPin); draft = ""; error = null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = "Could not save message. Try again." }
                        finally { saving = false }
                    }
                }
            }, enabled = !saving && trustedPin != null && MessageEnvelope.valid(draft)) { Text("Send") }
        }
    }
}

@Composable
internal fun MessageActionsMenu(
    expanded: Boolean,
    allowRemote: Boolean,
    dismiss: () -> Unit,
    deleteLocally: () -> Unit,
    deleteRemotely: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = dismiss) {
        DropdownMenuItem(text = { Text("Delete for Me") }, onClick = deleteLocally)
        if (allowRemote) DropdownMenuItem(text = { Text("Delete for Everyone") }, onClick = deleteRemotely)
    }
}
