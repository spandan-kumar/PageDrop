package app.pagedrop.ui.tools

import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtrasErrorsTest {

    @Test
    fun connectionProblem_usesConnectionHints() {
        val msg = ExtrasErrors.kindle(java.net.ConnectException("Connection refused"), 2222, "Couldn't install")
        assertTrue(msg, msg.contains("Nothing is listening on port 2222"))
    }

    @Test
    fun loginRejected_usesConnectionHints() {
        val msg = ExtrasErrors.kindle(JSchException("Auth fail"), 2222, "Couldn't install")
        assertTrue(msg, msg.contains("rejected the login"))
    }

    @Test
    fun missingFolder_isNotReportedAsConnectionProblem() {
        val msg = ExtrasErrors.kindle(SftpException(2, "No such file"), 2222, "Couldn't install the font")
        assertEquals("Couldn't install the font: the folder it goes into doesn't exist on the Kindle.", msg)
    }

    @Test
    fun wrappedCause_isFound() {
        val wrapped = IllegalStateException("boom", java.net.SocketTimeoutException("Read timed out"))
        assertTrue(ExtrasErrors.isConnectionProblem(wrapped))
        assertTrue(ExtrasErrors.kindle(wrapped, 2222, "X").contains("Can't reach the Kindle"))
    }

    @Test
    fun otherError_neverShowsRawText() {
        val msg = ExtrasErrors.kindle(IllegalStateException("java.lang.NullPointerException at foo"), 2222, "Couldn't send")
        assertFalse(msg.contains("NullPointer"))
        assertTrue(msg.startsWith("Couldn't send"))
    }
}
