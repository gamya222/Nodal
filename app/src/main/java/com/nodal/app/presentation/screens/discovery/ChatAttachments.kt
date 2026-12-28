package com.nodal.app.presentation.screens.discovery

import com.nodal.app.data.communication.CommunicationRuntime

import android.graphics.Bitmap
import android.net.Uri
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.nodal.app.data.messaging.AttachmentRecord
import com.nodal.app.data.messaging.AttachmentSelection
import com.nodal.app.data.messaging.ImagePreview
import com.nodal.app.domain.connection.TransportKind
import com.nodal.app.data.messaging.Conversation
import com.nodal.app.domain.messaging.AttachmentPolicy
import com.nodal.app.domain.messaging.SendTime
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

@Composable
internal fun AttachmentWifiPermissions(vm: CommunicationRuntime) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checked by remember { mutableIntStateOf(0) }
    val issue = vm.wifiIssue
    val pending = remember(context, checked, issue) {
        vm.wifiRequired.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }
    val requester = rememberRuntimePermissionRequester(vm.history, scope) { checked++; vm.refresh() }
    if (pending.isNotEmpty()) TextButton(enabled = !requester.isRequesting, onClick = { requester.request(pending) }) {
        Text("Allow Wi-Fi Direct for large attachments")
    }
}

private enum class AttachmentAction { OPTIMIZE, SEND_ORIGINAL, SEND_OPTIMIZED }

