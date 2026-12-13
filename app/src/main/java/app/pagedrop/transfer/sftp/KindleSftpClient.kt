package app.pagedrop.transfer.sftp

import android.util.Log
import app.pagedrop.data.local.database.Book
import app.pagedrop.tools.dashboard.DeviceCommandRunner
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpProgressMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import app.pagedrop.transfer.ssh.KindleSsh

object KindleSftpClient {
    private const val TAG = "KindleSftpClient"
    private const val THUMBNAILS_DIR = "/mnt/us/system/thumbnails"

    internal fun kindleFileName(fileName: String): String =
        fileName.replace(Regex("\\.azw3$", RegexOption.IGNORE_CASE), ".azw")

    /** Folder the stock Kindle home screen indexes. */
    internal const val KINDLE_HOME_DIR = "/mnt/us/documents"

    /** KOReader's book folder on this device. */
    internal const val KOREADER_BOOKS_DIR = "/mnt/us/Books"

    private val STOCK_READER_FORMATS = setOf("MOBI", "AZW", "AZW3", "PRC", "PDF", "TXT")

    /**
     * Every book goes to the KOReader folder; formats the stock reader can open also go to
     * the home-screen folder, so they can be read without launching KOReader.
     */
    internal fun destinationsFor(book: Book, configured: List<String>): List<String> {
        val dirs = configured.map { it.trim().removeSuffix("/") }.filter { it.isNotBlank() }.toMutableList()
        if (book.format.uppercase() in STOCK_READER_FORMATS) dirs += KINDLE_HOME_DIR
        else dirs -= KINDLE_HOME_DIR
        dirs += KOREADER_BOOKS_DIR
        return dirs.distinct()
    }

