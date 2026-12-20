package com.nodal.app.domain.usecase

import com.nodal.app.domain.model.PermissionState
import javax.inject.Inject

class PermissionStateClassifier @Inject constructor() {
    fun classify(required: Boolean, granted: Boolean, previouslyRequested: Boolean, rationaleAvailable: Boolean): PermissionState = when {
        !required -> PermissionState.NOT_REQUIRED
        granted -> PermissionState.GRANTED
        rationaleAvailable -> PermissionState.DENIED_WITH_RATIONALE
        !previouslyRequested -> PermissionState.NOT_YET_REQUESTED
        else -> PermissionState.DENIED_WITHOUT_RATIONALE
    }
}
