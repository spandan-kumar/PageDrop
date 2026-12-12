package app.pagedrop.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import app.pagedrop.converter.BookConverter
import app.pagedrop.data.BookRepository
import app.pagedrop.data.DefaultBookRepository
import app.pagedrop.data.SendFormatDecision
import app.pagedrop.data.SendFormatSetting
import app.pagedrop.data.SendPlan
import app.pagedrop.data.local.database.Book
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import app.pagedrop.security.SafeFiles

object ShareHandler {
    private const val TAG = "ShareHandler"

    /** What a SEND / SEND_MULTIPLE / VIEW intent carries, and so which screen deals with it. */
    sealed interface Share {
        /** One file: the Add book sheet. */
        data class File(val uri: Uri) : Share

        /** Several files: added to the library, then "Send N books to your Kindle?". */
        data class Files(val uris: List<Uri>) : Share

        /** A web link: Send article, with the link filled in. */
        data class Link(val url: String) : Share

        /** Other text: saved as a note. */
        data class Text(val text: String) : Share
    }

    /**
     * @property books the books now in the library, in the order they were shared.
     * @property errors one plain sentence per file that couldn't be added, naming the file.
     */
    data class ShareResult(
        val books: List<Book>,
        val errors: List<String>,
    ) {
        val successCount: Int get() = books.size
    }

    /** What [intent] shares, or null when it isn't a share PageDrop handles. */
    fun classify(intent: Intent): Share? {
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE && action != Intent.ACTION_VIEW) return null
        return classify(extractUris(intent), intent.getStringExtra(Intent.EXTRA_TEXT))
    }

    /** Files win over text; one file opens the Add book sheet even when it came as SEND_MULTIPLE. */
    internal fun classify(uris: List<Uri>, text: String?): Share? = when {
        uris.size == 1 -> Share.File(uris.single())
        uris.size > 1 -> Share.Files(uris)
        text.isNullOrBlank() -> null
        else -> firstWebLink(text)?.let { Share.Link(it) } ?: Share.Text(text)
    }

    /** The first http(s) link in shared text ("Great read https://… via @app"), or null. */
    internal fun firstWebLink(text: String): String? =
        text.trim().split(Regex("\\s+"))
            .map { it.trim('<', '>', '(', ')', '"', '\'') }
            .firstOrNull { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }

    /**
     * Only content:// URIs are taken from share intents. MainActivity is exported, so any app can send it a
     * file:// URI pointing into this app's private storage (or elsewhere); those, and every other scheme, are
     * dropped before anything is read.
     */
    internal fun isAcceptedShareUri(uri: Uri?): Boolean = uri?.scheme.equals("content", ignoreCase = true)

    private fun extractUris(intent: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        } else {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        intent.data?.let { uris.add(it) }
        val accepted = uris.distinct().filter(::isAcceptedShareUri)
        if (accepted.size != uris.distinct().size) Log.w(TAG, "Ignored shared URIs that are not content://")
        return accepted
    }

    /** Several shared files follow the Send format setting: Keep adds them as is (no embedding, no server). */
    internal fun shouldConvertShared(format: String, setting: SendFormatSetting): Boolean =
        SendFormatDecision.decide(format, setting, null) != SendPlan.KeepOriginal

    /** Adds every shared file to the library (none is sent here). Failures name the file and say why in plain words. */
    suspend fun addSharedFiles(
        uris: List<Uri>,
        context: Context,
        bookRepository: BookRepository,
        sendFormat: SendFormatSetting,
    ): ShareResult = withContext(Dispatchers.IO) {
        val books = mutableListOf<Book>()
        val errors = mutableListOf<String>()
        uris.forEach { uri ->
            val name = displayName(context, uri)
            try {
                val format = DefaultBookRepository.detectFormat(name.orEmpty())
                books += if (shouldConvertShared(format, sendFormat)) {
                    bookRepository.convertAndAddBook(context, uri)
                } else {
                    bookRepository.addBook(context, uri)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Shared file failed: ${e.javaClass.simpleName}")
                errors += failureMessage(name, e)
            }
        }
        ShareResult(books, errors)
    }

    /**
     * Copies every shared file into the app's cache, byte for byte, while the sharing app's permission to read it
     * still lasts (it can end as soon as PageDrop's window closes). Converting and adding then work from the copies.
     */
    suspend fun copyToCache(context: Context, uris: List<Uri>): SharedCopies = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "shared/${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val copies = mutableListOf<Uri>()
        val errors = mutableListOf<String>()
        uris.forEach { uri ->
            val name = displayName(context, uri)
            try {
                val target = SafeFiles.uniqueChild(dir, DefaultBookRepository.safeStoredFileName(name))
                context.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { input.copyTo(it) }
                } ?: throw java.io.FileNotFoundException("Could not open the shared file")
                copies += Uri.fromFile(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Shared file copy failed: ${e.javaClass.simpleName}")
                errors += failureMessage(name, e)
            }
        }
        SharedCopies(copies, errors, dir)
    }

    /** Saves shared text as a note in Kindle format. Returns null when it couldn't be made. */
    suspend fun addSharedText(text: String, context: Context, bookRepository: BookRepository): Book? =
        withContext(Dispatchers.IO) {
            val textsDir = File(context.filesDir, "texts").apply { mkdirs() }
            val txtFile = File(textsDir, "shared_${System.currentTimeMillis()}.txt")
            try {
                txtFile.writeText(text, Charsets.UTF_8)
                val mobiFile = File(textsDir, "${txtFile.nameWithoutExtension}.mobi")
                val result = BookConverter.convertToMobi(context, txtFile, mobiFile)
                if (!result.success) return@withContext null
                val book = Book(
                    title = noteTitle(text),
                    author = "Unknown Author",
                    fileName = mobiFile.name,
                    filePath = mobiFile.absolutePath,
                    format = "MOBI",
                    fileSize = mobiFile.length()
                )
                book.copy(uid = bookRepository.addBookFromFile(book).toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Shared text failed: ${e.javaClass.simpleName}")
                null
            } finally {
                txtFile.delete()
            }
        }

    /** "Shared note" or the note's first words, so several notes can be told apart on the Kindle. */
    internal fun noteTitle(text: String): String {
        val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return "Shared note"
        return if (firstLine.length <= 40) firstLine else firstLine.take(40).substringBeforeLast(' ').ifBlank { firstLine.take(40) } + "…"
    }

    /** "Name.epub: reason" in plain words, never the raw exception or a content:// id. */
    internal fun failureMessage(displayName: String?, error: Throwable?): String {
        val name = displayName?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "A shared file"
        val reason = when {
            error is java.io.FileNotFoundException || error is SecurityException ->
                "PageDrop couldn't open it. Try sharing it again."
            error?.message?.contains("cannot be converted", ignoreCase = true) == true ->
                "PageDrop can't convert this kind of file. Add it on its own and keep it as is."
            error?.message?.contains("timed out", ignoreCase = true) == true ->
                "Converting it took too long. Add it on its own and keep it as is."
            error is java.io.IOException -> "PageDrop couldn't copy it. Check the phone has free space."
            else -> "PageDrop couldn't add it."
        }
        return "$name: $reason"
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        val name = if (uri.scheme == "file") {
            uri.lastPathSegment // PageDrop's own cache copy, already named after the shared file
        } else {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            }
        }
        name?.let { DefaultBookRepository.withExtensionFromMime(it, context.contentResolver.getType(uri)) }
    } catch (e: Exception) {
        null
    }
}
