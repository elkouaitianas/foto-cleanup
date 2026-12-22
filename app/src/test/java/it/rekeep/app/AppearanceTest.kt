package it.rekeep.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AppearanceTest {
    @Test
    fun firstLaunchAndUnknownPreferencesUseDarkTheme() {
        assertEquals(Appearance.DARK, Appearance.fromPreference(null))
        assertEquals(Appearance.DARK, Appearance.fromPreference("unknown"))
    }

    @Test
    fun persistedThemeValuesRemainReadable() {
        assertEquals("light", Appearance.LIGHT.preferenceValue)
        assertEquals("dark", Appearance.DARK.preferenceValue)
        assertEquals(Appearance.LIGHT, Appearance.fromPreference("light"))
        assertEquals(Appearance.DARK, Appearance.fromPreference("dark"))
    }
}