    /**
     * Tests connection to the Kindle SSH/SFTP server.
     */
    suspend fun testConnection(
        host: String,
        port: Int,
        user: String,
        pass: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var session: Session? = null
        try {
            if (host.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("IP address cannot be empty"))
            }
            Log.d(TAG, "Testing SSH connection to $user@$host:$port")
            session = KindleSsh.connect(host, port, user, pass, 5000)
            Log.d(TAG, "SSH Connection test successful")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "SSH Connection test failed: ${e.message}", e)
            Result.failure(e)
        } finally {
            session?.disconnect()
        }
    }

    /**
     * Transfers selected books to the Kindle via SFTP, then triggers a library rescan.
     *
     * @param thumbnailBytes optional pre-rendered thumbnail per book
     */
    suspend fun transferBooks(
        books: List<Book>,
        host: String,
        port: Int,
        user: String,
        pass: String,
        directories: List<String>,
        triggerRescan: Boolean,
        thumbnailBytes: Map<Int, ByteArray> = emptyMap(),
        onProgress: (SendProgress) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var session: Session? = null
        var sftpChannel: ChannelSftp? = null
        try {
            if (host.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("IP address cannot be empty"))
            }

            onProgress(SendProgress(SendStep.Connecting, 0, books.size))
            session = KindleSsh.connect(host, port, user, pass, 10000)

            sftpChannel = session.openChannel("sftp") as ChannelSftp
            sftpChannel.connect(10000)

            val createdDirectories = mutableSetOf<String>()

            var bytesWritten = 0L
            books.forEachIndexed { index, book ->
                val destinationDirectories = destinationsFor(book, directories)
                destinationDirectories.filter { createdDirectories.add(it) }.forEach { dir ->
                    runCatching { sftpChannel.stat(dir) }.onFailure { sftpChannel.mkdir(dir) }
                }
                val file = File(book.filePath)
                if (!file.exists()) {
                    throw java.io.FileNotFoundException("File not found: ${book.filePath}")
                }
                val bytesTotal = file.length() * destinationDirectories.size
                val bytes = ByteCounter(bytesTotal) { sent ->
                    onProgress(SendProgress(SendStep.Sending, index, books.size, book.title, sent, bytesTotal))
                }
                onProgress(SendProgress(SendStep.Sending, index, books.size, book.title, 0, bytesTotal))
                // This KOReader branch registers the KF8 provider as `.azw`, but not `.azw3`.
                // The payload is unchanged; the compatible extension lets its file browser list it.
                val remoteFileName = kindleFileName(book.fileName)

                destinationDirectories.forEach { destinationDirectory ->
                    val remotePath = "$destinationDirectory/$remoteFileName"
                    file.inputStream().use { inputStream ->
                        sftpChannel.put(inputStream, remotePath, bytes)
                    }

                    val remoteSize = sftpChannel.stat(remotePath).size
                    if (remoteSize != file.length()) {
                        throw IllegalStateException(
                            "Kindle could not verify $remoteFileName in $destinationDirectory"
                        )
                    }
                    bytesWritten += remoteSize
                }

                thumbnailBytes[book.uid]?.let { tBytes ->
                    val thumbName = book.kindleUuid?.let {
                        "thumbnail_${it}_EBOK_portrait.jpg"
                    } ?: "thumbnail_${book.uid}_EBOK_portrait.jpg"
                    try {
                        ByteArrayInputStream(tBytes).use { tStream ->
                            sftpChannel.put(tStream, "$THUMBNAILS_DIR/$thumbName")
                        }
                        Log.d(TAG, "Thumbnail uploaded: $thumbName")
                    } catch (e: Exception) {
                        Log.w(TAG, "Thumbnail upload failed for book id=${book.uid}: ${e.javaClass.simpleName}")
                    }
                }
            }

            onProgress(SendProgress(SendStep.Finishing, books.size, books.size))
            val syncChannel = session.openChannel("exec") as ChannelExec
            syncChannel.setCommand("sync")
            syncChannel.connect()
            val syncLimit = syncWaitMillis(bytesWritten)
            var syncElapsed = 0L
            while (!syncChannel.isClosed && syncElapsed < syncLimit) {
                Thread.sleep(100)
                syncElapsed += 100
            }
            // Every copy already matched its size on the Kindle, so a sync that is merely slow (old flash, big
            // batches) is not a failure: it keeps flushing on the Kindle. Only a sync that ran and failed is.
            if (!syncChannel.isClosed) {
                Log.w(TAG, "sync still running after ${syncLimit}ms for $bytesWritten bytes; files were verified")
            } else if (syncChannel.exitStatus != 0) {
                syncChannel.disconnect()
                throw IllegalStateException("Kindle did not finish saving the transferred files")
            }
            syncChannel.disconnect()

            if (triggerRescan) {
                onProgress(SendProgress(SendStep.Refreshing, books.size, books.size))
                val execChannel = session.openChannel("exec") as ChannelExec
                execChannel.setCommand(
                    // Firmware 5.x rescans documents/ on a simulated resume; shared fallback chain tries all methods.
                    DeviceCommandRunner.RESCAN_FALLBACK_SCRIPT + "; true"
                )
                execChannel.connect()
                var elapsed = 0
                while (!execChannel.isClosed && elapsed < 2000) {
                    Thread.sleep(100)
                    elapsed += 100
                }
                execChannel.disconnect()
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "SFTP transfer failed: ${e.message}", e)
            Result.failure(e)
        } finally {
            sftpChannel?.disconnect()
            session?.disconnect()
        }
    }

    /**
     * How long to wait for `sync` after writing [bytesWritten] bytes: 10 s, plus a second per MB written, up to a
     * minute. A 2012 Paperwhite needed more than 5 s to flush a 30 MB batch.
     */
    internal fun syncWaitMillis(bytesWritten: Long): Long =
        (10_000L + bytesWritten / 1_000_000L * 1_000L).coerceAtMost(60_000L)

    /**
     * Counts the bytes JSch reports for one book across all its copies and passes them on, at most once per
     * percent, so the UI isn't flooded with updates.
     */
    internal class ByteCounter(private val total: Long, private val report: (Long) -> Unit) : SftpProgressMonitor {
        private var sent = 0L
        private var lastPercent = -1L

        override fun init(op: Int, src: String?, dest: String?, max: Long) {}

        override fun count(count: Long): Boolean {
            sent += count
            val percent = if (total > 0) sent * 100 / total else 0
            if (percent != lastPercent) {
                lastPercent = percent
                report(sent)
            }
            return true
        }

        override fun end() {}
    }

    /** Downloads [remotePath] from the Kindle into [target] over SFTP (read-only on the Kindle). */
    suspend fun downloadFile(
        host: String,
        port: Int,
        user: String,
        pass: String,
        remotePath: String,
        target: File
    ): Result<File> = withContext(Dispatchers.IO) {
        var session: Session? = null
        var sftpChannel: ChannelSftp? = null
        try {
            session = KindleSsh.connect(host, port, user, pass, 10000)
            sftpChannel = session.openChannel("sftp") as ChannelSftp
            sftpChannel.connect(10000)
            target.parentFile?.mkdirs()
            val expected = sftpChannel.stat(remotePath).size
            target.outputStream().use { out -> sftpChannel.get(remotePath, out) }
            if (target.length() != expected) {
                target.delete()
                throw IllegalStateException("The file didn't copy completely.")
            }
            Result.success(target)
        } catch (e: Exception) {
            Log.e(TAG, "SFTP download failed: ${e.message}", e)
            target.delete()
            Result.failure(e)
        } finally {
            sftpChannel?.disconnect()
            session?.disconnect()
        }
    }
}
