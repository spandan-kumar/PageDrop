package app.pagedrop.ui.book

import app.pagedrop.ui.connection.ConnectionHints
import com.jcraft.jsch.SftpException

/**
 * What the "Couldn't send" dialog says.
 * @property title the headline; [fix] the one thing to do about it.
 * @property detail the technical message, shown only when the user asks for it.
 * @property connection the Kindle couldn't be reached or set up: offer Connection settings next to Retry.
 */
internal data class SendFailureText(
    val title: String,
    val fix: String,
    val detail: String?,
    val connection: Boolean,
)

internal fun sendFailureText(failure: BookViewModel.SendFailure): SendFailureText {
    val error = failure.error
    val cause = error.cause
    val detail = cause?.let { it.localizedMessage ?: it.javaClass.simpleName }?.takeIf { it.isNotBlank() }
    if (error.isConnectionProblem) {
        if (cause == null) {
            return SendFailureText(
                "Your Kindle isn't set up yet",
                "Add your Kindle's address, then send again.",
                null,
                connection = true,
            )
        }
        val hint = ConnectionHints.explain(cause, failure.port, failure.hasPhoneKey)
        return SendFailureText(hint.title, hint.fix, detail, connection = true)
    }
    val sftp = generateSequence(cause) { it.cause }.filterIsInstance<SftpException>().firstOrNull()
    val message = cause?.message.orEmpty().lowercase()
    val (title, fix) = when {
        cause is app.pagedrop.transfer.service.SendStoppedException ->
            "Android stopped the send before it finished" to "Tap Retry to send again."
        cause is java.io.FileNotFoundException ->
            "A book's file is missing from this phone" to "Delete that book from PageDrop and add it again."
        sftp?.id == SFTP_NO_SUCH_FILE ->
            "A folder PageDrop sends to isn't on the Kindle" to "Check the send folders in Settings, then try again."
        sftp?.id == SFTP_PERMISSION_DENIED ->
            "The Kindle didn't let PageDrop save there" to "Check the send folders in Settings, then try again."
        sftp != null || "could not verify" in message || "did not finish saving" in message ->
            "The Kindle didn't save the whole book" to "Check the Kindle has free space, then try again."
        else -> "Couldn't send to your Kindle" to "Something went wrong while copying. Try again."
    }
    return SendFailureText(title, fix, detail, connection = false)
}

// ChannelSftp.SSH_FX_NO_SUCH_FILE / SSH_FX_PERMISSION_DENIED
private const val SFTP_NO_SUCH_FILE = 2
private const val SFTP_PERMISSION_DENIED = 3
