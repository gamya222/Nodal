package com.nodal.app.presentation.permissions

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.RuntimePermissionRequestFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

data class PermissionRequestResult(val grants: Map<String, Boolean>, val error: Throwable? = null)

class RuntimePermissionRequester internal constructor(
    private val requesting: () -> Boolean,
    private val request: (Collection<String>) -> Unit,
) {
    val isRequesting: Boolean get() = requesting()
    fun request(permissions: Collection<String>) = request.invoke(permissions)
}

@Composable
fun rememberRuntimePermissionRequester(
    history: PermissionRequestHistoryRepository,
    scope: CoroutineScope,
    onResult: (PermissionRequestResult) -> Unit,
): RuntimePermissionRequester {
    val context = LocalContext.current
    val filter = remember { RuntimePermissionRequestFilter() }
    val currentOnResult by rememberUpdatedState(onResult)
    var inFlight by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        inFlight = false
        currentOnResult(PermissionRequestResult(result))
    }
    return remember(context, history, scope, launcher) {
        RuntimePermissionRequester({ inFlight }) { required ->
            if (inFlight) return@RuntimePermissionRequester
            val granted = required.filter {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }.toSet()
            val pending = filter.filter(required, granted)
            if (pending.isEmpty()) {
                currentOnResult(PermissionRequestResult(required.associateWith { true }))
                return@RuntimePermissionRequester
            }
            inFlight = true
            scope.launch {
                history.recordRequested(pending).fold(
                    onSuccess = { launcher.launch(pending.toTypedArray()) },
                    onFailure = { error ->
                        inFlight = false
                        currentOnResult(PermissionRequestResult(emptyMap(), error))
                    },
                )
            }
        }
    }
}