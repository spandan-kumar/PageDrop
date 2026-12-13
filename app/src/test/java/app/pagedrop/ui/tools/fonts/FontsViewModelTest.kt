package app.pagedrop.ui.tools.fonts

import app.pagedrop.tools.fonts.FontItem
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FontsViewModelTest {

    @Test
    fun initialState_listsAllCatalogItems() = runTest {
        val state = FontsViewModel.FontsUiState()
        assertEquals(app.pagedrop.tools.fonts.FontCatalog.items.size, state.fonts.size)
    }

    @Test
    fun fontState_defaults() = runTest {
        val font = FontItem("id", "Name", "Desc", "https://example.com/font.ttf", "OFL", listOf("/mnt/us/fonts"))
        val fs = FontsViewModel.FontState(font = font)
        assertEquals("Name", fs.font.name)
        assertFalse(fs.isInstalled)
        assertFalse(fs.isInstalling)
        assertNull(fs.error)
    }

    @Test
    fun fontState_installed() = runTest {
        val font = FontItem("id", "N", "D", "url", "OFL", listOf("/test"))
        val fs = FontsViewModel.FontState(font = font, isInstalled = true)
        assertTrue(fs.isInstalled)
    }

    @Test
    fun fontState_installing() = runTest {
        val font = FontItem("id", "N", "D", "url", "OFL", listOf("/test"))
        val fs = FontsViewModel.FontState(font = font, isInstalling = true)
        assertTrue(fs.isInstalling)
    }

    @Test
    fun fontState_withError() = runTest {
        val font = FontItem("id", "N", "D", "url", "OFL", listOf("/test"))
        val fs = FontsViewModel.FontState(font = font, error = "Download failed")
        assertEquals("Download failed", fs.error)
    }

    private val font = FontItem(
        "f", "Font", "D", "https://example.com/f.ttf", "OFL",
        listOf("/mnt/us/fonts", "/mnt/us/koreader/fonts")
    )
    private val file = java.io.File("f.ttf")

    @Test
    fun install_uploadFails_isNotInstalled() = runTest {
        val outcome = FontsViewModel.install(
            font = font,
            port = 2222,
            download = { Result.success(file) },
            upload = { _, _ -> Result.failure(java.net.ConnectException("Connection refused")) }
        )
        assertTrue(outcome is FontsViewModel.InstallOutcome.Failed)
        val message = (outcome as FontsViewModel.InstallOutcome.Failed).message
        // Plain explanation from ConnectionHints, not the raw exception text.
        assertTrue(message, message.contains("port 2222"))
    }

    @Test
    fun install_koreaderCopyFails_isNotInstalled() = runTest {
        val outcome = FontsViewModel.install(
            font = font,
            port = 2222,
            download = { Result.success(file) },
            upload = { _, dir ->
                if ("koreader" in dir) Result.failure(com.jcraft.jsch.SftpException(2, "No such file"))
                else Result.success(dir)
            }
        )
        assertTrue(outcome is FontsViewModel.InstallOutcome.Failed)
        assertTrue((outcome as FontsViewModel.InstallOutcome.Failed).message.contains("doesn't exist"))
    }

    @Test
    fun install_downloadFails_isNotInstalledAndNothingUploaded() = runTest {
        var uploads = 0
        val outcome = FontsViewModel.install(
            font = font,
            port = 2222,
            download = { Result.failure(IllegalStateException("Download failed: 404")) },
            upload = { _, dir -> uploads++; Result.success(dir) }
        )
        assertTrue(outcome is FontsViewModel.InstallOutcome.Failed)
        assertEquals(0, uploads)
    }

    @Test
    fun install_stockFolderMissingButKoreaderOk_isInstalled() = runTest {
        val outcome = FontsViewModel.install(
            font = font,
            port = 2222,
            download = { Result.success(file) },
            upload = { _, dir ->
                if ("koreader" in dir) Result.success(dir)
                else Result.failure(com.jcraft.jsch.SftpException(2, "No such file"))
            }
        )
        assertEquals(FontsViewModel.InstallOutcome.Installed, outcome)
    }

    @Test
    fun install_allCopiesSucceed_isInstalled() = runTest {
        val outcome = FontsViewModel.install(
            font = font,
            port = 2222,
            download = { Result.success(file) },
            upload = { _, dir -> Result.success(dir) }
        )
        assertEquals(FontsViewModel.InstallOutcome.Installed, outcome)
    }
}
