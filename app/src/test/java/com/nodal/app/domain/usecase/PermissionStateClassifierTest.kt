package com.nodal.app.domain.usecase

import com.nodal.app.domain.model.PermissionState
import org.junit.Assert.assertEquals
import org.junit.Test

class PermissionStateClassifierTest {
    private val classifier = PermissionStateClassifier()
    @Test fun notRequiredWinsOverAllOtherSignals() = assertEquals(PermissionState.NOT_REQUIRED, classifier.classify(false, true, true, true))
    @Test fun grantedWinsOverRationaleAndHistory() = assertEquals(PermissionState.GRANTED, classifier.classify(true, true, true, true))
    @Test fun rationaleIsReportedBeforeRequestHistory() = assertEquals(PermissionState.DENIED_WITH_RATIONALE, classifier.classify(true, false, false, true))
    @Test fun neverRequestedIsReportedWhenNoRationale() = assertEquals(PermissionState.NOT_YET_REQUESTED, classifier.classify(true, false, false, false))
    @Test fun requestedWithoutRationaleIsReportedWithoutPermanentClaim() = assertEquals(PermissionState.DENIED_WITHOUT_RATIONALE, classifier.classify(true, false, true, false))
}
