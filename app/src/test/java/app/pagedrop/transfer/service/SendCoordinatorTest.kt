package app.pagedrop.transfer.service

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.lifecycle.viewModelScope
import app.pagedrop.data.BookRepository
import app.pagedrop.data.KindleSettings
import app.pagedrop.data.NullSharedPreferences
import app.pagedrop.data.SendFormatSettings
import app.pagedrop.data.local.database.Book
import app.pagedrop.share.PendingSharedFile
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.transfer.sftp.SendStep
import app.pagedrop.ui.book.BookViewModel
import app.pagedrop.ui.book.BookViewModel.TransferState
import app.pagedrop.ui.book.sendFailureText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SendCoordinatorTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val repo = RecordingRepository()
    private val settings = KindleSettings().apply { host = "192.168.1.50" }
    private val notifier = RecordingNotifier()
    private val viewModels = mutableListOf<BookViewModel>()

    /** Transfers seen, in order; [inFlight] catches two running at once. */
    private val sent = mutableListOf<List<Int>>()
    private var inFlight = 0
    private var maxInFlight = 0

    /** Saved waiting list, shared by coordinators in one test as it would be across a process restart. */
    private val prefs = NullSharedPreferences()

    private fun coordinator(scheduler: ((SendCoordinator) -> SendScheduler)? = null): SendCoordinator {
        val c = if (scheduler == null) SendCoordinator.inProcess(repo, settings, scope, notifier, SendJobStore(prefs))
        else SendCoordinator(repo, settings, scope, notifier, SendJobStore(prefs), scheduler)
        return c.apply {
            ioDispatcher = dispatcher
            defaultDispatcher = dispatcher
            hasPhoneKeyFn = { false }
            sftpTestConnection = { _, _, _, _ -> Result.success(Unit) }
            sftpTransfer = { books, _, _, _, _, _, _, _, _ -> record(books); Result.success(Unit) }
        }
    }

    private fun record(books: List<Book>) {
        sent += books.map { it.uid }
    }

    /** A transfer that waits for [gate], so a test can act while it runs. */
    private fun SendCoordinator.blockingTransfer(gate: CompletableDeferred<Result<Unit>>) {
        sftpTransfer = { books, _, _, _, _, _, _, _, progress ->
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            record(books)
            progress(SendProgress(SendStep.Sending, 0, books.size, books.first().title, 10, 100))
            val result = gate.await()
            inFlight--
            result
        }
    }

    private fun viewModel(c: SendCoordinator) = BookViewModel(
        ContextWrapper(null), repo, settings, null, PendingSharedFile(), SendFormatSettings(NullSharedPreferences()), c,
        app.pagedrop.share.ShareImports(scope),
    ).also {
        it.ioDispatcher = dispatcher
        it.defaultDispatcher = dispatcher
        it.reachabilityCheck = { _, _ -> false }
        viewModels += it
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun book(id: Int) = Book(uid = id, title = "B$id", author = "x", fileName = "f$id", filePath = "/f$id", format = "MOBI", fileSize = 1)

    @Test
    fun singleSend_succeedsMarksBooksSentAndNotifies() = runTest(dispatcher) {
        val c = coordinator()
        val finished = mutableListOf<SendFinished>()
        backgroundScope.launch { c.finished.collect { finished += it } }
        runCurrent()

        val request = c.send(listOf(book(1), book(2)))
        assertEquals(SendRequestResult.STARTED, request.result)
        assertEquals(setOf(1, 2), c.sendingIds.value)
        assertTrue(c.transferState.value is TransferState.Progress)
        advanceUntilIdle()

        assertEquals(listOf(listOf(1, 2)), sent)
        assertEquals(listOf(1, 2), repo.transferred)
        assertEquals(TransferState.Idle, c.transferState.value)
        assertTrue(c.sendingIds.value.isEmpty())
        assertTrue(c.jobs.value.isEmpty())
        assertEquals(listOf("sent:1,2"), notifier.results)
        assertTrue(finished.single().success)
        assertTrue(c.isFinished(request.jobId!!))
    }

    @Test
    fun failure_isKeptForAViewModelCreatedAfterwards() = runTest(dispatcher) {
        val c = coordinator()
        c.sftpTransfer = { _, _, _, _, _, _, _, _, _ -> Result.failure(java.net.SocketException("Broken pipe")) }
        c.send(listOf(book(5)))
        advanceUntilIdle()

        // The user comes back later: a brand-new ViewModel shows the failure dialog with Retry.
        val vm = viewModel(c)
        val failure = vm.sendFailure.value
        assertNotNull(failure)
        assertEquals(listOf(5), failure!!.books.map { it.uid })
        assertEquals(setOf(5), vm.failedIds.value)
        assertTrue(vm.transferState.value is TransferState.Error)
        assertEquals(listOf("failed:${sendFailureText(failure).title}"), notifier.results)
    }

    @Test
    fun retry_sendsTheSameBooksAndClearsTheFailure() = runTest(dispatcher) {
        val c = coordinator()
        var attempts = 0
        c.sftpTransfer = { books, _, _, _, _, _, _, _, _ ->
            record(books)
            if (++attempts == 1) Result.failure(java.net.SocketException("Broken pipe")) else Result.success(Unit)
        }
        c.send(listOf(book(5), book(6)))
        advanceUntilIdle()
        assertNotNull(c.sendFailure.value)

        val request = c.retry()
        assertEquals(SendRequestResult.STARTED, request!!.result)
        assertNull(c.sendFailure.value)
        assertEquals(1, notifier.cleared)
        advanceUntilIdle()

        assertEquals(listOf(listOf(5, 6), listOf(5, 6)), sent)
        assertTrue(c.failedIds.value.isEmpty())
        assertEquals(TransferState.Idle, c.transferState.value)
        assertEquals(listOf(5, 6), repo.transferred)
    }

    @Test
    fun secondSendWhileOneRuns_isQueuedNotParallel() = runTest(dispatcher) {
        val c = coordinator()
        val gate = CompletableDeferred<Result<Unit>>()
        c.blockingTransfer(gate)
        c.send(listOf(book(1)))
        advanceUntilIdle()

        val second = c.send(listOf(book(2)))
        assertEquals(SendRequestResult.QUEUED, second.result)
        assertEquals(setOf(1), c.sendingIds.value)
        advanceUntilIdle()
        assertEquals(listOf(listOf(1)), sent) // the second waits

        gate.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(listOf(listOf(1), listOf(2)), sent)
        assertEquals(1, maxInFlight)
        assertTrue(c.jobs.value.isEmpty())
    }

    @Test
    fun articleSend_waitsBehindALibrarySend() = runTest(dispatcher) {
        val c = coordinator()
        val gate = CompletableDeferred<Result<Unit>>()
        c.blockingTransfer(gate)
        c.send(listOf(book(1)), SendKind.LIBRARY)
        advanceUntilIdle()

        val article = c.send(listOf(book(9)), SendKind.ARTICLE)
        assertEquals(SendRequestResult.QUEUED, article.result)
        assertEquals(article.jobId, c.latestJobId(SendKind.ARTICLE))
        assertEquals(1, c.jobs.value.indexOfFirst { it.id == article.jobId })

        gate.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(listOf(listOf(1), listOf(9)), sent)
        assertEquals(1, maxInFlight)
        assertTrue(c.outcomes.value[article.jobId] is SendOutcome.Sent)
        // A failed or sent article never opens the Library's failure dialog.
        assertNull(c.sendFailure.value)

        c.acknowledge(article.jobId!!)
        assertNull(c.latestJobId(SendKind.ARTICLE))
    }

    @Test
    fun failedArticle_isReportedToItsScreenNotTheLibraryDialog() = runTest(dispatcher) {
        val c = coordinator()
        c.sftpTransfer = { _, _, _, _, _, _, _, _, _ -> Result.failure(java.net.SocketException("Broken pipe")) }
        val request = c.send(listOf(book(9)), SendKind.ARTICLE)
        advanceUntilIdle()
        val outcome = c.outcomes.value[request.jobId] as SendOutcome.Failed
        assertTrue(outcome.failure.error.isConnectionProblem)
        assertNull(c.sendFailure.value)
        assertEquals(TransferState.Idle, c.transferState.value)
    }

    @Test
    fun sendSurvivesTheViewModelBeingClearedAndRecreated() = runTest(dispatcher) {
        val c = coordinator()
        val gate = CompletableDeferred<Result<Unit>>()
        c.blockingTransfer(gate)
        val first = viewModel(c)
        first.sendBooks(listOf(book(3)))
        advanceUntilIdle()

        // Back pressed: the activity finishes and its ViewModel is cleared.
        first.viewModelScope.cancel()
        advanceUntilIdle()

        val second = viewModel(c)
        val running = second.transferState.value as TransferState.Progress
        assertEquals("Sending: B3", running.progress.describe())
        assertEquals(setOf(3), second.sendingIds.value)

        gate.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(TransferState.Idle, second.transferState.value)
        assertEquals(listOf(3), repo.transferred)
    }

    @Test
    fun workerStoppedBeforeCopying_failsWithARetryableErrorAndTheRestWaits() = runTest(dispatcher) {
        var drains = 0
        val c = coordinator { SendScheduler { drains++ } }
        val reachable = CompletableDeferred<Result<Unit>>()
        c.sftpTestConnection = { _, _, _, _ -> reachable.await() }
        c.send(listOf(book(4)))
        c.send(listOf(book(5)))
        assertEquals(1, drains) // one drain for both

        // What SendWorker does; Android then stops the worker (time limit) while it is checking the Kindle.
        val worker = launch { c.drain() }
        advanceUntilIdle()
        worker.cancel()
        advanceUntilIdle()

        val failure = c.sendFailure.value!!
        assertEquals(listOf(4), failure.books.map { it.uid })
        assertTrue(failure.error.cause is SendStoppedException)
        assertFalse(sendFailureText(failure).connection)
        assertTrue(sent.isEmpty())
        // The second send still waits, shown as next, and a fresh drain was asked for.
        assertEquals(listOf(5), c.jobs.value.single().books.map { it.uid })
        assertEquals(2, drains)

        reachable.complete(Result.success(Unit))
        c.drain()
        assertEquals(listOf(listOf(5)), sent)
        assertTrue(c.jobs.value.isEmpty())
    }

    @Test
    fun workerStoppedWhileRecordingAFailure_stillRecordsItAndTheQueueMovesOn() = runTest(dispatcher) {
        val c = coordinator { SendScheduler { } }
        c.sftpTestConnection = { _, _, _, _ -> Result.failure(java.net.ConnectException("Connection refused")) }
        c.send(listOf(book(1)))
        c.send(listOf(book(2)))
        lateinit var worker: kotlinx.coroutines.Job
        // Android stops the worker exactly while the failure is being written up (the phone-key lookup).
        c.hasPhoneKeyFn = {
            worker.cancel()
            c.hasPhoneKeyFn = { false }
            c.sftpTestConnection = { _, _, _, _ -> Result.success(Unit) }
            false
        }
        worker = launch { c.drain() }
        advanceUntilIdle()

        val failure = c.sendFailure.value!!
        assertEquals(listOf(1), failure.books.map { it.uid })
        assertTrue(failure.error.isConnectionProblem)
        // Not stuck at the first job: the second is sent (by this drain or the next one).
        c.drain()
        assertEquals(listOf(listOf(2)), sent)
        assertTrue(c.jobs.value.isEmpty())
        assertEquals(SendRequestResult.STARTED, c.send(listOf(book(3))).result)
    }

    @Test
    fun crashInsideASend_isRecordedAndTheQueueMovesOn() = runTest(dispatcher) {
        val c = coordinator()
        var calls = 0
        c.sftpTransfer = { books, _, _, _, _, _, _, _, _ ->
            if (calls++ == 0) throw StackOverflowError("boom")
            record(books); Result.success(Unit)
        }
        c.send(listOf(book(1)))
        c.send(listOf(book(2)))
        advanceUntilIdle()
        assertEquals(listOf(1), c.sendFailure.value!!.books.map { it.uid })
        assertEquals(listOf(listOf(2)), sent)
        assertTrue(c.jobs.value.isEmpty())
    }

    @Test
    fun processRestart_restoresTheWaitingSendsInOrder() = runTest(dispatcher) {
        repo.books += listOf(book(7), book(8))
        // Before the restart: two sends waiting, nothing ran (the process died).
        val before = coordinator { SendScheduler { } }
        before.send(listOf(book(7), book(99)))
        before.send(listOf(book(8)), SendKind.ARTICLE)

        // A fresh process: the saved list comes back in order, the first shown as starting.
        var drains = 0
        val after = coordinator { SendScheduler { drains++ } }
        assertEquals(1, drains)
        assertEquals(2, after.jobs.value.size)
        assertEquals(setOf(7, 99), after.sendingIds.value)
        // A send made now goes behind them.
        assertEquals(SendRequestResult.QUEUED, after.send(listOf(book(7))).result)

        after.drain()
        // Book 99 was deleted meanwhile and is skipped; nothing is sent twice.
        assertEquals(listOf(listOf(7), listOf(8), listOf(7)), sent)
        assertTrue(after.jobs.value.isEmpty())
        // Finished jobs are no longer saved.
        assertTrue(coordinator { SendScheduler { } }.jobs.value.isEmpty())
    }

    @Test
    fun noKindle_failsAtOnceWithoutScheduling() = runTest(dispatcher) {
        var drains = 0
        val c = SendCoordinator(repo, KindleSettings(), scope, notifier, SendJobStore(prefs)) { SendScheduler { drains++ } }
        val request = c.send(listOf(book(1)))
        assertEquals(SendRequestResult.NOT_CONFIGURED, request.result)
        assertEquals(0, drains)
        assertTrue(c.sendFailure.value!!.error.isConnectionProblem)
    }

    @Test
    fun deletingAQueuedBook_dropsItFromTheWaitingSend() = runTest(dispatcher) {
        val c = coordinator()
        val gate = CompletableDeferred<Result<Unit>>()
        c.blockingTransfer(gate)
        c.send(listOf(book(1)))
        advanceUntilIdle()
        c.send(listOf(book(2), book(3)))
        c.forget(setOf(1, 2)) // 1 is being sent: left alone
        gate.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(listOf(listOf(1), listOf(3)), sent)
    }

    private fun kotlinx.coroutines.test.TestScope.runCurrent() = testScheduler.runCurrent()
}

