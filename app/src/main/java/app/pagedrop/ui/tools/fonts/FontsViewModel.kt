package app.pagedrop.ui.tools.fonts

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.KindleSettings
import app.pagedrop.tools.fonts.FontCatalog
import app.pagedrop.tools.fonts.FontInstaller
import app.pagedrop.tools.fonts.FontItem
import app.pagedrop.ui.tools.ExtrasErrors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class FontsViewModel @Inject constructor(
    application: Application,
    private val kindleSettings: KindleSettings
) : AndroidViewModel(application) {

    data class FontState(
        val font: FontItem,
        val isInstalled: Boolean = false,
        val isInstalling: Boolean = false,
        val error: String? = null
    )

    data class FontsUiState(
        val fonts: List<FontState> = FontCatalog.items.map { FontState(font = it) }
    )

    private val _state = MutableStateFlow(FontsUiState())
    val state: StateFlow<FontsUiState> = _state.asStateFlow()

    fun installFont(font: FontItem) {
        viewModelScope.launch {
            update(font.id) { it.copy(isInstalling = true, isInstalled = false, error = null) }
            if (!kindleSettings.isConfigured) {
                update(font.id) { it.copy(isInstalling = false, error = ExtrasErrors.NO_KINDLE) }
                return@launch
            }
            val cacheDir = File(getApplication<Application>().cacheDir, "fonts").apply { mkdirs() }
            val outcome = install(
                font = font,
                port = kindleSettings.port,
                download = { FontInstaller.downloadAndValidate(font, cacheDir) },
                upload = { file, dir ->
                    FontInstaller.installToKindle(
                        fontFile = file,
                        targetPath = dir,
                        host = kindleSettings.host,
                        port = kindleSettings.port,
                        user = kindleSettings.username,
                        pass = kindleSettings.password
                    )
                }
            )
            update(font.id) {
                when (outcome) {
                    InstallOutcome.Installed -> it.copy(isInstalling = false, isInstalled = true)
                    is InstallOutcome.Failed -> it.copy(isInstalling = false, error = outcome.message)
                }
            }
        }
    }

    private fun update(id: String, change: (FontState) -> FontState) {
        _state.update { ui -> ui.copy(fonts = ui.fonts.map { if (it.font.id == id) change(it) else it }) }
    }

    internal sealed interface InstallOutcome {
        data object Installed : InstallOutcome
        data class Failed(val message: String) : InstallOutcome
    }

    companion object {
        const val RESTART_HINT = "Restart KOReader to see new fonts."

        /**
         * Downloads [font] and copies it to each of its target folders. It only counts as installed when the copy
         * KOReader reads (its fonts folder) succeeded; for a font with no KOReader folder, every copy must succeed.
         */
        internal suspend fun install(
            font: FontItem,
            port: Int,
            download: suspend () -> Result<File>,
            upload: suspend (file: File, dir: String) -> Result<String>,
        ): InstallOutcome {
            val file = try {
                download().getOrElse { return InstallOutcome.Failed(ExtrasErrors.DOWNLOAD_FAILED) }
            } catch (e: Exception) {
                return InstallOutcome.Failed(ExtrasErrors.DOWNLOAD_FAILED)
            }
            if (font.targetDirectories.isEmpty()) {
                return InstallOutcome.Failed("This font can't be installed automatically.")
            }
            val results = font.targetDirectories.map { dir ->
                dir to try { upload(file, dir) } catch (e: Exception) { Result.failure(e) }
            }
            val koreader = results.filter { (dir, _) -> "/koreader/" in "$dir/" }
            val ok = if (koreader.isNotEmpty()) koreader.all { it.second.isSuccess } else results.all { it.second.isSuccess }
            if (ok) return InstallOutcome.Installed
            val error = (koreader.ifEmpty { results }).firstNotNullOfOrNull { it.second.exceptionOrNull() }
            return InstallOutcome.Failed(ExtrasErrors.kindle(error, port, "Couldn't install the font"))
        }
    }
}
