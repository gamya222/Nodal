package com.nodal.app.presentation.screens.initialization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InitializationContentTest {
    @Test
    fun `phase zero content identifies the app and its development state`() {
        val content = InitializationContent()

        assertEquals("Nodal", content.title)
        assertTrue(content.description.contains("Offline peer-to-peer"))
        assertTrue(content.status.contains("Phase 0"))
    }
}

