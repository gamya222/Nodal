package com.nodal.app.presentation.screens.connectivity

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.os.Build
import com.nodal.app.domain.model.PermissionState
import com.nodal.app.domain.repository.PermissionRequestHistoryRepository
import com.nodal.app.domain.usecase.ConnectivityPermissionResolver
import com.nodal.app.domain.usecase.PermissionStateClassifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import com.nodal.app.presentation.connectivity.ConnectivityInspector
import com.nodal.app.presentation.permissions.PermissionRequestResult
import com.nodal.app.presentation.permissions.rememberRuntimePermissionRequester
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

data class ConnectivityPermissionItem(val permission:String,val state:PermissionState)
data class ConnectivityState(val loading:Boolean=true,val permissions:List<ConnectivityPermissionItem> = emptyList(),val historyError:Boolean=false)
@HiltViewModel class ConnectivityViewModel @Inject constructor(
 private val inspector: ConnectivityInspector, private val resolver:ConnectivityPermissionResolver, private val classifier:PermissionStateClassifier, val history:PermissionRequestHistoryRepository
): ViewModel(){
 var capabilities by mutableStateOf(inspector.capabilities()); private val mutable=MutableStateFlow(ConnectivityState()); val state:StateFlow<ConnectivityState> = mutable.asStateFlow(); private var grants:Map<String,Boolean> = emptyMap(); private var rationales:Map<String,Boolean> = emptyMap(); private var requested:Set<String>? = null
 init { viewModelScope.launch { history.observeRequestedPermissions().collect { result -> result.fold({ requested = it; update(false) }, { update(true) }) } } }
 fun refresh(granted:Map<String,Boolean>, rationale:Map<String,Boolean>) { grants=granted; rationales=rationale; capabilities=inspector.capabilities(); if(requested!=null) update(false) }
 private fun update(error:Boolean){ if(error){ mutable.value=ConnectivityState(false,historyError=true); return }; val items=resolver.resolve(Build.VERSION.SDK_INT).map { requirement -> ConnectivityPermissionItem(requirement.permission,classifier.classify(requirement.runtime,grants[requirement.permission]==true,requirement.permission in requested.orEmpty(),rationales[requirement.permission]==true)) }; mutable.value=ConnectivityState(false,items,false) }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ConnectivityRoute(onBack:()->Unit, viewModel:ConnectivityViewModel=hiltViewModel()){ val c=viewModel.capabilities; val state by viewModel.state.collectAsStateWithLifecycle(); val context=LocalContext.current; val owner=LocalLifecycleOwner.current; val scope=rememberCoroutineScope(); var requestError by remember{mutableStateOf<String?>(null)}; fun refresh(){ val permissions=state.permissions.map{it.permission}; viewModel.refresh(permissions.associateWith{androidx.core.content.ContextCompat.checkSelfPermission(context,it)==android.content.pm.PackageManager.PERMISSION_GRANTED},permissions.associateWith{(context as? androidx.activity.ComponentActivity)?.shouldShowRequestPermissionRationale(it)==true}) }; val requester=rememberRuntimePermissionRequester(viewModel.history,scope){result:PermissionRequestResult->requestError=result.error?.message;refresh()}; LaunchedEffect(state.permissions){refresh()}; DisposableEffect(owner){ val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME)refresh()}; owner.lifecycle.addObserver(observer); onDispose{owner.lifecycle.removeObserver(observer)} }; Scaffold(topBar={TopAppBar(title={Text("Connectivity")},navigationIcon={TextButton(onClick=onBack){Text("Back")}})}){ p-> androidx.compose.foundation.layout.Column(Modifier.padding(p).padding(24.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){ Text("Permissions are optional until communication features are added."); Text("Bluetooth hardware: ${if(c.bluetoothAvailable) "available" else "unavailable"}"); Text("BLE: ${if(c.bleSupported) "supported" else "unsupported"}"); Text("BLE advertising: ${if(c.bleAdvertisingSupported) "supported" else "unsupported"}"); Text("Bluetooth: ${radioState(c.bluetoothEnabled)}"); Text("Wi-Fi Direct: ${if(c.wifiDirectSupported) "supported" else "unsupported"}"); Text("Wi-Fi: ${radioState(c.wifiEnabled)}"); if(state.loading) CircularProgressIndicator(); if(state.historyError) Text("Permission history could not be loaded.",color=MaterialTheme.colorScheme.error); if(requestError!=null) Text(requestError!!,color=MaterialTheme.colorScheme.error); state.permissions.forEach{Text("${label(it.permission)} — ${status(it.state)}")}; Button(onClick={requester.request(state.permissions.map{it.permission})},enabled=state.permissions.isNotEmpty()){Text("Request connectivity permissions")}; Button(onClick={context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))}){Text("Open app settings")} } } }
private fun label(value:String)=when(value.substringAfterLast('.')){"BLUETOOTH_SCAN"->"Bluetooth scanning";"BLUETOOTH_ADVERTISE"->"Bluetooth advertising";"BLUETOOTH_CONNECT"->"Bluetooth connections";"NEARBY_WIFI_DEVICES"->"Nearby Wi‑Fi devices";else->"Location for Wi‑Fi Direct"}
private fun status(value:PermissionState)=when(value){PermissionState.GRANTED->"Granted";PermissionState.NOT_YET_REQUESTED->"Not requested";PermissionState.DENIED_WITH_RATIONALE->"Denied — you can request again";PermissionState.DENIED_WITHOUT_RATIONALE->"Not granted";PermissionState.NOT_REQUIRED->"Not required"}
private fun radioState(value:Boolean?)=when(value){true->"enabled";false->"disabled";null->"unavailable"}
