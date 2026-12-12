package app.pagedrop.ui.book

import app.pagedrop.data.local.database.Book
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.transfer.sftp.SendStep
import com.jcraft.jsch.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendStatusTest {

    @Test
    fun nothingInFlight_showsNoStrip() {
        assertNull(sendStatus(isConverting = false, progress = null))
    }

    @Test
    fun convertingAlone_isOneIndeterminateLine() {
        val status = sendStatus(isConverting = true, progress = null)!!
        assertEquals("Converting to Kindle format…", status.line)
        assertNull(status.fraction)
    }

    @Test
    fun sending_showsStepCountAndBytes() {
        val status = sendStatus(false, SendProgress(SendStep.Sending, 1, 5, "Emma", 1024, 2048))!!
        assertEquals("Sending 2 of 5: Emma", status.line)
        assertEquals("1.0 KB of 2.0 KB", status.detail)
        assertEquals(0.3f, status.fraction!!, 0.001f)
    }

    @Test
    fun sendingWhileConverting_mentionsBoth() {
        val status = sendStatus(true, SendProgress(SendStep.Connecting, 0, 2))!!
        assertEquals("Connecting to your Kindle…", status.line)
        assertEquals("Also converting a book…", status.detail)
        assertNull(status.fraction)
    }

    private fun failure(error: BookViewModel.TransferState.Error, port: Int = 2222, key: Boolean = false) =
        BookViewModel.SendFailure(error, listOf(Book(uid = 1, title = "T", author = "A", fileName = "f", filePath = "/f", format = "EPUB", fileSize = 1)), port, key)

    @Test
    fun notSetUp_offersConnectionSettings() {
        val text = sendFailureText(failure(BookViewModel.TransferState.Error("not set up", isConnectionProblem = true)))
        assertEquals("Your Kindle isn't set up yet", text.title)
        assertTrue(text.connection)
        assertNull(text.detail)
    }

    @Test
    fun loginRejected_usesHintForThePortAndKey() {
        val error = BookViewModel.TransferState.Error("x", true, com.jcraft.jsch.JSchException("Auth fail"))
        assertTrue(sendFailureText(failure(error, port = 22)).fix.contains("USBNetwork"))
        assertTrue(sendFailureText(failure(error, port = 2222, key = true)).fix.contains("Set up key login"))
    }

    @Test
    fun kindleFull_isPlainAndKeepsDetailAside() {
        val error = BookViewModel.TransferState.Error("x", false, SftpException(4, "Failure"))
        val text = sendFailureText(failure(error))
        assertEquals("The Kindle didn't save the whole book", text.title)
        assertFalse(text.connection)
        assertFalse(text.fix.contains("Failure"))
        assertEquals("Failure", text.detail)
    }

    @Test
    fun formatCopy_isTrueForKoreaderReaders() {
        assertFalse(keepNote("EPUB").contains("For KOReader."))
        assertTrue(keepNote("EPUB").contains("Kindle’s own reader"))
        assertTrue(otherFormatNote("CBZ").contains("KOReader opens CBZ"))
    }
}
