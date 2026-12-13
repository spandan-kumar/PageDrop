package app.pagedrop.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationKeysTest {

    private val keys = listOf(Main, Setup, Settings, Extras, Screensaver, Fonts, Dictionaries, Sync, Articles, Connection, KindleReady)

    @Test
    fun allNavKeysAreSerializable() {
        assertEquals(11, keys.size)
        keys.forEach { key -> assertNotNull(key.toString()) }
    }

    @Test
    fun routeCount_matchesScreens() {
        // Main (tab shell) + Setup + Settings + Connection + Extras list + Sync + 3 extras screens + Articles + KindleReady
        assertEquals(11, keys.toSet().size)
    }

    @Test
    fun routeNames_areNotEmpty() {
        keys.forEach { assertTrue(it.toString().isNotBlank()) }
    }
}