private class RecordingNotifier : SendNotifier {
    val results = mutableListOf<String>()
    var cleared = 0
    override fun sent(job: SendJob) { results += "sent:" + job.books.joinToString(",") { it.uid.toString() } }
    override fun failed(job: SendJob, failure: BookViewModel.SendFailure) { results += "failed:" + sendFailureText(failure).title }
    override fun clearResult() { cleared++ }
}

private class RecordingRepository : BookRepository {
    val books = mutableListOf<Book>()
    val transferred = mutableListOf<Int>()
    override fun getBooks(): Flow<List<Book>> = flowOf(books.toList())
    override suspend fun addBook(context: Context, uri: Uri): Book = throw NotImplementedError()
    override suspend fun addBookFromFile(book: Book): Long { books += book; return book.uid.toLong() }
    override suspend fun convertAndAddBook(context: Context, uri: Uri, outputTitle: String?): Book = throw NotImplementedError()
    override suspend fun deleteBook(book: Book) { books.removeAll { it.uid == book.uid } }
    override suspend fun getBookById(id: Int): Book? = books.find { it.uid == id }
    override suspend fun markTransferred(uid: Int) { transferred += uid }
    override suspend fun markTransferredBookIds(uids: List<Int>) { transferred += uids }
    override suspend fun updateBookMetadata(book: Book, title: String, author: String, coverPath: String?): Book = book
}
