package app.pagedrop.ui.tools

import app.pagedrop.ui.connection.ConnectionHints
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.SftpException

/** Plain-English messages for failures on the Extras and Articles screens, instead of raw exception text. */
internal object ExtrasErrors {

    const val NO_KINDLE = "No Kindle is set up yet. Connect your Kindle on the Kindle tab first."

    const val DOWNLOAD_FAILED = "Couldn't download it. Check this phone's internet connection and try again."

    /**
     * What went wrong while talking to the Kindle. Connection problems go through [ConnectionHints]; a file the
     * Kindle wouldn't save gets its own message, so a missing folder isn't reported as "can't connect".
     * [action] is a short lead-in like "Couldn't install the font".
     */
    fun kindle(error: Throwable?, port: Int, action: String): String {
        val sftp = error.findCause<SftpException>()
        return when {
            sftp != null -> when (sftp.id) {
                ChannelSftpNoSuchFile -> "$action: the folder it goes into doesn't exist on the Kindle."
                ChannelSftpPermissionDenied -> "$action: the Kindle didn't allow PageDrop to save it there."
                else -> "$action: the Kindle couldn't save the file. Check it has free space."
            }
            isConnectionProblem(error) -> {
                val hint = ConnectionHints.explain(connectionCause(error) ?: error, port)
                "${hint.title}. ${hint.fix}"
            }
            else -> "$action. Try again in a moment."
        }
    }

    internal fun isConnectionProblem(error: Throwable?): Boolean = connectionCause(error) != null

    /** The first exception in [error]'s cause chain that looks like a connection problem, so the hint matches it. */
    private fun connectionCause(error: Throwable?): Throwable? {
        var e = error
        while (e != null) {
            if (e is JSchException || e is java.net.SocketException || e is java.net.SocketTimeoutException ||
                e is java.net.UnknownHostException
            ) return e
            val msg = e.message.orEmpty().lowercase()
            if ("address cannot be empty" in msg || "timed out" in msg || "refused" in msg) return e
            e = e.cause
        }
        return null
    }

    private inline fun <reified T : Throwable> Throwable?.findCause(): T? {
        var e = this
        while (e != null) {
            if (e is T) return e
            e = e.cause
        }
        return null
    }

    // ChannelSftp.SSH_FX_NO_SUCH_FILE / SSH_FX_PERMISSION_DENIED
    private const val ChannelSftpNoSuchFile = 2
    private const val ChannelSftpPermissionDenied = 3
}
