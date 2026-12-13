package app.pagedrop.transfer.service

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.pagedrop.transfer.sftp.SendProgress
import app.pagedrop.transfer.sftp.SendStep
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SendEntryPoint {
    fun sendCoordinator(): SendCoordinator
}

/**
 * Starts the single worker that drains the send queue. Unique work, appended: if the previous worker is still
 * finishing, the new one runs right after it (and finds the queue empty if the old one took everything).
 * Falls back to [fallback] (the app's own scope) if WorkManager can't take it.
 */
internal class WorkManagerSendScheduler(
    private val context: Context,
    private val fallback: () -> Unit,
) : SendScheduler {
    override fun startDrain() {
        try {
            val request = OneTimeWorkRequestBuilder<SendWorker>()
                // Expedited where quota allows; otherwise it still runs as normal work rather than failing.
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        } catch (e: Exception) {
            Log.w(TAG, "WorkManager unavailable, sending in the app instead: ${e.javaClass.simpleName}")
            fallback()
        }
    }

    private companion object {
        const val UNIQUE_NAME = "pagedrop_send"
        const val TAG = "SendScheduler"
    }
}

/**
 * A thin shell: becomes a foreground service (type dataSync) so Android keeps the process alive, then lets
 * [SendCoordinator.drain] send every waiting job. Sends asked for while it runs join the same queue, so they
 * are covered by the same foreground service even after the user has left the app. If the foreground service
 * is refused (started from the background on Android 12+), the sends still run as ordinary or expedited work.
 * Always succeeds: results live in the coordinator, and a failed worker would break the work queued behind it.
 */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val coordinator: SendCoordinator by lazy {
        EntryPointAccessors.fromApplication(applicationContext, SendEntryPoint::class.java).sendCoordinator()
    }

    override suspend fun doWork(): Result {
        try {
            if (!coordinator.hasPending()) return Result.success()
            try {
                setForeground(getForegroundInfo())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Sending without a foreground service: ${e.javaClass.simpleName}")
            }
            coordinator.drain()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "Send queue crashed: ${e.javaClass.simpleName}", e)
        }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val progress = coordinator.currentProgress() ?: SendProgress(SendStep.Checking, 0, 0)
        val notification = NotificationHelper.progress(applicationContext, progress)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NotificationHelper.PROGRESS_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NotificationHelper.PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val TAG = "SendWorker"
    }
}
