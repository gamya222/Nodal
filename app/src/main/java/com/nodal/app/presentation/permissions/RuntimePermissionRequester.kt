package com.nodal.app.presentation.permissions

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.RuntimePermissionRequestFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

data class PermissionRequestResult(val grants: Map<String, Boolean>, val error: Throwable? = null)

class RuntimePermissionRequester internal constructor(private val request: (Collection<String>) -> Unit) {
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
    var inFlight by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        inFlight = false
        onResult(PermissionRequestResult(result))
    }
    return remember(context, history, scope, onResult, inFlight) {
        RuntimePermissionRequester { required ->
            if (inFlight) return@RuntimePermissionRequester
            val granted = required.filter { isGranted(context, it) }.toSet()
            val pending = filter.filter(required, granted)
            if (pending.isEmpty()) { onResult(PermissionRequestResult(required.associateWith { true })); return@RuntimePermissionRequester }
            inFlight = true
            scope.launch {
                history.recordRequested(pending).fold(
                    onSuccess = { launcher.launch(pending.toTypedArray()) },
                    onFailure = { error -> inFlight = false; onResult(PermissionRequestResult(emptyMap(), error)) },
                )
            }
        }
    }
}

private fun isGranted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
