package app.pagedrop.transfer.service

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.pagedrop.data.BookRepository
import app.pagedrop.data.KindleSettings
import app.pagedrop.data.di.ApplicationScope
import app.pagedrop.data.local.database.Book
import app.pagedrop.transfer.sftp.KindleSftpClient
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.transfer.sftp.SendStep
import app.pagedrop.ui.book.BookViewModel.SendFailure
import app.pagedrop.ui.book.BookViewModel.TransferState
import app.pagedrop.ui.tools.ExtrasErrors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Where a send came from: the Library (failures get the Retry dialog) or the Articles screen (shows its own result). */
enum class SendKind { LIBRARY, ARTICLE }

/**
 * One send request: these books, in one SFTP session.
 * @property restored read back after the process was restarted: [books] hold only ids until reloaded.
 */
data class SendJob(val id: String, val kind: SendKind, val books: List<Book>, val restored: Boolean = false)

/** How a finished send ended; kept until the screen that asked for it has shown it. */
sealed interface SendOutcome {
    val job: SendJob

    data class Sent(override val job: SendJob) : SendOutcome
    data class Failed(override val job: SendJob, val failure: SendFailure) : SendOutcome
}

/** What [SendCoordinator.send] did with a request. */
enum class SendRequestResult { STARTED, QUEUED, NOT_CONFIGURED }

data class SendRequest(val result: SendRequestResult, val jobId: String?)

/** A send just finished; for screens that are open at that moment (snackbar, Kindle status chip). */
data class SendFinished(val job: SendJob, val success: Boolean, val kindleReachable: Boolean?)

/** Android stopped the background send before the copy started (time limit or system pressure). */
class SendStoppedException : Exception("Android stopped the send before it finished")

/**
 * Starts something that calls [SendCoordinator.drain]: one WorkManager worker in the app, the coordinator's own
 * scope in tests. Called only when no drain is running.
 */
fun interface SendScheduler {
    fun startDrain()
}

/** Notifications for a send; a no-op in tests. */
interface SendNotifier {
    fun progress(progress: SendProgress) {}
    fun progressDone() {}
    fun sent(job: SendJob) {}
    fun failed(job: SendJob, failure: SendFailure) {}
    fun clearResult() {}

    object None : SendNotifier
}

/**
 * Owns every send to the Kindle for the whole app process, so a send keeps going when the screen that started it
 * is closed. Screens hand books to [send] and observe the state flows here; a re-created screen sees the send
 * still running, or the failure waiting with Retry.
 *
 * One WorkManager worker ([SendWorker]), promoted to a foreground service so Android keeps the process alive,
 * calls [drain] and stays until the queue is empty; a send asked for meanwhile just joins the queue, so it runs
 * under the same foreground service even if the user has left the app. All the work and all the state live here.
 * Jobs run one at a time, in the order they were asked for. The waiting list is saved ([SendJobStore]) so a
 * process restart picks it up again in order.
 */
