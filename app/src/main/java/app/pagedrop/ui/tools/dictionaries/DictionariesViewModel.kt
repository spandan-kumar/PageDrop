package app.pagedrop.ui.tools.dictionaries

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.KindleSettings
import app.pagedrop.tools.dictionaries.DictionaryCatalog
import app.pagedrop.tools.dictionaries.DictionaryInstaller
import app.pagedrop.tools.dictionaries.DictionaryItem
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
class DictionariesViewModel @Inject constructor(
    application: Application,
    private val kindleSettings: KindleSettings
) : AndroidViewModel(application) {

    data class DictState(
        val dict: DictionaryItem,
        val isInstalled: Boolean = false,
        val isInstalling: Boolean = false,
        val error: String? = null
    )

    data class DictUiState(
        val dictionaries: List<DictState> = DictionaryCatalog.items.map { DictState(dict = it) }
    )

    private val _state = MutableStateFlow(DictUiState())
    val state: StateFlow<DictUiState> = _state.asStateFlow()

    fun installDictionary(dict: DictionaryItem) {
        viewModelScope.launch {
            update(dict.id) { it.copy(isInstalling = true, isInstalled = false, error = null) }
            if (!kindleSettings.isConfigured) {
                update(dict.id) { it.copy(isInstalling = false, error = ExtrasErrors.NO_KINDLE) }
                return@launch
            }
            val cacheDir = File(getApplication<Application>().cacheDir, "dictionaries").apply { mkdirs() }
            val error = install(
                port = kindleSettings.port,
                download = { DictionaryInstaller.downloadAndExtract(dict, cacheDir) },
                upload = { dir ->
                    DictionaryInstaller.installToKoreader(
                        dictDir = dir,
                        host = kindleSettings.host,
                        port = kindleSettings.port,
                        user = kindleSettings.username,
                        pass = kindleSettings.password
                    )
                }
            )
            update(dict.id) {
                if (error == null) it.copy(isInstalling = false, isInstalled = true)
                else it.copy(isInstalling = false, error = error)
            }
        }
    }

    private fun update(id: String, change: (DictState) -> DictState) {
        _state.update { ui -> ui.copy(dictionaries = ui.dictionaries.map { if (it.dict.id == id) change(it) else it }) }
    }

    companion object {
        const val RESTART_HINT = "Restart KOReader to use new dictionaries."

        /** Downloads and uploads one dictionary. Returns null when it is installed, else a plain error message. */
        internal suspend fun install(
            port: Int,
            download: suspend () -> Result<File>,
            upload: suspend (File) -> Result<*>,
        ): String? {
            val dir = try {
                download().getOrElse { return ExtrasErrors.DOWNLOAD_FAILED }
            } catch (e: Exception) {
                return ExtrasErrors.DOWNLOAD_FAILED
            }
            val result = try { upload(dir) } catch (e: Exception) { Result.failure<Unit>(e) }
            return result.exceptionOrNull()?.let { ExtrasErrors.kindle(it, port, "Couldn't install the dictionary") }
        }
    }
}
