package app.pagedrop.share

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What another app shared to PageDrop, waiting for the screen that handles it. Held app-wide so a share that
 * arrives before that screen is on show isn't lost. MainActivity only drops shares in here; the work (copying,
 * converting, asking before sending) happens in the screens' ViewModels.
 *
 *  - [uri]: one file, for the Library's Add book sheet.
 *  - [files]: several files, which the Library adds and then offers to send.
 *  - [text]: shared text (not a link), saved as a note by the Library.
 *  - [link]: a web link, for Send article with the link filled in.
 */
@Singleton
class PendingSharedFile @Inject constructor() {
    private val _uri = MutableStateFlow<Uri?>(null)
    val uri: StateFlow<Uri?> = _uri.asStateFlow()

    private val _files = MutableStateFlow<List<Uri>>(emptyList())
    val files: StateFlow<List<Uri>> = _files.asStateFlow()

    private val _text = MutableStateFlow<String?>(null)
    val text: StateFlow<String?> = _text.asStateFlow()

    private val _link = MutableStateFlow<String?>(null)
    val link: StateFlow<String?> = _link.asStateFlow()

    /** True while the Library has a share to deal with (the shell switches to the Library tab). */
    val forLibrary: Flow<Boolean> = combine(_uri, _files, _text) { uri, files, text ->
        uri != null || files.isNotEmpty() || text != null
    }

    fun offer(uri: Uri) {
        _uri.value = uri
    }

    /** Called by the Library once it has opened the sheet for [uri]. */
    fun consume(uri: Uri) {
        _uri.compareAndSet(uri, null)
    }

    fun offer(share: ShareHandler.Share) {
        when (share) {
            is ShareHandler.Share.File -> _uri.value = share.uri
            is ShareHandler.Share.Files -> _files.value = share.uris
            is ShareHandler.Share.Text -> _text.value = share.text
            is ShareHandler.Share.Link -> _link.value = share.url
        }
    }

    fun consumeFiles(uris: List<Uri>) {
        _files.compareAndSet(uris, emptyList())
    }

    fun consumeText(text: String) {
        _text.compareAndSet(text, null)
    }

    fun consumeLink(url: String) {
        _link.compareAndSet(url, null)
    }
}