@Singleton
class SendCoordinator internal constructor(
    private val bookRepository: BookRepository,
    private val kindleSettings: KindleSettings,
    private val scope: CoroutineScope,
    private val notifier: SendNotifier,
    private val store: SendJobStore,
    schedulerFor: (SendCoordinator) -> SendScheduler,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        bookRepository: BookRepository,
        kindleSettings: KindleSettings,
        @ApplicationScope scope: CoroutineScope,
    ) : this(
        bookRepository, kindleSettings, scope, AndroidSendNotifier(context), SendJobStore.of(context),
        { coordinator -> WorkManagerSendScheduler(context) { coordinator.drainInScope() } },
    )

    private val scheduler: SendScheduler = schedulerFor(this)

    private val lock = Any()
    private val runMutex = Mutex()
    /** Jobs that finished, failed or were dropped. */
    private val doneIds = mutableSetOf<String>()
    /** A drain is scheduled or running (guarded by [lock]); new jobs then just join the queue. */
    private var draining = false

    private val _jobs = MutableStateFlow<List<SendJob>>(emptyList())
    /** Jobs not finished yet, in order; the first one is being sent. */
    val jobs: StateFlow<List<SendJob>> = _jobs.asStateFlow()

    private val _transferState = MutableStateFlow<TransferState>(TransferState.Idle)
    val transferState: StateFlow<TransferState> = _transferState.asStateFlow()

    private val _sendFailure = MutableStateFlow<SendFailure?>(null)
    /** The last Library send that failed, until the user retries or closes it. */
    val sendFailure: StateFlow<SendFailure?> = _sendFailure.asStateFlow()

    private val _sendingIds = MutableStateFlow<Set<Int>>(emptySet())
    /** Books of the send that is running right now. */
    val sendingIds: StateFlow<Set<Int>> = _sendingIds.asStateFlow()

    private val _failedIds = MutableStateFlow<Set<Int>>(emptySet())
    /** Books whose last send failed; cleared when they are sent. */
    val failedIds: StateFlow<Set<Int>> = _failedIds.asStateFlow()

    private val _transferQueue = MutableStateFlow<List<Book>>(emptyList())
    /** Books of the running send, or of the failed one until its result is dismissed. */
    val transferQueue: StateFlow<List<Book>> = _transferQueue.asStateFlow()

    private val _outcomes = MutableStateFlow<Map<String, SendOutcome>>(emptyMap())
    /** Finished jobs not yet acknowledged by the screen that asked for them (newest last). */
    val outcomes: StateFlow<Map<String, SendOutcome>> = _outcomes.asStateFlow()

    private val _finished = MutableSharedFlow<SendFinished>(extraBufferCapacity = 16)
    val finished: SharedFlow<SendFinished> = _finished.asSharedFlow()

    private val _sendRequested = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** A send was just asked for; the activity uses it to ask for the notification permission once. */
    val sendRequested: SharedFlow<Unit> = _sendRequested.asSharedFlow()

    // ── Seams, replaceable in tests so no real sockets are opened ──

    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    internal var sftpTestConnection: suspend (String, Int, String, String) -> Result<Unit> =
        { host, port, user, pass -> KindleSftpClient.testConnection(host, port, user, pass) }
    internal var sftpTransfer: suspend (
        List<Book>, String, Int, String, String, List<String>, Boolean, Map<Int, ByteArray>, (SendProgress) -> Unit,
    ) -> Result<Unit> = { books, host, port, user, pass, dirs, rescan, thumbs, progress ->
        KindleSftpClient.transferBooks(
            books = books, host = host, port = port, user = user, pass = pass,
            directories = dirs, triggerRescan = rescan, thumbnailBytes = thumbs, onProgress = progress,
        )
    }

    /** Whether this phone has a login key for the Kindle. Blocking (Keystore). */
    internal var hasPhoneKeyFn: () -> Boolean = {
        runCatching { app.pagedrop.transfer.ssh.KindleSsh.clientKeyFingerprint() != null }.getOrDefault(false)
    }

    internal var thumbnailsFn: (List<Book>) -> Map<Int, ByteArray> = ::prepareThumbnails

    // ── Asking for sends ──

    /**
     * Sends [books] to the Kindle. If a send is running this one waits and goes next. Never sends in parallel.
     * A Kindle that isn't set up fails at once (Library sends get the failure dialog).
     */
    fun send(books: List<Book>, kind: SendKind = SendKind.LIBRARY): SendRequest {
        if (books.isEmpty()) return SendRequest(SendRequestResult.QUEUED, null)
        if (kindleSettings.host.isBlank()) {
            failNotConfigured(books, kind)
            return SendRequest(SendRequestResult.NOT_CONFIGURED, null)
        }
        val job = SendJob(UUID.randomUUID().toString(), kind, books)
        val startsNow: Boolean
        synchronized(lock) {
            startsNow = _jobs.value.isEmpty()
            setJobs(_jobs.value + job)
        }
        if (startsNow) showStarting(job)
        _sendRequested.tryEmit(Unit)
        ensureDraining()
        return SendRequest(if (startsNow) SendRequestResult.STARTED else SendRequestResult.QUEUED, job.id)
    }

    /** "Retry" on the failure dialog: the same books again. */
    fun retry(): SendRequest? {
        val failure = _sendFailure.value ?: return null
        _sendFailure.value = null
        if (_transferState.value is TransferState.Error) _transferState.value = TransferState.Idle
        notifier.clearResult()
        return send(failure.books)
    }

    /** The user has seen the result; a failed batch leaves the queue. */
    fun dismissResult() {
        if (_transferState.value is TransferState.Error) {
            _transferQueue.value = emptyList()
            _transferState.value = TransferState.Idle
        }
    }

    /** The user closed the failure dialog without retrying. */
    fun dismissFailure() {
        _sendFailure.value = null
        dismissResult()
        notifier.clearResult()
    }

    /** Deleted books: dropped from waiting sends and from the failed markers. A running send is left alone. */
    fun forget(ids: Set<Int>) {
        if (ids.isEmpty()) return
        val running = _sendingIds.value
        synchronized(lock) {
            val head = _jobs.value.firstOrNull()
            setJobs(_jobs.value.mapNotNull { job ->
                if (job === head && job.books.any { it.uid in running }) return@mapNotNull job
                val left = job.books.filter { it.uid !in ids }
                when {
                    left.isEmpty() -> { doneIds += job.id; null }
                    left.size == job.books.size -> job
                    else -> job.copy(books = left)
                }
            })
        }
        _failedIds.update { it - ids }
        _transferQueue.update { queue -> if (queue.any { it.uid in running }) queue else queue.filter { it.uid !in ids } }
    }

    /** The screen that asked for [jobId] has shown its result. */
    fun acknowledge(jobId: String) = _outcomes.update { it - jobId }

    /** The newest [kind] job that is still running, waiting, or has a result not yet shown. */
    fun latestJobId(kind: SendKind): String? =
        _jobs.value.lastOrNull { it.kind == kind }?.id
            ?: _outcomes.value.values.lastOrNull { it.job.kind == kind }?.job?.id

    fun isFinished(jobId: String): Boolean = synchronized(lock) { jobId in doneIds }

    /** Progress of the running send, for the foreground notification. */
    fun currentProgress(): SendProgress? = (_transferState.value as? TransferState.Progress)?.progress

    fun hasPending(): Boolean = _jobs.value.isNotEmpty()

    // ── Running ──

    private fun ensureDraining() {
        val start = synchronized(lock) {
            if (draining || _jobs.value.isEmpty()) false else { draining = true; true }
        }
        if (start) scheduler.startDrain()
    }

    /** Fallback when WorkManager can't take the work: drain in the app's own scope. */
    internal fun drainInScope() {
        scope.launch { drain() }
    }

    /**
     * Sends every waiting job, one after another, until none is left (called by [SendWorker]). The work runs in
     * the app scope: if Android stops the worker the caller returns at once, a copy already under way finishes and
     * reports honestly, a send stopped before copying fails with a retryable error, and the jobs still waiting
     * are handed to a new drain.
     */
    suspend fun drain() {
        val work = scope.async { drainLoop() }
        try {
            work.await()
        } catch (e: CancellationException) {
            work.cancel()
            throw e
        }
    }

    private suspend fun drainLoop() {
        synchronized(lock) { draining = true }
        var emptied = false
        try {
            runMutex.withLock {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val next = synchronized(lock) {
                        _jobs.value.firstOrNull().also { if (it == null) { draining = false; emptied = true } }
                    } ?: return
                    runOne(next)
                }
            }
        } finally {
            if (!emptied) {
                // Stopped by Android: whatever is still waiting goes to a fresh drain (WorkManager may also re-run
                // the stopped worker; the second one then finds the queue empty).
                synchronized(lock) { draining = false }
                ensureDraining()
            }
        }
    }

    /** Runs [queued]; whatever happens, it ends recorded as sent or failed and the queue moves on. */
    private suspend fun runOne(queued: SendJob) {
        val job = if (queued.restored) reload(queued) ?: return else queued
        try {
            execute(job)
        } catch (e: CancellationException) {
            finishFailed(job, TransferState.Error(STOPPED, cause = SendStoppedException()), kindleSettings.port, null)
            throw e
        } catch (t: Throwable) {
            finishFailed(
                job,
                TransferState.Error(t.localizedMessage ?: t.javaClass.simpleName, cause = t),
                kindleSettings.port,
                null,
            )
        }
    }

    /** A job saved before the process restarted: its books again from the library; gone books are skipped. */
    private suspend fun reload(job: SendJob): SendJob? {
        val books = withContext(NonCancellable) {
            job.books.mapNotNull { stub -> runCatching { bookRepository.getBookById(stub.uid) }.getOrNull() }
        }
        if (books.isEmpty()) {
            markDone(job.id)
            startNext(job)
            return null
        }
        val fresh = SendJob(job.id, job.kind, books)
        synchronized(lock) { setJobs(_jobs.value.map { if (it.id == job.id) fresh else it }) }
        return fresh
    }

    private suspend fun execute(job: SendJob) {
        if (isFinished(job.id)) return
        showStarting(job)
        notifier.progress(SendProgress(SendStep.Checking, 0, job.books.size))
        val settings = try {
            withContext(ioDispatcher) { Snapshot.of(kindleSettings) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finishFailed(job, TransferState.Error(e.localizedMessage ?: "Couldn't read the Kindle settings", cause = e), kindleSettings.port, null)
            return
        }
        if (settings.host.isBlank()) {
            finishFailed(job, notConfiguredError(), settings.port, null)
            return
        }

        val connection = sftpTestConnection(settings.host, settings.port, settings.user, settings.pass)
        if (connection.isFailure) {
            val cause = connection.exceptionOrNull()
            finishFailed(
                job,
                TransferState.Error(
                    "Can't reach your Kindle at ${settings.host}:${settings.port}. ${cause?.localizedMessage ?: "unknown error"}",
                    isConnectionProblem = true,
                    cause = cause,
                ),
                settings.port,
                kindleReachable = false,
            )
            return
        }

        // Decoding and scaling covers is CPU/IO heavy; keep it off the main thread.
        val thumbs = runCatching { withContext(defaultDispatcher) { thumbnailsFn(job.books) } }
            .getOrElse { if (it is CancellationException) throw it else emptyMap() }

        // Once copying starts it runs to the end even if Android stops the worker: the result is then the truth.
        withContext(NonCancellable) {
            val result = try {
                sftpTransfer(
                    job.books, settings.host, settings.port, settings.user, settings.pass,
                    settings.directories, settings.rescan, thumbs,
                ) { progress ->
                    _transferState.value = TransferState.Progress(progress)
                    notifier.progress(progress)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (result.isSuccess) {
                finishSent(job)
            } else {
                val cause = result.exceptionOrNull()
                finishFailed(
                    job,
                    TransferState.Error(
                        cause?.localizedMessage ?: cause?.javaClass?.simpleName ?: "Unknown error",
                        isConnectionProblem = ExtrasErrors.isConnectionProblem(cause),
                        cause = cause,
                    ),
                    settings.port,
                    kindleReachable = null,
                )
            }
        }
    }

    private fun showStarting(job: SendJob) {
        val ids = job.books.map { it.uid }.toSet()
        _transferQueue.value = job.books
        _sendingIds.value = ids
        _failedIds.update { it - ids }
        _transferState.value = TransferState.Progress(SendProgress(SendStep.Checking, 0, job.books.size))
    }

    private fun markDone(jobId: String): Boolean = synchronized(lock) { doneIds.add(jobId) }

    private suspend fun finishSent(job: SendJob) = withContext(NonCancellable) {
        if (isFinished(job.id)) return@withContext
        val ids = job.books.map { it.uid }
        runCatching { bookRepository.markTransferredBookIds(ids) }
        if (!markDone(job.id)) return@withContext
        val sent = ids.toSet()
        _sendingIds.value = emptySet()
        _failedIds.update { it - sent }
        _transferQueue.value = emptyList()
        _transferState.value = TransferState.Idle
        // An old failure about these same books is no longer true.
        _sendFailure.update { f -> if (f != null && f.books.all { it.uid in sent }) null else f }
        record(SendOutcome.Sent(job))
        notifier.progressDone()
        notifier.sent(job)
        _finished.tryEmit(SendFinished(job, success = true, kindleReachable = true))
        startNext(job)
    }

    /** Never interrupted: once begun, the failure is recorded and the next job is shown, even if Android stops the worker. */
    private suspend fun finishFailed(job: SendJob, error: TransferState.Error, port: Int, kindleReachable: Boolean?) =
        withContext(NonCancellable) {
            if (isFinished(job.id)) return@withContext
            val hasKey = error.isConnectionProblem && error.cause != null &&
                runCatching { withContext(ioDispatcher) { hasPhoneKeyFn() } }.getOrDefault(false)
            if (!markDone(job.id)) return@withContext
            val ids = job.books.map { it.uid }.toSet()
            _sendingIds.value = emptySet()
            _failedIds.update { it + ids }
            val failure = SendFailure(error, job.books, port, hasKey)
            if (job.kind == SendKind.LIBRARY) {
                _transferState.value = error
                _sendFailure.value = failure
            } else {
                _transferState.value = TransferState.Idle
                _transferQueue.value = emptyList()
            }
            record(SendOutcome.Failed(job, failure))
            notifier.progressDone()
            notifier.failed(job, failure)
            _finished.tryEmit(SendFinished(job, success = false, kindleReachable = kindleReachable))
            startNext(job)
        }

    private fun startNext(finished: SendJob) {
        val next: SendJob?
        synchronized(lock) {
            setJobs(_jobs.value.filter { it.id != finished.id })
            next = _jobs.value.firstOrNull()
        }
        next?.let(::showStarting)
    }

    /** Changes the waiting list and saves it; call while holding [lock]. */
    private fun setJobs(jobs: List<SendJob>) {
        _jobs.value = jobs
        runCatching { store.save(jobs) }
    }

    private fun record(outcome: SendOutcome) = _outcomes.update { map ->
        (map + (outcome.job.id to outcome)).entries.toList().takeLast(MAX_OUTCOMES).associate { it.key to it.value }
    }

    private fun failNotConfigured(books: List<Book>, kind: SendKind) {
        val error = notConfiguredError()
        _failedIds.update { it + books.map { b -> b.uid } }
        if (kind == SendKind.LIBRARY && _jobs.value.isEmpty()) {
            _transferQueue.value = books
            _transferState.value = error
        }
        if (kind == SendKind.LIBRARY) _sendFailure.value = SendFailure(error, books, kindleSettings.port)
    }

    private fun notConfiguredError() = TransferState.Error(
        "Your Kindle isn't set up yet. Add its address to send books.",
        isConnectionProblem = true,
    )

    // Last in the class, so every field above is set: sends saved before a process restart wait again, in order.
    init {
        val restored = runCatching { store.load() }.getOrDefault(emptyList())
        if (restored.isNotEmpty()) {
            synchronized(lock) { _jobs.value = restored }
            showStarting(restored.first())
            ensureDraining()
        }
    }

    private data class Snapshot(
        val host: String,
        val port: Int,
        val user: String,
        val pass: String,
        val directories: List<String>,
        val rescan: Boolean,
    ) {
        companion object {
            /** Reads the saved connection; blocking, because the password comes from the Keystore. */
            fun of(s: KindleSettings) = Snapshot(
                s.host.trim(), s.port, s.username, s.password, s.targetDirectories, s.triggerRescan,
            )
        }
    }

    internal companion object {
        const val STOPPED = "Android stopped the send before it finished"
        private const val MAX_OUTCOMES = 20

        /** A coordinator that runs jobs in [scope] instead of WorkManager, with no notifications. For tests. */
        fun inProcess(
            bookRepository: BookRepository,
            kindleSettings: KindleSettings,
            scope: CoroutineScope,
            notifier: SendNotifier = SendNotifier.None,
            store: SendJobStore = SendJobStore(app.pagedrop.data.NullSharedPreferences()),
        ) = SendCoordinator(bookRepository, kindleSettings, scope, notifier, store) { c -> SendScheduler { c.drainInScope() } }
    }
}

private fun prepareThumbnails(books: List<Book>): Map<Int, ByteArray> {
    val thumbs = mutableMapOf<Int, ByteArray>()
    for (book in books) {
        book.coverPath?.let { path ->
            try {
                if (File(path).exists()) {
                    val source = BitmapFactory.decodeFile(path)
                    if (source != null) {
                        val scaled = Bitmap.createScaledBitmap(source, 330, 430, true)
                        if (scaled != source) source.recycle()
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        scaled.recycle()
                        thumbs[book.uid] = out.toByteArray()
                    }
                }
            } catch (_: Exception) { }
        }
    }
    return thumbs
}

/** The waiting sends, saved as "id|KIND|1,2,3" lines so a restarted process can pick them up in order. */
class SendJobStore internal constructor(private val prefs: SharedPreferences) {
    fun save(jobs: List<SendJob>) {
        prefs.edit().putString(KEY, jobs.joinToString("\n") { job ->
            "${job.id}|${job.kind.name}|${job.books.joinToString(",") { it.uid.toString() }}"
        }).apply()
    }

    fun load(): List<SendJob> = prefs.getString(KEY, null).orEmpty().lines().mapNotNull { line ->
        val parts = line.split("|")
        if (parts.size != 3 || parts[0].isBlank()) return@mapNotNull null
        val kind = SendKind.entries.firstOrNull { it.name == parts[1] } ?: return@mapNotNull null
        val ids = parts[2].split(",").mapNotNull { it.trim().toIntOrNull() }
        if (ids.isEmpty()) return@mapNotNull null
        SendJob(parts[0], kind, ids.map(::stubBook), restored = true)
    }

    internal companion object {
        private const val KEY = "pending_sends"

        fun of(context: Context) = SendJobStore(context.getSharedPreferences("pagedrop_sends", Context.MODE_PRIVATE))

        /** Only the id is known until the job is reloaded from the library. */
        fun stubBook(id: Int) = Book(uid = id, title = "", author = "", fileName = "", filePath = "", format = "", fileSize = 0)
    }
}
