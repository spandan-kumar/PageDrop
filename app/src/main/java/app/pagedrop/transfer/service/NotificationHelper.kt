package app.pagedrop.transfer.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.pagedrop.R
import app.pagedrop.data.local.database.Book
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.ui.MainActivity
import app.pagedrop.ui.book.BookViewModel.SendFailure
import app.pagedrop.ui.book.sendFailureText
import java.util.concurrent.atomic.AtomicInteger

/** The notifications for sends to the Kindle. */
object NotificationHelper {
    /** Progress: quiet. (The id predates the results channel and is kept so existing settings carry over.) */
    private const val CHANNEL_ID = "pagedrop_transfer"
    /** Sent / couldn't send: a normal notification, so a failure is noticed. */
    private const val RESULTS_CHANNEL_ID = "pagedrop_send_results"
    const val PROGRESS_NOTIFICATION_ID = 1001
    const val RESULT_NOTIFICATION_ID = 1002

    fun createChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sending to your Kindle",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Progress and results of books sent to your Kindle"
            setShowBadge(false)
        }
        val results = NotificationChannel(
            RESULTS_CHANNEL_ID,
            "Send results",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Whether a book reached your Kindle, when PageDrop isn't open"
            setShowBadge(false)
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannels(listOf(channel, results))
    }

    /** Ongoing, while a send runs; also the foreground service notification. */
    fun progress(context: Context, progress: SendProgress): Notification {
        val fraction = progress.fraction
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Sending to your Kindle")
            .setContentText(progress.describe())
            .setContentIntent(openApp(context))
            .apply {
                if (fraction != null) setProgress(PROGRESS_MAX, (fraction * PROGRESS_MAX).toInt(), false)
                else setProgress(0, 0, true)
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun sent(context: Context, books: List<Book>): Notification =
        NotificationCompat.Builder(context, RESULTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Sent to your Kindle")
            .setContentText(books.singleOrNull()?.title ?: "${books.size} books")
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .setSilent(true)
            .build()

    fun failed(context: Context, reason: String): Notification =
        NotificationCompat.Builder(context, RESULTS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Couldn't send to your Kindle")
            .setContentText(reason)
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .build()

    /** Opens PageDrop like the launcher icon does: back where the user was, or the Library. */
    private fun openApp(context: Context): PendingIntent {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private const val PROGRESS_MAX = 1000
}

/** Posts send notifications, if the user allows them. Results are skipped while PageDrop is on screen. */
internal class AndroidSendNotifier(private val context: Context) : SendNotifier {
    private val manager = NotificationManagerCompat.from(context)
    @Volatile private var lastText: String? = null
    @Volatile private var lastPercent = -1
    @Volatile private var lastAt = 0L

    private fun allowed(): Boolean =
        manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    @SuppressLint("MissingPermission") // checked in allowed()
    private fun post(id: Int, notification: Notification) {
        if (allowed()) runCatching { manager.notify(id, notification) }
    }

    override fun progress(progress: SendProgress) {
        val text = progress.describe()
        val percent = progress.fraction?.let { (it * 100).toInt() } ?: -1
        val now = SystemClock.elapsedRealtime()
        // A new step or book shows at once; byte progress at most once a second.
        if (text == lastText && (percent == lastPercent || now - lastAt < 1000)) return
        lastText = text
        lastPercent = percent
        lastAt = now
        post(NotificationHelper.PROGRESS_NOTIFICATION_ID, NotificationHelper.progress(context, progress))
    }

    override fun progressDone() {
        lastText = null
        lastPercent = -1
        runCatching { manager.cancel(NotificationHelper.PROGRESS_NOTIFICATION_ID) }
    }

    override fun sent(job: SendJob) {
        if (AppForeground.isForeground) return
        post(NotificationHelper.RESULT_NOTIFICATION_ID, NotificationHelper.sent(context, job.books))
    }

    override fun failed(job: SendJob, failure: SendFailure) {
        if (AppForeground.isForeground) return
        post(NotificationHelper.RESULT_NOTIFICATION_ID, NotificationHelper.failed(context, sendFailureText(failure).title))
    }

    override fun clearResult() {
        runCatching { manager.cancel(NotificationHelper.RESULT_NOTIFICATION_ID) }
    }
}

/** Whether any PageDrop screen is visible; registered once in [app.pagedrop.PageDrop]. */
object AppForeground : Application.ActivityLifecycleCallbacks {
    private val started = AtomicInteger(0)

    val isForeground: Boolean get() = started.get() > 0

    fun register(app: Application) = app.registerActivityLifecycleCallbacks(this)

    override fun onActivityStarted(activity: Activity) {
        started.incrementAndGet()
    }

    override fun onActivityStopped(activity: Activity) {
        started.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}
}
