package com.nodal.app.data.communication

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.nodal.app.MainActivity
import com.nodal.app.R
import com.nodal.app.domain.messaging.MessageEnvelope
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal data class ChatTarget(val owner: UUID, val peer: UUID) {
    val tag get() = "$owner/$peer"
}

internal fun shouldNotifyMessage(canPost: Boolean, target: ChatTarget, visible: ChatTarget?) =
    canPost && target != visible

@Singleton
internal class MessageNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: CommunicationSettings,
) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private var visible: Pair<Any, ChatTarget>? = null

    fun chatVisible(token: Any, chat: ChatTarget) {
        visible = token to chat
        manager.cancel(chat.tag, CHAT_ID)
    }

    fun chatHidden(token: Any) {
        if (visible?.first === token) visible = null
    }

    fun permitted(): Boolean =
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(MESSAGES)?.importance != NotificationManager.IMPORTANCE_NONE

    fun received(packet: MessageEnvelope) {
        val chat = ChatTarget(packet.recipient, packet.sender)
        if (!shouldNotifyMessage(permitted(), chat, visible?.second)) return
        val text = packet.text ?: return
        try {
            channels()
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).setAction(OPEN_CHAT)
                    .setData(Uri.Builder().scheme("nodal").authority("conversation")
                        .appendPath(chat.owner.toString()).appendPath(chat.peer.toString()).build())
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            val generic = messageBuilder().build()
            val builder = messageBuilder().setContentIntent(open).setAutoCancel(true)
            if (settings.preferences.value?.getOrNull()?.previews == true) {
                builder.setContentText(text.take(120)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setPublicVersion(generic)
            }
            manager.notify(chat.tag, CHAT_ID, builder.build())
        } catch (_: SecurityException) {
            // System authorization can change after the check. Storage and acknowledgement are independent.
        }
    }

    fun ongoing(): Notification {
        channels()
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val stop = PendingIntent.getService(context, 0, Intent(context, BackgroundCommunicationService::class.java)
            .setAction(BackgroundCommunicationService.STOP), flags)
        return NotificationCompat.Builder(context, SERVICE)
            .setSmallIcon(R.drawable.ic_nodal_notification)
            .setContentTitle("Nodal background communication")
            .setContentText("Available to trusted contacts over Bluetooth when Android permits.")
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun messageBuilder() = NotificationCompat.Builder(context, MESSAGES)
        .setSmallIcon(R.drawable.ic_nodal_notification)
        .setContentTitle("New Nodal message")
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setOnlyAlertOnce(true)

    private fun channels() {
        manager.createNotificationChannels(listOf(
            NotificationChannel(SERVICE, "Background communication", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(MESSAGES, "Incoming messages", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    companion object {
        const val SERVICE_ID = 201
        const val OPEN_CHAT = "com.nodal.app.OPEN_CHAT"
        private const val CHAT_ID = 202
        private const val SERVICE = "nodal_communication"
        private const val MESSAGES = "nodal_messages"
    }
}
