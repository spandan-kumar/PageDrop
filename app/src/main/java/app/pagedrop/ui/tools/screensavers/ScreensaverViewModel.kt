package app.pagedrop.ui.tools.screensavers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.KindleSettings
import app.pagedrop.tools.screensavers.KindleModel
import app.pagedrop.tools.screensavers.ScreensaverProcessor
import app.pagedrop.ui.tools.ExtrasErrors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ScreensaverViewModel @Inject constructor(
    private val kindleSettings: KindleSettings
) : ViewModel() {

    /** Whether the Kindle has the screensaver hack's folder, checked when the screen opens. */
    sealed interface HackStatus {
        data object Checking : HackStatus
        data object Installed : HackStatus
        data object Missing : HackStatus
        data object NoKindle : HackStatus
        data class Unreachable(val message: String) : HackStatus
    }

    data class ScreensaverState(
        val sourceUri: Uri? = null,
        val imageBytes: ByteArray? = null,
        val sourceFileName: String? = null,
        /** Null until the user picks their Kindle; PageDrop can't tell the model on its own. */
        val selectedModel: KindleModel? = null,
        val processedImage: ScreensaverProcessor.ProcessingResult? = null,
        val isProcessing: Boolean = false,
        val isUploading: Boolean = false,
        val error: String? = null,
        val uploadSuccess: String? = null,
        val hackStatus: HackStatus = HackStatus.Checking
    ) {
        val canUpload: Boolean
            get() = hackStatus == HackStatus.Installed && selectedModel != null && processedImage != null &&
                !isProcessing && !isUploading

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScreensaverState) return false
            return sourceUri == other.sourceUri &&
                    sourceFileName == other.sourceFileName &&
                    selectedModel == other.selectedModel &&
                    processedImage == other.processedImage &&
                    isProcessing == other.isProcessing &&
                    isUploading == other.isUploading &&
                    error == other.error &&
                    uploadSuccess == other.uploadSuccess &&
                    hackStatus == other.hackStatus &&
                    (imageBytes?.contentEquals(other.imageBytes) ?: (other.imageBytes == null))
        }

        override fun hashCode(): Int {
            var result = sourceUri.hashCode()
            result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
            result = 31 * result + (sourceFileName?.hashCode() ?: 0)
            result = 31 * result + (selectedModel?.hashCode() ?: 0)
            result = 31 * result + (processedImage?.hashCode() ?: 0)
            result = 31 * result + hackStatus.hashCode()
            return result
        }
    }

    private val _state = MutableStateFlow(ScreensaverState())
    val state: StateFlow<ScreensaverState> = _state.asStateFlow()

    init {
        checkKindle()
    }

    /** Looks for the screensaver hack's folder on the Kindle. */
    fun checkKindle() {
        if (!kindleSettings.isConfigured) {
            _state.update { it.copy(hackStatus = HackStatus.NoKindle) }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(hackStatus = HackStatus.Checking) }
            val result = ScreensaverProcessor.hasScreensaverFolder(
                host = kindleSettings.host,
                port = kindleSettings.port,
                user = kindleSettings.username,
                pass = kindleSettings.password
            )
            _state.update { it.copy(hackStatus = hackStatusFor(result, kindleSettings.port)) }
        }
    }

    fun pickImage(context: Context, uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(sourceUri = uri, error = null, uploadSuccess = null, processedImage = null) }
            try {
                val resolver = context.contentResolver
                val (bytes, displayName) = withContext(Dispatchers.IO) {
                    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    val name = runCatching {
                        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull()
                    bytes to name
                }
                if (bytes == null) {
                    _state.update { it.copy(error = "Couldn't open that picture.") }
                    return@launch
                }
                val fileName = ScreensaverProcessor.uploadFileName(displayName)
                _state.update { it.copy(imageBytes = bytes, sourceFileName = fileName) }
                processImage()
            } catch (e: Exception) {
                _state.update { it.copy(error = "Couldn't open that picture.") }
            }
        }
    }

    fun selectModel(model: KindleModel) {
        _state.update { it.copy(selectedModel = model, uploadSuccess = null) }
        processImage()
    }

    private fun processImage() {
        val current = _state.value
        val bytes = current.imageBytes ?: return
        val model = current.selectedModel ?: return

        viewModelScope.launch {
            _state.update { it.copy(isProcessing = true) }
            try {
                val result = ScreensaverProcessor.processImage(bytes, model)
                _state.update { it.copy(processedImage = result, isProcessing = false, error = null) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(isProcessing = false, error = "Couldn't use that picture. Try a JPEG or PNG image.")
                }
            }
        }
    }

    fun uploadScreensaver() {
        val current = _state.value
        if (!current.canUpload) return
        val result = current.processedImage ?: return
        val fileName = current.sourceFileName ?: ScreensaverProcessor.uploadFileName(null)

        viewModelScope.launch {
            _state.update { it.copy(isUploading = true, error = null, uploadSuccess = null) }
            val uploadResult = try {
                ScreensaverProcessor.uploadToKindle(
                    imageBytes = result.bytes,
                    fileName = fileName,
                    host = kindleSettings.host,
                    port = kindleSettings.port,
                    user = kindleSettings.username,
                    pass = kindleSettings.password
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
            _state.update {
                uploadResult.fold(
                    onSuccess = { _ -> it.copy(isUploading = false, uploadSuccess = fileName) },
                    onFailure = { e ->
                        it.copy(
                            isUploading = false,
                            error = ExtrasErrors.kindle(e, kindleSettings.port, "Couldn't upload the screensaver")
                        )
                    }
                )
            }
        }
    }

    companion object {
        /** Folder found -> Installed, Kindle answered without it -> Missing, no answer -> Unreachable (never "missing"). */
        internal fun hackStatusFor(result: Result<Boolean>, port: Int): HackStatus = result.fold(
            onSuccess = { exists -> if (exists) HackStatus.Installed else HackStatus.Missing },
            onFailure = { e -> HackStatus.Unreachable(ExtrasErrors.kindle(e, port, "Couldn't check your Kindle")) }
        )
    }
}
