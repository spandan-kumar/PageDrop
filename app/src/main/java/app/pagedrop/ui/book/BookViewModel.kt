/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.pagedrop.ui.book

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import android.util.Log
import app.pagedrop.converter.BookConverter
import app.pagedrop.data.BookRepository
import app.pagedrop.data.DefaultBookRepository
import app.pagedrop.data.KindleSettings
import app.pagedrop.data.SendFormatDecision
import app.pagedrop.data.local.database.Book
import app.pagedrop.metadata.BookMetadataCandidate
import app.pagedrop.metadata.BookMetadataLookup
import app.pagedrop.metadata.BookNameCleaner
import app.pagedrop.metadata.MetadataLookupResult
import app.pagedrop.metadata.MetadataSuggester
import app.pagedrop.metadata.Suggestion
import app.pagedrop.share.PendingSharedFile
import app.pagedrop.share.ShareHandler
import app.pagedrop.share.ShareImportResult
import app.pagedrop.share.ShareImports
import app.pagedrop.share.SharedCopies
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.transfer.service.SendCoordinator
import app.pagedrop.transfer.service.SendKind
import app.pagedrop.transfer.service.SendRequest
import app.pagedrop.transfer.service.SendRequestResult
import kotlinx.coroutines.Job
import java.io.IOException
import app.pagedrop.server.PageDropApiClient
import app.pagedrop.transfer.sftp.KindleSftpClient
import app.pagedrop.ui.book.LibraryUiState.Error
import app.pagedrop.ui.book.LibraryUiState.Loading
import app.pagedrop.ui.book.LibraryUiState.Success
import java.io.File
import javax.inject.Inject
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext


