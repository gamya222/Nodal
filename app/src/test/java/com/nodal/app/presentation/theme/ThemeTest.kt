package com.nodal.app.presentation.theme

import org.junit.Assert.assertNotEquals
import org.junit.Test

class ThemeTest {
    @Test fun selectsDistinctBackgroundAndContentRoles() {
        val light = nodalColorScheme(false)
        val dark = nodalColorScheme(true)
        assertNotEquals(light.background, dark.background)
        assertNotEquals(light.onBackground, dark.onBackground)
        assertNotEquals(dark.background, dark.onBackground)
        assertNotEquals(light.background, light.onBackground)
    }
}