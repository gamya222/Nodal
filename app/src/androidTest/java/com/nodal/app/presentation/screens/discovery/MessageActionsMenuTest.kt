package com.nodal.app.presentation.screens.discovery

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nodal.app.data.messaging.ChatMessage
import com.nodal.app.domain.messaging.SendTime
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MessageActionsMenuTest {
    @get:Rule val compose = createComposeRule()

    @Test fun incomingAndExpiredMessagesOfferLocalDeletionOnly() {
        val sent = SendTime(50_000, 30_000, 3)
        val outgoing = ChatMessage(1, "id", "local", "peer", "local", "peer", "text",
            sent.wall, sent.wall, "QUEUED", sendElapsed = sent.elapsed, sendBoot = sent.boot)
        val selection = mutableStateOf(outgoing.copy(sender = "peer", recipient = "local"))
        val now = mutableStateOf(sent)
        var actions = ""
        compose.setContent {
            MaterialTheme {
                MessageActionsMenu(true, selection.value.canDeleteForEveryone(now.value, "peer-pin"), {},
                    { actions = "local" }, { actions = "remote" })
            }
        }
        compose.onNodeWithText("Delete for Everyone").assertDoesNotExist()
        compose.onNodeWithText("Delete for Me").performClick()
        compose.runOnIdle {
            assertEquals("local", actions)
            selection.value = outgoing
        }
        compose.onNodeWithText("Delete for Everyone").performClick()
        compose.runOnIdle {
            assertEquals("remote", actions)
            now.value = sent.copy(elapsed = sent.elapsed + 120_000)
        }
        compose.onNodeWithText("Delete for Everyone").assertDoesNotExist()
    }
}
