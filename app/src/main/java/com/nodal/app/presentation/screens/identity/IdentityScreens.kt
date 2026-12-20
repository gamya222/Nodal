package com.nodal.app.presentation.screens.identity

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.nodal.app.presentation.identity.IdentityViewModel

@Composable fun IdentityRoute(onConnectivity:()->Unit, viewModel: IdentityViewModel = hiltViewModel()) { val state by viewModel.state.collectAsState(); val identity = state.identity; when { state.loading -> Box(Modifier.fillMaxSize(), contentAlignment=androidx.compose.ui.Alignment.Center){ CircularProgressIndicator() }; identity==null -> ProfileForm("Welcome to Nodal", "Choose a local display name. Nodal works without internet.", "Continue", state.saving, state.error, viewModel::save); else -> Home(identity.username, state.saving, state.error, viewModel::save,onConnectivity) } }
@Composable private fun Home(name:String,saving:Boolean,error:String?,save:(String)->Unit,onConnectivity:()->Unit){ var editing by remember { mutableStateOf(false) }; if(editing) ProfileForm("Edit profile", "Your device identity stays unchanged.", "Save", saving,error,{save(it);editing=false}) else Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)){ Text("Nodal",style=MaterialTheme.typography.displaySmall); Text(name,style=MaterialTheme.typography.headlineSmall); Button(onClick={editing=true}){Text("Edit profile")}; Button(onClick=onConnectivity){Text("Connectivity settings")}; Text("No conversations yet — communication is not implemented.") } }
@Composable private fun ProfileForm(title:String,description:String,action:String,saving:Boolean,error:String?,save:(String)->Unit){ var name by remember { mutableStateOf("") }; Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.Center){ Text(title,style=MaterialTheme.typography.headlineMedium); Text(description,modifier=Modifier.padding(vertical=16.dp)); OutlinedTextField(name,{name=it},label={Text("Username")},singleLine=true); if(error!=null) Text(error,color=MaterialTheme.colorScheme.error); Button(onClick={save(name)},enabled=!saving,modifier=Modifier.padding(top=16.dp)){Text(if(saving) "Saving…" else action)} } }
