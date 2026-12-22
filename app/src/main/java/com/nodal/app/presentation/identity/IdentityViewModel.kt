package com.nodal.app.presentation.identity

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nodal.app.domain.model.DeviceIdentity
import com.nodal.app.domain.repository.DeviceIdentityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class IdentityUiState(
    val loading: Boolean = true,
    val identity: DeviceIdentity? = null,
    val error: String? = null,
    val saving: Boolean = false,
    val saveVersion: Long = 0,
)

@HiltViewModel
class IdentityViewModel @Inject constructor(private val repository: DeviceIdentityRepository) : ViewModel() {
    private val mutable = MutableStateFlow(IdentityUiState())
    val state = mutable.asStateFlow()

    init {
        viewModelScope.launch {
            repository.observe().collect { result ->
                result.fold(
                    onSuccess = { identity -> mutable.update { it.copy(loading = false, identity = identity) } },
                    onFailure = { mutable.update { it.copy(loading = false, error = "Profile data could not be loaded.") } },
                )
            }
        }
    }

    fun save(name: String) {
        if (mutable.value.saving) return
        val existing = mutable.value.identity
        mutable.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                val saved = (if (existing == null) repository.initialize(name) else repository.updateUsername(name)).getOrThrow()
                mutable.update { it.copy(identity = saved, saveVersion = it.saveVersion + 1, error = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutable.update { it.copy(error = error.message ?: "Could not save profile.") }
            } finally {
                mutable.update { it.copy(saving = false) }
            }
        }
    }
}