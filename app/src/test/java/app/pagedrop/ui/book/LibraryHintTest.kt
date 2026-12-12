package app.pagedrop.ui.book

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryHintTest {

    @Test
    fun severalBooks_explainPressAndHold() {
        val hint = libraryHint(selectionMode = false, visibleCount = 2)
        assertNotNull(hint)
        assertTrue(hint!!.contains("Press and hold"))
    }

    @Test
    fun oneBook_noHint() {
        assertNull(libraryHint(selectionMode = false, visibleCount = 1))
    }

    @Test
    fun selecting_explainsTapToToggle() {
        assertTrue(libraryHint(selectionMode = true, visibleCount = 1)!!.contains("Tap books"))
    }
}
