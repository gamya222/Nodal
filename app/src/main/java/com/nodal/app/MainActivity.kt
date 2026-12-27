package com.nodal.app

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import com.nodal.app.data.communication.ChatTarget
import com.nodal.app.data.communication.CommunicationOwner
import com.nodal.app.data.communication.MessageNotifications
import java.util.UUID
import javax.inject.Inject
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dagger.hilt.android.AndroidEntryPoint
import com.nodal.app.presentation.navigation.NodalApp
import com.nodal.app.presentation.theme.NodalTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject internal lateinit var communication: CommunicationOwner
    private val pendingChat = mutableStateOf<ChatTarget?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingChat.value = if (savedInstanceState == null) chatTarget(intent) else {
            chatTarget(savedInstanceState.getString(OWNER), savedInstanceState.getString(PEER))
        }
        enableEdgeToEdge()
        setContent {
            NodalTheme {
                NodalApp(communication, pendingChat.value) { pendingChat.value = null }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        chatTarget(intent)?.let { pendingChat.value = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingChat.value?.let {
            outState.putString(OWNER, it.owner.toString())
            outState.putString(PEER, it.peer.toString())
        }
        super.onSaveInstanceState(outState)
    }

    private fun chatTarget(intent: Intent): ChatTarget? {
        if (intent.action != MessageNotifications.OPEN_CHAT) return null
        val uri = intent.data ?: return null
        if (uri.scheme != "nodal" || uri.authority != "conversation" || uri.pathSegments.size != 2) return null
        return chatTarget(uri.pathSegments[0], uri.pathSegments[1])
    }

    private fun chatTarget(owner: String?, peer: String?): ChatTarget? {
        if (owner == null || peer == null) return null
        return try {
            val target = ChatTarget(UUID.fromString(owner), UUID.fromString(peer))
            target.takeIf { it.owner.toString() == owner && it.peer.toString() == peer }
        } catch (_: IllegalArgumentException) { null }
    }

    private companion object {
        const val OWNER = "pending_chat_owner"
        const val PEER = "pending_chat_peer"
    }
}
