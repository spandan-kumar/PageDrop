package app.pagedrop.ui.tools.dictionaries

import app.pagedrop.tools.dictionaries.DictionaryItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionariesViewModelTest {

    @Test
    fun initialState_listsAllCatalogItems() = runTest {
        val state = DictionariesViewModel.DictUiState()
        assertEquals(3, state.dictionaries.size)
    }

    @Test
    fun dictState_defaults() = runTest {
        val dict = DictionaryItem("id", "Name", "English", "Desc", "stardict", "https://example.com/dict.tar.bz2", "GPL")
        val ds = DictionariesViewModel.DictState(dict = dict)
        assertEquals("Name", ds.dict.name)
        assertFalse(ds.isInstalled)
        assertFalse(ds.isInstalling)
        assertNull(ds.error)
    }

    @Test
    fun dictState_installed() = runTest {
        val dict = DictionaryItem("id", "N", "E", "D", "stardict", "url", "GPL")
        val ds = DictionariesViewModel.DictState(dict = dict, isInstalled = true)
        assertTrue(ds.isInstalled)
    }

    @Test
    fun dictState_installing() = runTest {
        val dict = DictionaryItem("id", "N", "E", "D", "stardict", "url", "GPL")
        val ds = DictionariesViewModel.DictState(dict = dict, isInstalling = true)
        assertTrue(ds.isInstalling)
    }

    @Test
    fun dictState_withError() = runTest {
        val dict = DictionaryItem("id", "N", "E", "D", "stardict", "url", "GPL")
        val ds = DictionariesViewModel.DictState(dict = dict, error = "Extraction failed")
        assertEquals("Extraction failed", ds.error)
    }

    @Test
    fun install_uploadFails_returnsPlainError() = runTest {
        val error = DictionariesViewModel.install(
            port = 2222,
            download = { Result.success(java.io.File("d")) },
            upload = { Result.failure<Unit>(com.jcraft.jsch.JSchException("Auth fail")) }
        )
        assertTrue(error != null && error.contains("rejected the login"))
    }

    @Test
    fun install_downloadFails_returnsError() = runTest {
        var uploaded = false
        val error = DictionariesViewModel.install(
            port = 2222,
            download = { Result.failure(IllegalStateException("Download failed: 500")) },
            upload = { uploaded = true; Result.success(Unit) }
        )
        assertTrue(error != null)
        assertFalse(uploaded)
    }

    @Test
    fun install_success_returnsNull() = runTest {
        val error = DictionariesViewModel.install(
            port = 2222,
            download = { Result.success(java.io.File("d")) },
            upload = { Result.success(listOf("/mnt/us/koreader/data/dict/d")) }
        )
        assertNull(error)
    }
}
