package moe.antimony.hoshi.features.downloads

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.Lazy
import dagger.Module
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.InstallIn
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.MainActivity
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.ApplicationScope

/** What the system notification shows. [fraction] is null while the size is unknown. */
internal data class TransferNotice(val title: String, val fraction: Float? = null)

/**
 * A feature's download queue. It owns its items, their persisted state and how many run at once;
 * [BackgroundTransfers] only keeps the process alive around [run].
 */
internal interface TransferWork {
    /**
     * Works until nothing is left to transfer, on the main thread unless it switches itself.
     * Cancellation means the system stopped the work: keep the state, [run] is called again later,
     * possibly in a new process.
     */
    suspend fun run(report: (TransferNotice) -> Unit)

    /** The notification's Cancel action. */
    fun cancelAll()
}

/** Contribute with `@Binds @IntoMap @StringKey(key)`; a key must stay the same across app versions. */
@Module
@InstallIn(SingletonComponent::class)
internal interface TransferWorkModule {
    @Multibinds
    fun transferWork(): Map<String, @JvmSuppressWildcards TransferWork>
}

/**
 * Runs a [TransferWork] so that it survives screen lock, leaving the app and process death: as a
 * user-initiated data transfer job on Android 14+, and as a WorkManager worker with a `dataSync`
 * foreground service below, where such jobs don't exist and `dataSync` has no daily limit.
 */
