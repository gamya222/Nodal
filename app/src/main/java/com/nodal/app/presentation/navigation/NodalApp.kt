package com.nodal.app.presentation.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import com.nodal.app.data.communication.ChatTarget
import com.nodal.app.data.communication.CommunicationOwner
import com.nodal.app.presentation.screens.connectivity.BackgroundCommunicationScreen
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Column
import com.nodal.app.presentation.backup.BackupScreen
import com.nodal.app.presentation.backup.BackupViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.nodal.app.domain.connection.ConnectionPhase
import com.nodal.app.presentation.identity.IdentityViewModel
import com.nodal.app.presentation.screens.connectivity.ConnectivityRoute
import com.nodal.app.presentation.screens.discovery.ChatScreen
import com.nodal.app.presentation.screens.discovery.ContactDetails
import com.nodal.app.presentation.screens.discovery.ConversationsScreen
import com.nodal.app.presentation.screens.discovery.NearbyDevicesRoute
import com.nodal.app.presentation.screens.identity.IdentityRoute
import java.util.UUID
import kotlinx.coroutines.flow.catch

private const val HOME = "conversations"
private const val NEARBY = "nearby"
private const val PROFILE = "profile"
private const val CHAT = "chat"
private const val DETAILS = "contact"
private const val BACKGROUND = "background-communication"
const val CONNECTIVITY_ROUTE = "connectivity"

@Composable
internal fun NodalApp(communication: CommunicationOwner, pendingChat: ChatTarget?, consumeChat: () -> Unit) {
    val backup: BackupViewModel = hiltViewModel()
    val backupState by backup.state.collectAsStateWithLifecycle()
    var showBackup by rememberSaveable { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    val preferences by communication.settings.preferences.collectAsStateWithLifecycle()
    DisposableEffect(owner, backupState.ready, showBackup) {
        if (!backupState.ready || showBackup) communication.setMaintenance(true)
        val token = Any()
        val observer = LifecycleEventObserver { _, event ->
            if (!backupState.ready || showBackup) return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_START -> {
                    communication.setMaintenance(false)
                    communication.visible(token)
                    communication.startIfPermitted()
                }
                Lifecycle.Event.ON_RESUME -> communication.refresh()
                Lifecycle.Event.ON_STOP -> communication.hidden(token)
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            communication.hidden(token)
        }
    }
    LaunchedEffect(preferences?.getOrNull()?.enabled, backupState.ready, showBackup) {
        if (backupState.ready && !showBackup) communication.startIfPermitted()
    }

    if (!backupState.ready) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (backupState.busy) CircularProgressIndicator()
            else Column {
                Text(backupState.notice ?: "Local data is unavailable.")
                TextButton(onClick = backup::recover) { Text("Retry") }
            }
        }
        return
    }
    val nav = rememberNavController()
    val identity: IdentityViewModel = hiltViewModel()
    val profile by identity.state.collectAsStateWithLifecycle()
    if (showBackup) {
        BackupScreen(backup, profile.identity != null,
            close = { showBackup = false; nav.popBackStack(HOME, inclusive = false) },
            stop = communication::stopForRestore)
        return
    }
    val currentRuntime by communication.runtime.collectAsStateWithLifecycle()
    val foreground = currentRuntime ?: return
    val connection by foreground.connection.state.collectAsStateWithLifecycle()
    val backStack by nav.currentBackStackEntryAsState()

    fun chat(peer: UUID) = nav.navigate("$CHAT/$peer") { launchSingleTop = true }

    LaunchedEffect(pendingChat, profile.identity?.deviceId) {
        val target = pendingChat ?: return@LaunchedEffect
        val localId = profile.identity?.deviceId ?: return@LaunchedEffect
        if (target.owner == localId) chat(target.peer)
        consumeChat()
    }

    fun openBackup() {
        communication.setMaintenance(true)
        showBackup = true
    }

    NavHost(nav, startDestination = HOME) {
        composable(HOME) {
            if (profile.identity == null) IdentityRoute(onBack = {}, viewModel = identity,
                restore = ::openBackup)
            else ConversationsScreen(foreground, add = { nav.navigate(NEARBY) }, profile = { nav.navigate(PROFILE) },
                settings = { nav.navigate(CONNECTIVITY_ROUTE) }, open = ::chat)
        }
        composable(PROFILE) { IdentityRoute(onBack = { nav.popBackStack() }, viewModel = identity) }
        composable(NEARBY) {
            NearbyDevicesRoute(onBack = { nav.popBackStack() }, openChat = { peer ->
                nav.navigate("$CHAT/$peer") { popUpTo(NEARBY) { inclusive = true }; launchSingleTop = true }
            }, viewModel = foreground)
        }
        composable(CONNECTIVITY_ROUTE) {
            ConnectivityRoute(onBack = { nav.popBackStack() }, onBackup = ::openBackup,
                onBackground = { nav.navigate(BACKGROUND) })
        }
        composable(BACKGROUND) { BackgroundCommunicationScreen(communication, foreground) { nav.popBackStack() } }
        listOf(CHAT, DETAILS).forEach { screen ->
            composable("$screen/{peer}") { entry ->
                val local = profile.identity?.deviceId?.toString().orEmpty()
                val rows by remember(foreground, local) { foreground.messages.conversations(local).catch { emit(emptyList()) } }
                    .collectAsStateWithLifecycle(initialValue = null)
                val conversation = rows?.firstOrNull { it.peer == entry.arguments?.getString("peer") }
                when {
                    conversation == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (rows == null || connection.peer?.deviceId?.toString() == entry.arguments?.getString("peer")) CircularProgressIndicator()
                        else Text("Conversation unavailable")
                    }
                    screen == CHAT -> ChatScreen(foreground, conversation, back = { nav.popBackStack() },
                        details = { nav.navigate("$DETAILS/${conversation.peer}") })
                    else -> ContactDetails(foreground, conversation, back = { nav.popBackStack() },
                        chat = { if (!nav.popBackStack("$CHAT/${conversation.peer}", inclusive = false)) chat(UUID.fromString(conversation.peer)) })
                }
            }
        }
    }
    if (backStack?.destination?.route != NEARBY && connection.phase == ConnectionPhase.INCOMING_PENDING && !connection.finishing) {
        AlertDialog(onDismissRequest = foreground.connection::reject,
            title = { Text("Incoming contact request") },
            text = { Text("${connection.requesterName ?: "Nearby device"} wants to connect. Approve only if you recognize this request.") },
            confirmButton = { TextButton(onClick = foreground.connection::accept) { Text("Accept") } },
            dismissButton = { TextButton(onClick = foreground.connection::reject) { Text("Reject") } })
    }
}
