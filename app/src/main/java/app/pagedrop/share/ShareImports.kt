package app.pagedrop.share

import android.net.Uri
import app.pagedrop.data.di.ApplicationScope
import app.pagedrop.data.local.database.Book
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** What an import of shared files or text ended with, waiting for the Library to show it. */
sealed interface ShareImportResult {
    data class Files(val result: ShareHandler.ShareResult) : ShareImportResult
    data class Text(val book: Book?) : ShareImportResult
}

/**
 * Shared files copied into the app's cache while the share's file access still lasts.
 * @property uris the copies (file:// URIs), in the order shared; [errors] name the files that couldn't be copied.
 */
data class SharedCopies(val uris: List<Uri>, val errors: List<String>, val dir: File?) {
    fun cleanUp() {
        dir?.deleteRecursively()
    }
}

/**
 * Runs imports of shared files and text in the app's own scope, so pressing Back right after sharing (the usual
 * thing to do) doesn't cancel them halfway. Results wait here until the visible Library screen takes them.
 */
@Singleton
class ShareImports @Inject constructor(@ApplicationScope internal val scope: CoroutineScope) {
    private val lock = Any()
    private val inFlight = mutableSetOf<Any>()

    private val _busy = MutableStateFlow(false)
    /** An import is running (the Library shows it like a conversion). */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _results = MutableStateFlow<List<ShareImportResult>>(emptyList())
    /** Finished imports not yet shown, oldest first. */
    val results: StateFlow<List<ShareImportResult>> = _results.asStateFlow()

    /**
     * Starts [block] unless an import for the same [key] is already running (a screen re-created mid-import asks
     * again). Its result, if any, is added to [results].
     */
    fun start(key: Any, block: suspend () -> ShareImportResult?) {
        synchronized(lock) {
            if (!inFlight.add(key)) return
            _busy.value = true
        }
        scope.launch {
            try {
                block()?.let { result -> _results.update { it + result } }
            } finally {
                synchronized(lock) {
                    inFlight.remove(key)
                    _busy.value = inFlight.isNotEmpty()
                }
            }
        }
    }

    /** Runs a confirmed add from the Add book sheet in the app scope, so it completes if the screen closes. */
    fun run(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    /** The Library has shown [result]. */
    fun take(result: ShareImportResult) = _results.update { it - result }
}
