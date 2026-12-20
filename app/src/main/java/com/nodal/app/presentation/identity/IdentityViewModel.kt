package com.nodal.app.presentation.identity

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.repository.DeviceIdentityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

data class IdentityUiState(val loading: Boolean = true, val identity: DeviceIdentity? = null, val error: String? = null, val saving: Boolean = false)
@HiltViewModel class IdentityViewModel @Inject constructor(private val repository: DeviceIdentityRepository) : ViewModel() {
    private val mutable = MutableStateFlow(IdentityUiState()); val state = mutable.asStateFlow()
    init { viewModelScope.launch { repository.observe().collect { result -> mutable.value = result.fold({ IdentityUiState(false, it) }, { IdentityUiState(false, error = "Profile data could not be loaded.") }) } } }
    fun save(name: String) { if (mutable.value.saving) return; mutable.value=mutable.value.copy(saving=true,error=null); viewModelScope.launch { val action=if(mutable.value.identity==null) repository.initialize(name) else repository.updateUsername(name); action.onFailure { mutable.value=mutable.value.copy(saving=false,error=it.message ?: "Could not save profile.") } } }
}
