package app.pagedrop.transfer.sftp

/** Where a send to the Kindle is. Plain data, so it can travel from a background worker to the UI. */
enum class SendStep {
    /** Checking that the Kindle answers before anything is copied. */
    Checking,

    /** Logging in to the Kindle. */
    Connecting,

    /** Copying book [SendProgress.current] + 1 of [SendProgress.total]. */
    Sending,

    /** Making sure the Kindle has saved the files. */
    Finishing,

    /** Asking the Kindle to refresh its home-screen library. */
    Refreshing,
}

/**
 * @property current books already sent (0-based index of the book being sent while [step] is [SendStep.Sending]).
 * @property bookTitle the book being sent, if any.
 * @property bytesSent bytes of the current book copied so far (all its copies together); 0 when unknown.
 * @property bytesTotal bytes the current book needs in all; 0 when unknown.
 */
data class SendProgress(
    val step: SendStep,
    val current: Int,
    val total: Int,
    val bookTitle: String? = null,
    val bytesSent: Long = 0,
    val bytesTotal: Long = 0,
) {
    /** Share of the whole send that is done, 0..1, counting the current book's bytes; null while nothing can be counted. */
    val fraction: Float?
        get() = when {
            total <= 0 -> null
            step == SendStep.Checking || step == SendStep.Connecting -> null
            step == SendStep.Finishing || step == SendStep.Refreshing -> 1f
            else -> {
                val partial = if (bytesTotal > 0) (bytesSent.toFloat() / bytesTotal).coerceIn(0f, 1f) else 0f
                ((current + partial) / total).coerceIn(0f, 1f)
            }
        }

    /** One plain line for the status strip, e.g. "Sending 2 of 5: Emma". */
    fun describe(): String = when (step) {
        SendStep.Checking -> "Checking your Kindle is there…"
        SendStep.Connecting -> "Connecting to your Kindle…"
        SendStep.Sending -> {
            val count = if (total > 1) "Sending ${(current + 1).coerceAtMost(total)} of $total" else "Sending"
            bookTitle?.takeIf { it.isNotBlank() }?.let { "$count: $it" } ?: "$count…"
        }
        SendStep.Finishing -> "Saving on the Kindle…"
        SendStep.Refreshing -> "Refreshing the Kindle's library…"
    }
}