/** SharedPreferences key: books already looked up online without finding a cover. */
private const val KEY_COVER_TRIED = "tried_uids"
@HiltViewModel
class BookViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val bookRepository: BookRepository,
    private val kindleSettings: KindleSettings,
    private val pageDropApiClient: PageDropApiClient? = null,
    private val pendingSharedFile: PendingSharedFile = PendingSharedFile(),
    private val sendFormatSettings: app.pagedrop.data.SendFormatSettings,
    private val sendCoordinator: SendCoordinator,
    private val shareImports: ShareImports,
) : ViewModel() {

    /** The Send format setting: what a convertible format (EPUB, PDF, TXT) does unless the Add book sheet overrides it. */
    val sendFormatSetting: StateFlow<app.pagedrop.data.SendFormatSetting> = sendFormatSettings.format

    /** True until the user has said where they read (or picked a Send format): the Add book sheet asks once. */
    val askWhereYouRead: StateFlow<Boolean> = sendFormatSettings.askWhereYouRead

    /** "Where do you read?" answered: KOReader keeps books as they are, the home screen converts them. */
    fun answerWhereYouRead(inKoreader: Boolean) = sendFormatSettings.answerWhereYouRead(inKoreader)

    /** Added a book without answering: the default in use is kept and the question isn't asked again. */
    fun skipWhereYouRead() = sendFormatSettings.skipWhereYouRead()

    /** A single file shared to PageDrop, waiting for the Add book sheet. */
    val pendingSharedUri: StateFlow<Uri?> = pendingSharedFile.uri

    fun consumeSharedUri(uri: Uri) = pendingSharedFile.consume(uri)

    /** Several files / text shared to PageDrop; the visible Library screen hands them to [importSharedFiles] / [importSharedText]. */
    val pendingSharedFiles: StateFlow<List<Uri>> = pendingSharedFile.files
    val pendingSharedText: StateFlow<String?> = pendingSharedFile.text

    /** A share is being imported (shown like a conversion). */
    val importingShares: StateFlow<Boolean> = shareImports.busy

    /** Finished share imports waiting for the visible Library screen ([showShareImportResult]). */
    val shareImportResults: StateFlow<List<ShareImportResult>> = shareImports.results


    val uiState: StateFlow<LibraryUiState> = bookRepository
        .getBooks()
        .map<List<Book>, LibraryUiState>(::Success)
        .catch { emit(Error(it)) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Loading)

    /** Books of the running send (or of the failed one until its result is dismissed). Owned by [SendCoordinator]. */
    val transferQueue: StateFlow<List<Book>> = sendCoordinator.transferQueue

    private val _isConverting = MutableStateFlow(false)
    val isConverting: StateFlow<Boolean> = _isConverting.asStateFlow()

    private val _conversionError = MutableStateFlow<String?>(null)
    val conversionError: StateFlow<String?> = _conversionError.asStateFlow()

    // ── SFTP Transfer State ──

    sealed interface TransferState {
        object Idle : TransferState
        /** A send is running; [progress] says which step and, while copying, how far. */
        data class Progress(val progress: SendProgress) : TransferState
        /**
         * @property message technical detail (shown only on request).
         * @property isConnectionProblem the Kindle couldn't be reached or refused the login: offer Connection settings.
         * @property cause what failed, for [app.pagedrop.ui.connection.ConnectionHints].
         */
        data class Error(
            val message: String,
            val isConnectionProblem: Boolean = false,
            val cause: Throwable? = null,
        ) : TransferState
    }

    /**
     * A send that failed and what the user can do about it: [retrySend] sends the same [books] again,
     * [dismissSendFailure] closes it. Kept as state so the explanation survives a tab switch.
     * @property port the port that was used, so connection advice fits USBNetwork or KOReader.
     * @property hasPhoneKey this phone uses key login (changes the advice for a rejected login).
     */
    data class SendFailure(
        val error: TransferState.Error,
        val books: List<Book>,
        val port: Int,
        val hasPhoneKey: Boolean = false,
    )

    /** Sends run in [SendCoordinator], so they outlive this screen; a re-created ViewModel sees them as they are. */
    val transferState: StateFlow<TransferState> = sendCoordinator.transferState

    /** One-shot results for the library UI; buffered so nothing is lost while the tab is away. */
    sealed interface LibraryEvent {
        data class Message(val text: String) : LibraryEvent
        data object TransferSucceeded : LibraryEvent
        data class ConvertedCopyAdded(val originalBookId: Int) : LibraryEvent
    }

    /** The last send that failed, until the user retries or closes it (even if it failed while the app was closed). */
    val sendFailure: StateFlow<SendFailure?> = sendCoordinator.sendFailure

    private val _sharedToSend = MutableStateFlow<List<Book>>(emptyList())
    /** Books just added from a share of several files (or a note): the Library asks whether to send them. */
    val sharedToSend: StateFlow<List<Book>> = _sharedToSend.asStateFlow()

    private val _events = Channel<LibraryEvent>(Channel.BUFFERED)
    val events: Flow<LibraryEvent> = _events.receiveAsFlow()

    /** Books of the transfer that is running right now (empty when idle). */
    val sendingIds: StateFlow<Set<Int>> = sendCoordinator.sendingIds

    /** Books whose last send failed; cleared when they are sent. */
    val failedIds: StateFlow<Set<Int>> = sendCoordinator.failedIds

    // ── Kindle reachability (lightweight TCP check for the library status chip) ──

    private val _kindleStatus = MutableStateFlow(initialKindleStatus())
    val kindleStatus: StateFlow<KindleStatus> = _kindleStatus.asStateFlow()

    /** Replaceable in tests; true when something accepts TCP connections on host:port. */
    internal var reachabilityCheck: suspend (String, Int) -> Boolean = ::canConnectTcp

    /** Dispatchers for blocking and CPU work; tests replace them with their test dispatcher (here and for sends). */
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        set(value) { field = value; sendCoordinator.ioDispatcher = value }
    internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
        set(value) { field = value; sendCoordinator.defaultDispatcher = value }

    /** Connection test for the Connection screen; replaceable in tests so no real sockets are opened. */
    internal var sftpTestConnection: suspend (String, Int, String, String) -> Result<Unit> =
        { host, port, user, pass -> KindleSftpClient.testConnection(host, port, user, pass) }
        set(value) { field = value; sendCoordinator.sftpTestConnection = value }

    /** The copy itself, run by [SendCoordinator]; kept here as a pass-through seam for tests. */
    internal var sftpTransfer: suspend (
        List<Book>, String, Int, String, String, List<String>, Boolean, Map<Int, ByteArray>, (SendProgress) -> Unit,
    ) -> Result<Unit>
        get() = sendCoordinator.sftpTransfer
        set(value) { sendCoordinator.sftpTransfer = value }

    private fun initialKindleStatus(): KindleStatus =
        if (kindleSettings.host.isBlank()) KindleStatus.NotConfigured else KindleStatus.Checking

    /** Re-reads the saved connection settings and probes the Kindle. Call on resume. */
    fun refreshKindleStatus() {
        reloadSettings()
        val host = kindleSettings.host.trim()
        if (host.isBlank()) {
            _kindleStatus.value = KindleStatus.NotConfigured
            return
        }
        val port = kindleSettings.port
        _kindleStatus.value = KindleStatus.Checking
        viewModelScope.launch {
            val reachable = try {
                reachabilityCheck(host, port)
            } catch (_: Exception) {
                false
            }
            _kindleStatus.value = if (reachable) KindleStatus.Online else KindleStatus.Offline
        }
    }

    /** Pulls host/port/credentials back from [KindleSettings], which Settings may have changed. */
    private fun reloadSettings() {
        _kindleIp.value = kindleSettings.host
        _kindlePort.value = kindleSettings.port.toString()
        _kindleUsername.value = kindleSettings.username
        loadPassword()
        _kindleDirectories.value = kindleSettings.targetDirectories
        _kindleDirectory.value = kindleSettings.targetDirectory
        _triggerRescan.value = kindleSettings.triggerRescan
    }

    // ── Connection Test State ──

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection: StateFlow<Boolean> = _isTestingConnection.asStateFlow()

    private val _connectionTestResult = MutableStateFlow<Result<Unit>?>(null)
    val connectionTestResult: StateFlow<Result<Unit>?> = _connectionTestResult.asStateFlow()

    // ── Settings States (backed by KindleSettings SharedPreferences) ──

    private val _kindleIp = MutableStateFlow(kindleSettings.host)
    val kindleIp: StateFlow<String> = _kindleIp.asStateFlow()

    private val _kindlePort = MutableStateFlow(kindleSettings.port.toString())
    val kindlePort: StateFlow<String> = _kindlePort.asStateFlow()

    private val _kindleUsername = MutableStateFlow(kindleSettings.username)
    val kindleUsername: StateFlow<String> = _kindleUsername.asStateFlow()

    // Starts empty: decrypting the password needs the Keystore, which must not run on the main thread.
    private val _kindlePassword = MutableStateFlow("")
    val kindlePassword: StateFlow<String> = _kindlePassword.asStateFlow()

    private var passwordLoad: kotlinx.coroutines.Job? = null
    @Volatile private var passwordEdited = false

    private fun loadPassword() {
        passwordLoad = viewModelScope.launch {
            val saved = withContext(ioDispatcher) { kindleSettings.password }
            if (!passwordEdited) _kindlePassword.value = saved
        }
    }

    /** Whether this phone has a login key for the Kindle; replaceable in tests. Blocking (Keystore). */
    internal var hasPhoneKeyFn: () -> Boolean
        get() = sendCoordinator.hasPhoneKeyFn
        set(value) { sendCoordinator.hasPhoneKeyFn = value }

    /** Adds shared files to the library; replaceable in tests. */
    internal var addSharedFilesFn: suspend (List<Uri>) -> ShareHandler.ShareResult = { uris ->
        ShareHandler.addSharedFiles(uris, appContext, bookRepository, sendFormatSettings.format.value)
    }

    /** Copies shared files into the cache while they can still be read; replaceable in tests. */
    internal var copySharedFn: suspend (List<Uri>) -> SharedCopies = { uris -> ShareHandler.copyToCache(appContext, uris) }

    /** Saves shared text as a note; replaceable in tests. */
    internal var addSharedTextFn: suspend (String) -> Book? = { text ->
        ShareHandler.addSharedText(text, appContext, bookRepository)
    }

    init {
        loadPassword()
        // Sends finish in the coordinator; tell the open Library how it went.
        viewModelScope.launch {
            sendCoordinator.finished.collect { done ->
                when (done.kindleReachable) {
                    true -> _kindleStatus.value = KindleStatus.Online
                    false -> _kindleStatus.value = KindleStatus.Offline
                    null -> Unit
                }
                if (done.success && done.job.kind == SendKind.LIBRARY) _events.trySend(LibraryEvent.TransferSucceeded)
            }
        }
        // Books saved from the Kindle before covers were picked up: take the cover stored inside the file.
        viewModelScope.launch {
            runCatching { withContext(ioDispatcher) { bookRepository.fillMissingCoversFromFiles() } }
            runCatching { withContext(ioDispatcher) { readCoverSearchTried() } }.onSuccess { _coverSearchTried.value = it }
        }
    }

    private val _coverSearchTried = MutableStateFlow<Set<Int>>(emptySet())
    /** Books already looked up online without finding a cover; the library doesn't offer them again. */
    val coverSearchTried: StateFlow<Set<Int>> = _coverSearchTried.asStateFlow()

    private val _findingCovers = MutableStateFlow(false)
    val findingCovers: StateFlow<Boolean> = _findingCovers.asStateFlow()

    private fun coverPrefs() = appContext.getSharedPreferences("library_covers", Context.MODE_PRIVATE)

    private fun readCoverSearchTried(): Set<Int> =
        coverPrefs().getStringSet(KEY_COVER_TRIED, emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()

    /** Looks up covers online for books without one, then reports how it went. */
    fun findMissingCovers() {
        if (_findingCovers.value) return
        viewModelScope.launch {
            _findingCovers.value = true
            try {
                val results = withContext(ioDispatcher) { bookRepository.findMissingCoversOnline(_coverSearchTried.value) }
                val found = results.count { it.second }
                val tried = _coverSearchTried.value + results.filterNot { it.second }.map { it.first }
                _coverSearchTried.value = tried
                runCatching {
                    withContext(ioDispatcher) { coverPrefs().edit().putStringSet(KEY_COVER_TRIED, tried.map { it.toString() }.toSet()).apply() }
                }
                val text = when {
                    results.isEmpty() -> "Every book already has a cover"
                    found == 0 -> "Couldn't find covers online for these books"
                    found == results.size -> if (found == 1) "Found a cover" else "Found covers for all $found books"
                    else -> "Found covers for $found of ${results.size} books"
                }
                _events.send(LibraryEvent.Message(text))
            } finally {
                _findingCovers.value = false
            }
        }
    }

    private val _kindleDirectory = MutableStateFlow(kindleSettings.targetDirectory)
    val kindleDirectory: StateFlow<String> = _kindleDirectory.asStateFlow()

    private val _kindleDirectories = MutableStateFlow(kindleSettings.targetDirectories)
    val kindleDirectories: StateFlow<List<String>> = _kindleDirectories.asStateFlow()

    private val _triggerRescan = MutableStateFlow(kindleSettings.triggerRescan)
    val triggerRescan: StateFlow<Boolean> = _triggerRescan.asStateFlow()

    val isServerConversionAvailable: Boolean
        get() = pageDropApiClient?.isAvailable == true

    /** Whether the user has already answered the first-upload notice (so the sheet may say "by the server"). */
    val isUploadNoticeAnswered: Boolean
        get() = pageDropApiClient?.uploadNoticeAnswered == true

    /** Asked before any request to the server (even sign-in); false means nothing may leave the phone. Replaceable in tests. */
    internal var confirmUploadFn: suspend () -> Boolean = { pageDropApiClient?.confirmUpload() == true }

    /** The only place a book/cover is sent to the server from this screen; reached only after [confirmUploadFn]. Replaceable in tests. */
    internal var serverConvertFn: suspend (Context, Uri, String?, String?, String, String?) -> PageDropApiClient.PreparedArtifact =
        { context, uri, title, author, format, coverPath ->
            val server = pageDropApiClient
                ?: throw IllegalStateException("PageDrop conversion service is unavailable")
            val connection = server.testConnection()
            if (connection.isFailure) throw connection.exceptionOrNull()!!
            server.convertUriToLocalArtifact(
                uri = uri,
                outputDir = File(context.filesDir, "server-conversions"),
                title = title,
                author = author,
                targetFormat = format,
                coverUri = coverPath?.let { Uri.fromFile(File(it)) },
                coverUrl = null,
            ) ?: throw IllegalStateException("The PageDrop conversion service could not convert this file")
        }

    internal var sourceFormatFn: (Context, Uri) -> String = { context, uri ->
        DefaultBookRepository.detectFormat(
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val col = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (col >= 0 && c.moveToFirst()) c.getString(col) else null
            } ?: uri.lastPathSegment.orEmpty()
        )
    }

    /**
     * @property best confident top match (safe to pre-fill, the user still confirms); null for weak matches.
     * @property auto true when the lookup started by itself (sheet opened), false for "Find details".
     * @property offlineNote the automatic lookup could not run because the phone is offline.
     * @property searched a lookup has finished (with or without results).
     */
    data class MetadataLookupState(
        val isSearching: Boolean = false,
        val candidates: List<BookMetadataCandidate> = emptyList(),
        val best: BookMetadataCandidate? = null,
        val error: String? = null,
        val auto: Boolean = false,
        val offlineNote: Boolean = false,
        val searched: Boolean = false,
        /** What the file itself (or the catalogs) suggested for the open sheet; null for manual searches. */
        val suggestion: Suggestion? = null,
        /** Cover read from the file, saved as a pending cover; the default when no other cover is chosen. */
        val embeddedCoverPath: String? = null,
    )

    private val _metadataLookupState = MutableStateFlow(MetadataLookupState())
    val metadataLookupState: StateFlow<MetadataLookupState> = _metadataLookupState.asStateFlow()

    private var lookupJob: Job? = null

    /** Replaceable in tests. */
    internal var lookupFn: suspend (String, String) -> MetadataLookupResult = { t, a -> BookMetadataLookup.lookup(t, a) }
    internal var fetchCoverFn: suspend (String) -> ByteArray? = { BookMetadataLookup.fetchCover(it) }
    internal var suggestFn: suspend (File, String, String) -> Suggestion =
        { file, format, name -> MetadataSuggester.suggest(file, format, name) }
    internal var copyToCacheFn: suspend (Context, Uri) -> File? = { c, u -> MetadataSuggester.copyToCache(c, u) }
    internal var coversDir: () -> File = { File(appContext.filesDir, "covers") }

    /**
     * Extra choices made in the Add book sheet. Blank/null values keep whatever the import
     * detected; [sendAfterAdd] queues the new book for the Kindle as soon as it is saved.
     */
    data class AddOptions(
        val title: String? = null,
        val author: String? = null,
        val coverUri: Uri? = null,
        val coverUrl: String? = null,
        val sendAfterAdd: Boolean = false,
        /** Set when this is a converted copy of a library book, so the UI can offer to remove it. */
        val originalBookId: Int? = null,
        /**
         * Whether to write title/author/cover into the file (and rename it). False keeps the file byte for byte and
         * stores the details in the library entry only.
         */
        val embedMetadata: Boolean = true,
    )

    // Confirmed adds run in the app scope (shareImports.run): closing the screen right after "Add" doesn't cancel them.
    fun addBook(context: Context, uri: Uri, options: AddOptions = AddOptions()) {
        shareImports.run {
            try {
                val cover = resolveCover(options.coverUri, options.coverUrl)
                val book = bookRepository.addBookWithMetadata(appContext, uri, options.title, options.author, cover, options.embedMetadata)
                completeAdd(book, options)
            } catch (e: Exception) {
                _conversionError.value = e.localizedMessage ?: "Could not add this book"
            }
        }
    }

    /**
     * Carries out what the Add book sheet decided. Keeping the file as is ([AddDecision.convert] false)
     * never converts and never reaches the server or its consent prompt.
     */
    internal fun confirmAdd(
        context: Context,
        pending: PendingAdd,
        decision: AddDecision,
        coverUri: Uri?,
    ) {
        val options = AddOptions(
            title = decision.title,
            author = decision.author,
            coverUri = coverUri,
            coverUrl = decision.coverUrl,
            sendAfterAdd = decision.sendToKindle,
            originalBookId = pending.originalBookId,
            // Kept as is: only the user's own edits may touch the file. Kindle-native files keep embedding.
            embedMetadata = decision.userEdited || SendFormatDecision.isKindleNative(pending.format),
        )
        when {
            !decision.convert -> addBook(context, pending.uri, options)
            isServerConversionAvailable -> addBookWithServerConversion(
                context = context,
                uri = pending.uri,
                outputTitle = decision.title ?: pending.initialTitle,
                outputAuthor = decision.author ?: pending.initialAuthor.ifBlank { "Unknown Author" },
                targetFormat = decision.serverFormat.lowercase(),
                coverUri = coverUri,
                coverUrl = decision.coverUrl,
                sendAfterAdd = decision.sendToKindle,
                originalBookId = pending.originalBookId,
            )
            else -> addBookWithConversion(context, pending.uri, decision.title, options)
        }
    }

    fun addBookWithConversion(
        context: Context,
        uri: Uri,
        outputTitle: String? = null,
        options: AddOptions = AddOptions(),
    ) {
        shareImports.run {
            _isConverting.value = true
            _conversionError.value = null
            try {
                val cover = resolveCover(options.coverUri, options.coverUrl)
                val title = outputTitle?.takeIf { it.isNotBlank() } ?: options.title
                val book = bookRepository.convertAndAddBookWithMetadata(appContext, uri, title, options.author, cover)
                completeAdd(book, options)
            } catch (e: Exception) {
                _conversionError.value = e.localizedMessage ?: "Conversion failed"
            } finally {
                _isConverting.value = false
            }
        }
    }

    fun addBookWithServerConversion(
        context: Context,
        uri: Uri,
        outputTitle: String? = null,
        outputAuthor: String? = null,
        targetFormat: String = "mobi",
        coverUri: Uri? = null,
        coverUrl: String? = null,
        sendAfterAdd: Boolean = false,
        originalBookId: Int? = null,
    ) {
        viewModelScope.launch {
            _isConverting.value = true
            _conversionError.value = null
            // Consent comes before any network request (sign-in, connection test, book or cover upload).
            val mayUpload = try {
                confirmUploadFn()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!mayUpload) {
                try {
                    convertWithoutServer(context, uri, outputTitle, outputAuthor, targetFormat, coverUri, coverUrl, sendAfterAdd, originalBookId)
                } finally {
                    _isConverting.value = false
                }
                return@launch
            }
            // Fetch the cover once; the server and the final applyMetadata both use this file.
            val cover = resolveCover(coverUri, coverUrl)
            try {
                val prepared = serverConvertFn(context, uri, outputTitle, outputAuthor, targetFormat, cover)

                val book = Book(
                    title = prepared.title,
                    author = prepared.author,
                    fileName = prepared.file.name,
                    filePath = prepared.file.absolutePath,
                    format = prepared.format,
                    fileSize = prepared.file.length(),
                    coverPath = prepared.coverFile?.absolutePath
                )
                val id = bookRepository.addBookFromFile(book)
                var saved = book.copy(uid = id.toInt())
                val chosenAuthor = outputAuthor?.takeIf { it.isNotBlank() && !BookNameCleaner.isPlaceholderAuthor(it) }
                if (!outputTitle.isNullOrBlank() || chosenAuthor != null || cover != null) {
                    try {
                        saved = bookRepository.applyMetadata(
                            saved,
                            outputTitle?.takeIf { it.isNotBlank() } ?: saved.title,
                            chosenAuthor ?: saved.author,
                            cover ?: saved.coverPath,
                        )
                    } catch (e: Exception) {
                        Log.w("BookViewModel", "Could not apply metadata to server result: ${e.message}")
                    }
                }
                originalBookId?.let { _events.trySend(LibraryEvent.ConvertedCopyAdded(it)) }
                if (sendAfterAdd) sendBooks(listOf(saved))
            } catch (e: Exception) {
                Log.w("BookViewModel", "Server conversion failed: ${e.message}")
                val sourceFormat = sourceFormatFn(context, uri)
                if (targetFormat.equals("mobi", ignoreCase = true) && BookConverter.canConvert(sourceFormat)) {
                    // The phone's own converter makes MOBI too; use it rather than losing the book.
                    _events.trySend(LibraryEvent.Message("Conversion server unavailable — converting on this phone instead"))
                    try {
                        val book = bookRepository.convertAndAddBookWithMetadata(context, uri, outputTitle, outputAuthor, cover)
                        completeAdd(
                            book,
                            AddOptions(sendAfterAdd = sendAfterAdd, originalBookId = originalBookId),
                        )
                    } catch (local: Exception) {
                        _conversionError.value = local.localizedMessage ?: "Conversion failed"
                    }
                } else {
                    _conversionError.value = e.localizedMessage ?: "Server conversion failed"
                }
            } finally {
                _isConverting.value = false
            }
        }
    }

    /** The user kept everything on the phone: MOBI is made here; server-only formats are not uploaded. */
    private suspend fun convertWithoutServer(
        context: Context,
        uri: Uri,
        outputTitle: String?,
        outputAuthor: String?,
        targetFormat: String,
        coverUri: Uri?,
        coverUrl: String?,
        sendAfterAdd: Boolean,
        originalBookId: Int?,
    ) {
        if (!targetFormat.equals("mobi", ignoreCase = true) || !BookConverter.canConvert(sourceFormatFn(context, uri))) {
            _events.trySend(LibraryEvent.Message("Server conversion is off — choose MOBI to convert on this phone"))
            return
        }
        try {
            val cover = resolveCover(coverUri, coverUrl)
            val book = bookRepository.convertAndAddBookWithMetadata(context, uri, outputTitle, outputAuthor, cover)
            completeAdd(book, AddOptions(sendAfterAdd = sendAfterAdd, originalBookId = originalBookId))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _conversionError.value = e.localizedMessage ?: "Conversion failed"
        }
    }

    /** Metadata is already in the saved [book]; offer "remove original" and optionally send it. */
    private fun completeAdd(book: Book, options: AddOptions) {
        options.originalBookId?.let { _events.trySend(LibraryEvent.ConvertedCopyAdded(it)) }
        if (options.sendAfterAdd) sendBooks(listOf(book))
    }

    fun clearConversionError() {
        _conversionError.value = null
    }

    /** The user pressed "Find details". */
    fun searchBookMetadata(title: String, author: String) = startLookup(title, author, auto = false)

    /**
     * Sheet opened for a picked/shared file: read what the file itself says (then the catalogs) and
     * offer it. Never applies anything; the form decides what is safe to pre-fill.
     */
    fun suggestForUri(uri: Uri, displayName: String, format: String) =
        suggestForCopy({ copyToCacheFn(appContext, uri) }, displayName, format)

    internal fun suggestForCopy(copy: suspend () -> File?, displayName: String, format: String) = launchLookup(auto = true) {
        val file = try {
            withContext(ioDispatcher) { copy() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (file == null) {
            MetadataLookupState(auto = true, searched = true)
        } else {
            try {
                suggestionState(runSuggest(file, format, displayName))
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) { file.delete() }
            }
        }
    }

    /** Edit sheet for a book with missing details: same suggestion, straight from the stored file. */
    fun suggestForBook(book: Book) = launchLookup(auto = true) {
        suggestionState(runSuggest(File(book.filePath), book.format, book.fileName))
    }

    private suspend fun runSuggest(file: File, format: String, displayName: String): Suggestion =
        try {
            suggestFn(file, format, displayName).also {
                Log.d("BookViewModel", "Suggestion for $displayName: source=${it.source} title=${it.title} author=${it.author} candidates=${it.candidates.size} queries=${it.queriesTried} unavailable=${it.unavailable}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("BookViewModel", "Suggestion failed: ${e.javaClass.simpleName}")
            Suggestion(title = null, author = null, source = Suggestion.Source.FILENAME, unavailable = true, message = e.message)
        }

    private suspend fun suggestionState(s: Suggestion): MetadataLookupState {
        val coverPath = s.coverBytes?.takeIf { it.isNotEmpty() }?.let { bytes ->
            withContext(ioDispatcher) {
                try {
                    val dir = coversDir().apply { mkdirs() }
                    File(dir, "pending_${System.currentTimeMillis()}.jpg").also { it.writeBytes(bytes) }.absolutePath
                } catch (_: IOException) {
                    null
                }
            }
        }
        return MetadataLookupState(
            candidates = s.candidates, best = s.best, auto = true, offlineNote = s.offline,
            searched = true, suggestion = s, embeddedCoverPath = coverPath,
        )
    }

    private fun startLookup(title: String, author: String, auto: Boolean) = launchLookup(auto) {
        val result = try {
            lookupFn(title, author)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            MetadataLookupResult.Unavailable(offline = false, message = e.message.orEmpty())
        }
        lookupStateFor(result, auto)
    }

    private fun launchLookup(auto: Boolean, block: suspend () -> MetadataLookupState) {
        lookupJob?.cancel()
        val keepCover = _metadataLookupState.value.embeddedCoverPath
        _metadataLookupState.value = MetadataLookupState(isSearching = true, auto = auto, embeddedCoverPath = keepCover)
        lookupJob = viewModelScope.launch {
            val state = block()
            _metadataLookupState.value =
                if (state.embeddedCoverPath == null) state.copy(embeddedCoverPath = keepCover) else state
        }
    }

    fun clearMetadataLookup() {
        lookupJob?.cancel()
        _metadataLookupState.value = MetadataLookupState()
    }

    /** Saves edits to the database and into the file itself; the library card updates from Room. */
    fun updateBookMetadata(
        book: Book,
        title: String,
        author: String,
        coverUri: Uri? = null,
        coverUrl: String? = null,
    ) {
        viewModelScope.launch {
            try {
                val coverPath = resolveCover(coverUri, coverUrl, "metadata_${book.uid}") ?: book.coverPath
                bookRepository.applyMetadata(book, title, author, coverPath)
                _conversionError.value = null
            } catch (error: Exception) {
                _conversionError.value = error.localizedMessage ?: "Could not update book details"
            }
        }
    }

    fun deleteBook(book: Book) = deleteBooks(listOf(book))

    /** Deletes [books] except those a running transfer is sending; those are reported, not removed. */
    fun deleteBooks(books: List<Book>) {
        val busy = sendingIds.value
        val (blocked, deletable) = books.partition { it.uid in busy }
        if (blocked.isNotEmpty()) {
            _events.trySend(LibraryEvent.Message(
                if (blocked.size == 1) "Can't delete a book while it is being sent."
                else "Can't delete books while they are being sent."
            ))
        }
        if (deletable.isEmpty()) return
        viewModelScope.launch {
            sendCoordinator.forget(deletable.map { it.uid }.toSet())
            deletable.forEach { bookRepository.deleteBook(it) }
        }
    }

    /** "Remove original" after a format conversion: deletes the source row and its file. */
    fun removeOriginal(bookId: Int) {
        viewModelScope.launch {
            bookRepository.getBookById(bookId)?.let { deleteBooks(listOf(it)) }
        }
    }

    /**
     * Stores the chosen cover (a picked image or a downloaded match) once, as
     * `filesDir/covers/<prefix>_<ts>.jpg`. Returns null when there is none or it could not be fetched
     * (the user is told; the book is still saved).
     */
    private suspend fun resolveCover(coverUri: Uri?, coverUrl: String?, prefix: String = "pending"): String? {
        if (coverUri == null && coverUrl.isNullOrBlank()) return null
        val path = withContext(ioDispatcher) {
            val dir = coversDir().apply { mkdirs() }
            val file = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
            try {
                val saved = if (coverUri != null) {
                    appContext.contentResolver.openInputStream(coverUri)?.use { input ->
                        file.outputStream().use(input::copyTo)
                        file.length() > 0
                    } ?: false
                } else {
                    fetchCoverFn(coverUrl!!)?.let { file.writeBytes(it); true } ?: false
                }
                if (saved) file.absolutePath else null.also { file.delete() }
            } catch (_: IOException) {
                file.delete()
                null
            }
        }
        if (path == null) _events.trySend(LibraryEvent.Message("Couldn't get that cover — saved without it"))
        return path
    }

    // ── Connection Settings Updates ──

    fun updateKindleIp(value: String) {
        _kindleIp.value = value
        kindleSettings.host = value
    }

    fun updateKindlePort(value: String) {
        _kindlePort.value = value
        val portVal = value.toIntOrNull() ?: 22
        kindleSettings.port = portVal
    }

    fun updateKindleUsername(value: String) {
        _kindleUsername.value = value
        kindleSettings.username = value
    }

    fun updateKindlePassword(value: String) {
        passwordEdited = true
        _kindlePassword.value = value
        viewModelScope.launch(ioDispatcher) { kindleSettings.password = value }
    }

    fun updateKindleDirectory(value: String) {
        _kindleDirectory.value = value
        kindleSettings.targetDirectory = value
        updateKindleDirectories(_kindleDirectories.value.toMutableList().also {
            if (it.isEmpty()) it.add(value) else it[0] = value
        })
    }

    fun updateKindleDirectories(value: List<String>) {
        val normalized = value.map { it.trim() }.filter { it.isNotBlank() }
            .ifEmpty { listOf("/mnt/us/documents") }
        _kindleDirectories.value = normalized
        _kindleDirectory.value = normalized.first()
        kindleSettings.targetDirectories = normalized
    }

    fun updateTriggerRescan(value: Boolean) {
        _triggerRescan.value = value
        kindleSettings.triggerRescan = value
    }

    // ── SFTP Connection Test & Transfer ──

    fun testConnection() {
        viewModelScope.launch {
            _isTestingConnection.value = true
            _connectionTestResult.value = null
            
            val hostVal = _kindleIp.value
            val portVal = _kindlePort.value.toIntOrNull() ?: 22
            val userVal = _kindleUsername.value
            passwordLoad?.join()
            val passVal = _kindlePassword.value

            val result = sftpTestConnection(hostVal, portVal, userVal, passVal)

            _connectionTestResult.value = result
            _isTestingConnection.value = false
        }
    }

    fun clearConnectionTestResult() {
        _connectionTestResult.value = null
    }

    /** Called once the user has seen a transfer result; a failed batch leaves the queue. */
    fun dismissTransferResult() = sendCoordinator.dismissResult()

    /** The user closed the failure explanation without retrying. */
    fun dismissSendFailure() = sendCoordinator.dismissFailure()

    /** "Retry" on a failed send: sends exactly the same books again. */
    fun retrySend() {
        sendCoordinator.retry()?.let(::reportRequest)
    }

    // ── Shared into PageDrop ──

    /** Several shared files: add them all, then ask (via [sharedToSend]) whether to send them. */
    internal fun importSharedFiles(uris: List<Uri>) {
        // Keyed by text: Uri.hashCode isn't usable in local unit tests, and the text identifies the share anyway.
        shareImports.start("files:" + uris.joinToString("\n")) {
            // Copy first, while the share's file access lasts; only then is the share taken off the pending list.
            val copies = copySharedFn(uris)
            pendingSharedFile.consumeFiles(uris)
            try {
                val result = try {
                    addSharedFilesFn(copies.uris)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ShareHandler.ShareResult(emptyList(), listOf("Couldn't add the shared files."))
                }
                ShareImportResult.Files(ShareHandler.ShareResult(result.books, copies.errors + result.errors))
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + ioDispatcher) { copies.cleanUp() }
            }
        }
    }

    /** Shared text: saved as a note, then the same question. */
    internal fun importSharedText(text: String) {
        shareImports.start("text:$text") {
            pendingSharedFile.consumeText(text)
            val book = try {
                addSharedTextFn(text)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            ShareImportResult.Text(book)
        }
    }

    /** The visible Library shows a finished import: errors as messages, then "Send these to your Kindle?". */
    fun showShareImportResult(result: ShareImportResult) {
        shareImports.take(result)
        when (result) {
            is ShareImportResult.Files -> {
                result.result.errors.forEach { _events.trySend(LibraryEvent.Message(it)) }
                if (result.result.books.isNotEmpty()) _sharedToSend.value = result.result.books
            }
            is ShareImportResult.Text ->
                if (result.book == null) _events.trySend(LibraryEvent.Message("Couldn't save the shared text as a note."))
                else _sharedToSend.value = listOf(result.book)
        }
    }

    /** "Send" on the shared-books question. */
    fun sendSharedBooks() {
        val books = _sharedToSend.value
        _sharedToSend.value = emptyList()
        sendBooks(books)
    }

    /** "Just add to library": they are already in the library, nothing more to do. */
    fun keepSharedBooksInLibrary() {
        val count = _sharedToSend.value.size
        _sharedToSend.value = emptyList()
        if (count > 0) _events.trySend(LibraryEvent.Message(if (count == 1) "Added to your library" else "$count books added to your library"))
    }

    /**
     * Starts sending [books] to the Kindle (the single entry point for every send in the Library). The send runs in
     * [SendCoordinator], so it carries on if this screen closes. While a send runs, new requests wait and go next.
     * Progress is in [transferState]; a failure lands in [sendFailure].
     */
    fun sendBooks(books: List<Book>) {
        if (books.isEmpty()) return
        reloadSettings()
        reportRequest(sendCoordinator.send(books, SendKind.LIBRARY))
    }

    private fun reportRequest(request: SendRequest) {
        when (request.result) {
            SendRequestResult.QUEUED -> _events.trySend(LibraryEvent.Message("Will send after the current transfer"))
            SendRequestResult.NOT_CONFIGURED -> _kindleStatus.value = KindleStatus.NotConfigured
            SendRequestResult.STARTED -> Unit
        }
    }
}

internal const val MSG_NO_MATCHES = "No matches found. Check the title or author."
internal const val MSG_OFFLINE = "You're offline — add details by hand or try again when connected."
internal const val MSG_BUSY = "Book search is busy right now. Try again in a minute."

/** Maps a catalog result to what the sheets show. Automatic lookups stay quiet when there is nothing to say. */
internal fun lookupStateFor(result: MetadataLookupResult, auto: Boolean): BookViewModel.MetadataLookupState =
    when (result) {
        is MetadataLookupResult.Matches -> BookViewModel.MetadataLookupState(
            candidates = result.candidates, best = result.best, auto = auto, searched = true,
        )
        MetadataLookupResult.NoMatches -> BookViewModel.MetadataLookupState(
            error = if (auto) null else MSG_NO_MATCHES, auto = auto, searched = true,
        )
        is MetadataLookupResult.Unavailable -> when {
            result.offline && auto -> BookViewModel.MetadataLookupState(offlineNote = true, auto = true, searched = true)
            result.offline -> BookViewModel.MetadataLookupState(error = MSG_OFFLINE, auto = auto, searched = true)
            else -> BookViewModel.MetadataLookupState(error = MSG_BUSY, auto = auto, searched = true)
        }
    }

/** True when an online lookup is likely to improve this title/author (file-name titles, no real author). */
internal fun shouldAutoLookup(title: String, author: String?): Boolean =
    title.isNotBlank() && (author.isNullOrBlank() || BookNameCleaner.isMissingMetadata(title, author))

/** Result of the quick reachability probe shown as the status chip in the library. */
enum class KindleStatus { NotConfigured, Checking, Online, Offline }

private const val KINDLE_PROBE_TIMEOUT_MS = 2000

private suspend fun canConnectTcp(host: String, port: Int): Boolean = withContext(Dispatchers.IO) {
    try {
        Socket().use { it.connect(InetSocketAddress(host, port), KINDLE_PROBE_TIMEOUT_MS) }
        true
    } catch (_: Exception) {
        false
    }
}

sealed interface LibraryUiState {
    object Loading : LibraryUiState
    data class Error(val throwable: Throwable) : LibraryUiState
    data class Success(val data: List<Book>) : LibraryUiState
}