@Singleton
internal class BackgroundTransfers @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val works: Map<String, @JvmSuppressWildcards Provider<TransferWork>>,
    private val workManager: Lazy<WorkManager>,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    private class Slot {
        val mutex = Mutex()
        var running = false
        var again = false
    }

    private val slots = works.keys.associateWith { Slot() }

    private val stopped = StoppedQueues(
        waiting = { if (hasTransferJobs) slots.keys.filterTo(mutableSetOf(), ::hasPendingJob) else emptySet() },
        isRunning = { slots.getValue(it).running },
        start = { start(it) },
    )

    fun work(key: String): TransferWork? = works[key]?.get()

    /**
     * Collect while the app is visible, the only time these jobs may be scheduled. A job that the
     * system stopped can stay ready without being started, or, on phones that freeze a locked app,
     * be dropped. WorkManager starts its work again by itself.
     */
    suspend fun startStoppedAgain() = stopped.startAgain()

    fun onStopped(key: String) = stopped.add(key)

    /** Call from a visible screen after adding items; a queue that already runs is asked to look again. */
    @MainThread
    fun start(key: String, estimatedBytes: Long? = null) {
        val slot = slots.getValue(key)
        if (slot.running) {
            slot.again = true
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            workManager.get().enqueueUniqueWork(
                key,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<TransferWorker>()
                    .setInputData(workDataOf(TransferKey to key))
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkRequest(anyNetwork(), NetworkType.CONNECTED)
                            .build(),
                    )
                    .build(),
            )
        } else if (!schedule(key, estimatedBytes)) {
            // The system only accepts these jobs from a visible app. Do what the process can.
            scope.launch { run(key) {} }
        }
    }

    /** True when the system will run, or is running, this queue. */
    suspend fun isScheduled(key: String): Boolean = when {
        slots.getValue(key).running -> true
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            hasPendingJob(key)
        else -> workManager.get().getWorkInfosForUniqueWorkFlow(key).first().any { !it.state.isFinished }
    }

    suspend fun run(key: String, report: (TransferNotice) -> Unit) {
        val slot = slots.getValue(key)
        slot.mutex.withLock {
            slot.running = true
            try {
                do {
                    slot.again = false
                    works.getValue(key).get().run(report)
                } while (slot.again)
            } finally {
                slot.running = false
            }
        }
    }

    /** The first notification must be there at once; later ones are limited to one a second. */
    suspend fun runWithNotification(key: String, show: suspend (Notification) -> Unit) = coroutineScope {
        val notice = MutableStateFlow<TransferNotice?>(null)
        val updates = launch {
            notice.collect {
                if (it != null) {
                    show(notification(key, it))
                    delay(1_000)
                }
            }
        }
        run(key) { notice.value = it }
        updates.cancel()
    }

    fun notification(key: String, notice: TransferNotice? = null): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(ChannelId, context.getString(R.string.downloads_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, TransferCancelReceiver::class.java).setData("transfer:$key".toUri()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val fraction = notice?.fraction
        return NotificationCompat.Builder(context, ChannelId)
            .setSmallIcon(R.drawable.ic_stat_hoshi)
            .setContentTitle(notice?.title ?: context.getString(R.string.downloads_channel))
            .setContentIntent(open)
            .setProgress(100, ((fraction ?: 0f) * 100).toInt().coerceIn(0, 100), fraction == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.action_cancel), cancel)
            .build()
    }

    fun notificationId(key: String): Int = NotificationIdBase + jobId(key)

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun schedule(key: String, estimatedBytes: Long?): Boolean {
        val job = JobInfo.Builder(jobId(key), ComponentName(context, TransferJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetwork(anyNetwork())
            .setEstimatedNetworkBytes(estimatedBytes ?: JobInfo.NETWORK_BYTES_UNKNOWN.toLong(), JobInfo.NETWORK_BYTES_UNKNOWN.toLong())
            .setExtras(PersistableBundle().apply { putString(TransferKey, key) })
            .setPersisted(true)
            .build()
        return jobScheduler().schedule(job) == JobScheduler.RESULT_SUCCESS
    }

    private val hasTransferJobs get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun hasPendingJob(key: String) = jobScheduler().getPendingJob(jobId(key)) != null

    // Its own namespace keeps these ids apart from WorkManager's.
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun jobScheduler(): JobScheduler =
        context.getSystemService(JobScheduler::class.java).forNamespace("transfers")

    // Stable across launches: pending jobs are found again by id.
    private fun jobId(key: String): Int = key.hashCode() and 0xffff

    companion object {
        const val TransferKey = "transfer"
        private const val ChannelId = "downloads"
        private const val NotificationIdBase = 0x20000

        /** A home server needs a network, not a validated internet connection. */
        private fun anyNetwork(): NetworkRequest = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
    }
}

/** The queues to start again once the app is visible. All calls on one thread. */
internal class StoppedQueues(
    /** Queues with a job that the system hasn't started, or not started again. */
    private val waiting: () -> Set<String>,
    private val isRunning: (String) -> Boolean,
    private val start: (String) -> Unit,
) {
    private val keys = MutableStateFlow(emptySet<String>())

    fun add(key: String) = keys.update { it + key }

    suspend fun startAgain() {
        keys.update { it + waiting() }
        keys.collect { found ->
            if (found.isEmpty()) return@collect
            // The system may be about to start the job itself.
            delay(DelayMillis)
            found.filterNot(isRunning).forEach(start)
            keys.update { it - found }
        }
    }

    companion object {
        const val DelayMillis = 1_000L
    }
}

// The jobs have their own namespace, so their ids can't meet WorkManager's.
@SuppressLint("SpecifyJobSchedulerIdRange")
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
@AndroidEntryPoint
internal class TransferJobService : JobService() {
    @Inject lateinit var transfers: BackgroundTransfers
    @Inject @ApplicationScope lateinit var scope: CoroutineScope
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val key = params.extras.getString(BackgroundTransfers.TransferKey)
        if (key == null || transfers.work(key) == null) return false
        fun show(notification: Notification) =
            setNotification(params, transfers.notificationId(key), notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        show(transfers.notification(key))
        running[params.jobId] = scope.launch {
            transfers.runWithNotification(key, ::show)
            running.remove(params.jobId)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val stopped = running.remove(params.jobId) ?: return true
        val key = params.extras.getString(BackgroundTransfers.TransferKey)
        scope.launch {
            stopped.cancelAndJoin()
            if (key != null && params.stopReason != JobParameters.STOP_REASON_USER) transfers.onStopped(key)
        }
        return true
    }
}

@HiltWorker
internal class TransferWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val transfers: BackgroundTransfers,
    @param:ApplicationScope private val scope: CoroutineScope,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val key = inputData.getString(BackgroundTransfers.TransferKey) ?: return Result.failure()
        if (transfers.work(key) == null) return Result.failure()
        showForeground(key, transfers.notification(key))
        withContext(scope.coroutineContext.minusKey(Job)) {
            transfers.runWithNotification(key) { showForeground(key, it) }
        }
        return Result.success()
    }

    private suspend fun showForeground(key: String, notification: Notification) {
        val id = transfers.notificationId(key)
        try {
            setForeground(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    ForegroundInfo(id, notification)
                },
            )
        } catch (_: IllegalStateException) {
            // Restarted in the background on Android 12+: continue as ordinary, time-limited work.
        }
    }
}

@AndroidEntryPoint
internal class TransferCancelReceiver : BroadcastReceiver() {
    @Inject lateinit var transfers: BackgroundTransfers

    override fun onReceive(context: Context, intent: Intent) {
        intent.data?.schemeSpecificPart?.let(transfers::work)?.cancelAll()
    }
}
