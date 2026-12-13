package app.pagedrop.ui.connection

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

class ConnectionHintsTest {

    @Test
    fun authFailure_suggestsBlankPassword() {
        val hint = ConnectionHints.explain(RuntimeException("Auth fail"), 2222)
        assertTrue(hint.fix.contains("blank"))
    }

    @Test
    fun authFailure_onKoreaderPort_pointsAtLoginWithoutPassword() {
        val hint = ConnectionHints.explain(RuntimeException("Auth fail"), 2222)
        assertTrue(hint.fix.contains("Login without password"))
        assertFalse(hint.fix.contains("USBNetwork"))
        assertFalse(hint.fix.contains("key login"))
    }

    @Test
    fun authFailure_onPort22_givesUsbNetworkAdviceOnly() {
        val hint = ConnectionHints.explain(RuntimeException("Auth fail"), 22)
        assertTrue(hint.fix.contains("USBNetwork"))
        assertTrue(hint.fix.contains("root password"))
        assertFalse(hint.fix.contains("KOReader"))
    }

    @Test
    fun authFailure_withPhoneKey_explainsKeyLoginSeparately() {
        val hint = ConnectionHints.explain(com.jcraft.jsch.JSchException("Auth fail"), 2222, hasPhoneKey = true)
        assertTrue(hint.title.contains("key"))
        assertTrue(hint.fix.contains("Set up key login"))
    }

    @Test
    fun authFailure_onPort22_ignoresPhoneKey() {
        // Key login only works with KOReader's server, so USBNetwork advice wins.
        val hint = ConnectionHints.explain(RuntimeException("Auth fail"), 22, hasPhoneKey = true)
        assertTrue(hint.fix.contains("USBNetwork"))
    }

    @Test
    fun refused_mentionsPort() {
        val hint = ConnectionHints.explain(ConnectException("Connection refused"), 2222)
        assertTrue(hint.title.contains("2222"))
    }

    @Test
    fun refused_tellsUserToOpenKoreaderSshServer() {
        val hint = ConnectionHints.explain(ConnectException("Connection refused"), 2222)
        assertTrue(hint.fix.contains("KOReader"))
        assertTrue(hint.fix.contains("Network > SSH server"))
    }

    @Test
    fun timeout_suggestsSameWifi() {
        val hint = ConnectionHints.explain(SocketTimeoutException("timeout: socket is not established"), 22)
        assertTrue(hint.fix.contains("Wi-Fi"))
    }

    @Test
    fun unknownError_hasGenericHint() {
        val hint = ConnectionHints.explain(null, 22)
        assertTrue(hint.title.isNotBlank() && hint.fix.isNotBlank())
    }
}