@Composable
internal fun AttachmentPicker(vm: CommunicationRuntime, conversation: Conversation, enabled: Boolean, time: () -> SendTime) {
    var picker by rememberSaveable { mutableStateOf(false) }
    var chosen by rememberSaveable(conversation.peer) { mutableStateOf<String?>(null) }
    var selection by remember { mutableStateOf<AttachmentSelection?>(null) }
    var original by remember { mutableStateOf<ImagePreview?>(null) }
    var optimized by remember { mutableStateOf<ImagePreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf<AttachmentAction?>(null) }
    val actions = remember(chosen) { Channel<AttachmentAction>(Channel.RENDEZVOUS) }
    val sendTime by rememberUpdatedState(time)
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> chosen = uri?.toString() }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> chosen = uri?.toString() }

    LaunchedEffect(chosen, vm, conversation.owner, conversation.peer) {
        selection = null
        original = null
        optimized = null
        error = null
        working = null
        val uri = chosen?.let(Uri::parse) ?: return@LaunchedEffect
        try {
            val inspected = vm.attachmentFiles.inspect(uri)
            suspend fun review(image: ImagePreview?) {
                original = image
                selection = image?.selection ?: inspected
                for (action in actions) {
                    working = action
                    error = null
                    try {
                        if (action == AttachmentAction.OPTIMIZE) {
                            optimized = vm.attachmentFiles.images.optimize(checkNotNull(image))
                        } else {
                            val selectedImage = if (action == AttachmentAction.SEND_OPTIMIZED) checkNotNull(optimized) else image
                            vm.attachments.send(conversation, selectedImage?.selection ?: inspected, sendTime()) {
                                selectedImage?.file?.inputStream() ?: vm.attachmentFiles.source(uri)
                            }
                            chosen = null
                            return
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalArgumentException) {
                        error = e.message ?: "This attachment is unsupported."
                    } catch (_: Exception) {
                        error = if (action == AttachmentAction.OPTIMIZE) "Could not optimize this image. You can still send the original."
                        else "Could not stage the attachment. Check file access, contact trust, and storage."
                    } finally {
                        working = null
                    }
                }
            }
            if (inspected.mime.startsWith("image/")) {
                vm.attachmentFiles.images.review(inspected, { vm.attachmentFiles.source(uri) }, ::review)
            } else {
                review(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            error = e.message ?: "This file is unsupported."
        } catch (_: Exception) {
            error = "The selected file is unreadable or unsupported."
        }
    }

    TextButton(onClick = { picker = true }, enabled = enabled && chosen == null) { Text("Attach") }
    if (picker) AlertDialog(onDismissRequest = { picker = false }, title = { Text("Select an attachment") },
        text = { Text("Images and supported documents up to 25 MiB.") },
        confirmButton = { TextButton(onClick = { picker = false; photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("Photos") } },
        dismissButton = { TextButton(onClick = { picker = false; document.launch(AttachmentPolicy.types.toTypedArray()) }) { Text("Documents") } })
    val selected = selection
    val result = optimized
    val source = original
    val shown = result ?: source
    val sending = working == AttachmentAction.SEND_ORIGINAL || working == AttachmentAction.SEND_OPTIMIZED
    if (chosen != null) AlertDialog(onDismissRequest = { if (!sending) chosen = null }, title = { Text("Send attachment?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                shown?.let {
                    Image(it.bitmap.asImageBitmap(),
                        contentDescription = if (result == null) "Original image preview" else "Optimized image preview",
                        modifier = Modifier.heightIn(max = 150.dp))
                }
                selected?.let {
                    Text(it.name)
                    if (source != null) Text("Original · ${attachmentSize(checkNotNull(it.size))}")
                    else Text(it.size?.let(::attachmentSize) ?: "Size will be checked when you send")
                    result?.let { image ->
                        Text("Optimized · ${attachmentSize(checkNotNull(image.selection.size))}")
                        if (checkNotNull(image.selection.size) >= checkNotNull(it.size)) {
                            Text("The optimized file is no smaller than the original.")
                        }
                        Text("Send Original · ${transportDescription(it.size)}")
                    }
                    val finalSize = (result?.selection ?: it).size
                    finalSize?.let { size -> Text(transportDescription(size)) }
                }
                if (source?.canOptimize == true && result == null) {
                    Text("Optimization may resize the image and reduce quality.")
                    TextButton(enabled = working == null, onClick = { actions.trySend(AttachmentAction.OPTIMIZE) }) {
                        Text(if (working == AttachmentAction.OPTIMIZE) "Optimizing…" else "Optimize image")
                    }
                }
                if (result != null) TextButton(enabled = enabled && working == null,
                    onClick = { actions.trySend(AttachmentAction.SEND_ORIGINAL) }) { Text("Send Original") }
                if (selected == null && error == null) Text("Reading file details…")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { actions.trySend(if (result == null) AttachmentAction.SEND_ORIGINAL else AttachmentAction.SEND_OPTIMIZED) },
                enabled = enabled && selected != null && working == null,
            ) {
                Text(when {
                    sending -> "Preparing…"
                    result != null -> "Send Optimized Image"
                    source != null -> "Send Original"
                    else -> "Send"
                })
            }
        },
        dismissButton = { TextButton(onClick = { chosen = null }, enabled = !sending) { Text("Cancel") } })
}

private fun transportDescription(size: Long): String =
    if (AttachmentPolicy.requiredTransport(size.toInt()) == TransportKind.BLE) "Eligible for Bluetooth LE."
    else "Wi-Fi Direct starts after the recipient accepts."

@Composable
internal fun AttachmentMessage(vm: CommunicationRuntime, row: AttachmentRecord, senderName: String, trusted: Boolean, onError: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var working by remember(row.id) { mutableStateOf(false) }
    var thumb by remember(row.id) { mutableStateOf<Bitmap?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(row.mime)) { uri ->
        if (uri != null) scope.launch {
            try {
                val current = vm.messages.attachment(row.sender, row.id)?.takeIf { it.available } ?: error("Attachment unavailable")
                vm.attachmentFiles.export(current, uri)
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { onError("Could not save the attachment.") }
        }
    }
    LaunchedEffect(row.id, row.available) {
        thumb = null
        if (row.available && row.mime.startsWith("image/")) {
            try { thumb = vm.attachmentFiles.thumbnail(row) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    fun act(block: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { onError(e.message ?: "This attachment is unavailable.") }
            catch (_: Exception) { onError("Could not update the attachment.") }
            finally { working = false }
        }
    }
    val outgoing = row.sender == row.owner
    Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        thumb?.let { Image(it.asImageBitmap(), contentDescription = "Attachment image preview", modifier = Modifier.heightIn(max = 144.dp)) }
        if (!outgoing && row.state == "OFFERED") Text("Attachment from $senderName")
        Text("${row.name} · ${attachmentSize(row.size.toLong())}")
        Text(row.mime, style = MaterialTheme.typography.labelSmall)
        Text(when (row.state) {
            "OFFERED" -> if (outgoing) "Queued offer" else "Awaiting your decision"
            "AWAITING" -> "Awaiting acceptance"
            "ACCEPTED" -> if (row.size > AttachmentPolicy.BLE_LIMIT) "Accepted · waiting for Wi-Fi Direct" else "Accepted · waiting for transfer"
            "TRANSFERRING" -> if (row.progress == row.size && !outgoing) "Verifying" else "Transferring · ${row.progress * 100L / row.size}%"
            "RETRY" -> "Transfer interrupted · retry required"
            "DELIVERED" -> if (outgoing) "Delivered" else "Verified and saved"
            "REJECTED" -> "Rejected"
            "CANCELLED" -> "Canceled"
            else -> "Attachment unavailable"
        }, style = MaterialTheme.typography.labelMedium)
        if (row.archived) Text("This backup contains attachment details only. The file is unavailable.")
        else {
            if (row.state == "TRANSFERRING") LinearProgressIndicator(progress = { row.progress.toFloat() / row.size }, modifier = Modifier.width(160.dp))
            Row {
                if (!outgoing && row.state in setOf("OFFERED", "RETRY")) {
                    TextButton(enabled = trusted && !working, onClick = { act { vm.attachments.accept(row) } }) { Text(if (row.state == "RETRY") "Accept again" else "Accept") }
                    TextButton(enabled = !working, onClick = { act { vm.attachments.cancel(row, reject = true) } }) { Text("Reject") }
                } else if (outgoing && row.state == "RETRY") {
                    TextButton(enabled = trusted && !working, onClick = { act { vm.attachments.retry(row) } }) { Text("Retry") }
                }
                if (row.state in setOf("ACCEPTED", "TRANSFERRING", "AWAITING") || outgoing && row.state in setOf("OFFERED", "RETRY")) {
                    TextButton(enabled = !working, onClick = { act { vm.attachments.cancel(row, reject = false) } }) { Text("Cancel attachment") }
                }
                if (row.available && (outgoing || row.state == "DELIVERED")) TextButton(onClick = { export.launch(row.name) }) { Text("Save file") }
            }
        }
    }
}

private fun attachmentSize(size: Long) = when {
    size >= 1024 * 1024 -> "${size / 1024 / 1024} MiB (${java.text.NumberFormat.getIntegerInstance().format(size)} bytes)"
    else -> "${java.text.NumberFormat.getIntegerInstance().format(size)} bytes"
}
