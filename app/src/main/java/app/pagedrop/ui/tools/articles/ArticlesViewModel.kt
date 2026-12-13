package app.pagedrop.ui.tools.articles

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.BookRepository
import app.pagedrop.data.KindleSettings
import app.pagedrop.data.local.database.Book
import app.pagedrop.server.PageDropApiClient
import app.pagedrop.share.PendingSharedFile
import app.pagedrop.tools.articles.ArticleExtractor
import app.pagedrop.tools.articles.ArticleMobiConverter
import app.pagedrop.transfer.service.SendCoordinator
import app.pagedrop.transfer.service.SendJob
import app.pagedrop.transfer.service.SendKind
import app.pagedrop.transfer.service.SendOutcome
import app.pagedrop.transfer.service.SendRequestResult
import app.pagedrop.ui.book.BookViewModel
import app.pagedrop.ui.tools.ExtrasErrors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class ArticlesViewModel @Inject constructor(
    application: Application,
    private val kindleSettings: KindleSettings,
    private val bookRepository: BookRepository,
    private val pageDropApiClient: PageDropApiClient,
    private val pendingShare: PendingSharedFile,
    private val sendCoordinator: SendCoordinator,
) : AndroidViewModel(application) {

    data class ArticlesState(
        val isProcessing: Boolean = false,
        val progressMessage: String = "Extracting...",
        val extractedArticle: ArticleExtractor.ExtractedArticle? = null,
        val error: String? = null,
        val success: String? = null,
    )

    private val _state = MutableStateFlow(ArticlesState())
    val state: StateFlow<ArticlesState> = _state.asStateFlow()

    /** The article send this screen is following; picked up again if the screen was closed and reopened. */
    private val articleJobId = MutableStateFlow(sendCoordinator.latestJobId(SendKind.ARTICLE))

    init {
        // The send itself runs in SendCoordinator (it outlives this screen); show where it is.
        viewModelScope.launch {
            combine(articleJobId, sendCoordinator.jobs, sendCoordinator.transferState, sendCoordinator.outcomes) { id, jobs, transfer, outcomes ->
                id?.let { sendStatus(it, jobs, transfer, outcomes) }
            }.collect { status -> status?.let(::show) }
        }
    }

    /**
     * A link shared from another app. The screen collects it only while it is visible, so an older PageDrop window
     * in the background never takes a link meant for the one on screen.
     */
    val pendingSharedLink: StateFlow<String?> = pendingShare.link

    /** The screen has put the shared link into its field. */
    fun takeSharedLink(url: String) {
        pendingShare.consumeLink(url)
        _state.update { it.copy(error = null, success = null) }
    }

    fun extractAndSend(url: String) {
        viewModelScope.launch {
            if (!kindleSettings.isConfigured) {
                _state.update { it.copy(isProcessing = false, error = ExtrasErrors.NO_KINDLE, success = null) }
                return@launch
            }
            _state.update { it.copy(isProcessing = true, progressMessage = "Extracting...", error = null, success = null) }
            val app = getApplication<Application>()
            val articlesDir = File(app.filesDir, "articles")
            articlesDir.mkdirs()

            // The link only goes to the server after the first-upload notice; "keep on phone" extracts locally.
            if (pageDropApiClient.isAvailable && pageDropApiClient.confirmUpload()) {
                _state.update { it.copy(progressMessage = "Making a Kindle book on the PageDrop server...") }
                val prepared = pageDropApiClient.convertArticleWithConsent(url, articlesDir)
                if (prepared != null) {
                    sendPreparedArticle(prepared)
                    return@launch
                }
                _state.update { it.copy(progressMessage = "Server unavailable, extracting locally...") }
            }

            // Step 1: Extract article
            val extractResult = ArticleExtractor.extract(url)
            if (extractResult.isFailure) {
                _state.update {
                    it.copy(
                        isProcessing = false,
                        error = "Couldn't read an article from that link. Check the link and this phone's internet connection."
                    )
                }
                return@launch
            }

            val article = extractResult.getOrThrow()
            _state.update { it.copy(extractedArticle = article, progressMessage = "Making a Kindle book...") }

            // Step 2: Convert to MOBI
            val safeName = article.title.replace(Regex("[^a-zA-Z0-9\\s-]"), "").trim().take(50).ifBlank { "article" }
            val mobiFile = File(articlesDir, "${safeName}.mobi")

            val converted = ArticleMobiConverter.convertArticleToMobi(article, mobiFile)
            if (!converted) {
                _state.update { it.copy(isProcessing = false, error = "Couldn't turn the article into a Kindle book.") }
                return@launch
            }

            _state.update { it.copy(progressMessage = "Sending to Kindle...") }

            val book = Book(
                title = article.title,
                author = article.author ?: (article.siteName ?: "Unknown Author"),
                fileName = mobiFile.name,
                filePath = mobiFile.absolutePath,
                format = "MOBI",
                fileSize = mobiFile.length()
            )

            val bookId = bookRepository.addBookFromFile(book)
            startSend(book.copy(uid = bookId.toInt()))
        }
    }

    private suspend fun sendPreparedArticle(prepared: PageDropApiClient.PreparedArtifact) {
        _state.update { it.copy(progressMessage = "Sending to Kindle...") }
        val book = Book(
            title = prepared.title,
            author = prepared.author,
            fileName = prepared.file.name,
            filePath = prepared.file.absolutePath,
            format = prepared.format,
            fileSize = prepared.file.length(),
            coverPath = prepared.coverFile?.absolutePath
        )
        val bookId = bookRepository.addBookFromFile(book)
        startSend(book.copy(uid = bookId.toInt()))
    }

    /** Hands the article to the shared send queue: it waits for any Library send and carries on if this screen closes. */
    private fun startSend(book: Book) {
        val request = sendCoordinator.send(listOf(book), SendKind.ARTICLE)
        if (request.result == SendRequestResult.NOT_CONFIGURED || request.jobId == null) {
            _state.update { it.copy(isProcessing = false, error = ExtrasErrors.NO_KINDLE) }
            return
        }
        articleJobId.value = request.jobId
    }

    private sealed interface SendStatus {
        data class Running(val message: String) : SendStatus
        data class Sent(val jobId: String, val title: String) : SendStatus
        data class Failed(val jobId: String, val cause: Throwable?, val port: Int) : SendStatus
    }

    private fun sendStatus(
        id: String,
        jobs: List<SendJob>,
        transfer: BookViewModel.TransferState,
        outcomes: Map<String, SendOutcome>,
    ): SendStatus? {
        val index = jobs.indexOfFirst { it.id == id }
        if (index == 0) {
            val progress = (transfer as? BookViewModel.TransferState.Progress)?.progress
            return SendStatus.Running(progress?.describe() ?: "Sending to Kindle...")
        }
        if (index > 0) return SendStatus.Running("Waiting for the current send to finish...")
        return when (val outcome = outcomes[id]) {
            is SendOutcome.Sent -> SendStatus.Sent(id, outcome.job.books.firstOrNull()?.title.orEmpty())
            is SendOutcome.Failed -> SendStatus.Failed(id, outcome.failure.error.cause, outcome.failure.port)
            null -> null
        }
    }

    private fun show(status: SendStatus) {
        when (status) {
            is SendStatus.Running -> _state.update { it.copy(isProcessing = true, progressMessage = status.message, error = null, success = null) }
            is SendStatus.Sent -> {
                _state.update { it.copy(isProcessing = false, extractedArticle = null, success = "\"${status.title}\" sent to Kindle") }
                finishFollowing(status.jobId)
            }
            is SendStatus.Failed -> {
                _state.update { it.copy(isProcessing = false, error = ExtrasErrors.kindle(status.cause, status.port, "Couldn't send the article")) }
                finishFollowing(status.jobId)
            }
        }
    }

    /** The result is on screen now; a later visit to this screen doesn't show it again. */
    private fun finishFollowing(jobId: String) {
        sendCoordinator.acknowledge(jobId)
        articleJobId.compareAndSet(jobId, null)
    }
}
