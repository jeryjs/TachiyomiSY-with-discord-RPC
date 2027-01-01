package eu.kanade.tachiyomi.translation

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.asFlow
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import mihon.core.metro.metroGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.sy.SYMR

/**
 * Foreground worker owning the translation queue's run (DownloadWorker pattern). Stops when the queue is
 * empty, when cancelled (pause), or when the network no longer fits (offline, or not on Wi-Fi with the
 * downloads "Only on Wi-Fi" setting). Network changes arrive by callback, no polling.
 */
class TranslationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val bt: BackgroundTranslation = context.metroGraph<TranslationGraph>().backgroundTranslation

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(null)

    private fun foregroundInfo(text: String?): ForegroundInfo {
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManager.IMPORTANCE_LOW)
                .setName(applicationContext.stringResource(SYMR.strings.translation_notification_channel))
                .build(),
        )
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle(applicationContext.stringResource(SYMR.strings.translation_notification_translating))
            .setContentText(text)
            // Sumi --> Sumi monochrome mark (filled bubble, knocked-out 墨, ink-drop tail)
            .setSmallIcon(R.drawable.ic_sumi_notification)
            // Sumi <--
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            n,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
    }

    override suspend fun doWork(): Result {
        if (!bt.enabled) return Result.failure()
        if (networkIssue(currentNetwork()) != null) return Result.retry()
        try {
            setForeground(foregroundInfo(null))
        } catch (e: IllegalStateException) {
            // Not allowed from the background on Android 12+: keep running as a regular worker.
        }
        val result = coroutineScope {
            val progress = launch {
                bt.queue.queue.map { q ->
                    q.firstNotNullOfOrNull { it.state as? QueuedTranslation.State.Running }?.let { r ->
                        val item = q.first { it.state === r }
                        applicationContext.stringResource(
                            SYMR.strings.translation_notification_progress,
                            item.task.chapterName,
                            r.done,
                            r.total,
                        )
                    }
                }.distinctUntilChanged().collect { text ->
                    runCatching { setForeground(foregroundInfo(text)) }
                }
            }
            val run = async { bt.queue.run() }
            val net = async { networkFlow().first { it != null } }
            val lostNetwork = select {
                run.onAwait {
                    net.cancel()
                    false
                }
                net.onAwait {
                    run.cancel()
                    true
                }
            }
            progress.cancel()
            // Network gone or not Wi-Fi: WorkManager resumes once its network constraint holds again.
            if (lostNetwork) Result.retry() else Result.success()
        }
        return result
    }

    private fun currentNetwork(): NetworkCapabilities? {
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
    }

    private fun networkIssue(caps: NetworkCapabilities?): String? = when {
        caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "offline"
        bt.wifiOnly && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "not on Wi-Fi"
        else -> null
    }

    /** Current network issue, re-evaluated on every default-network change. */
    private fun networkFlow(): Flow<String?> = callbackFlow {
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(networkIssue(caps))
            }

            override fun onLost(network: Network) {
                trySend(networkIssue(currentNetwork()))
            }
        }
        trySend(networkIssue(currentNetwork()))
        cm.registerDefaultNetworkCallback(cb)
        awaitClose { cm.unregisterNetworkCallback(cb) }
    }

    companion object {
        private const val TAG = "TranslationWorker"
        private const val CHANNEL = "translation_channel"
        private const val NOTIFICATION_ID = -5031

        fun start(context: Context, wifiOnly: Boolean) {
            val request = OneTimeWorkRequestBuilder<TranslationWorker>()
                .addTag(TAG)
                .setConstraints(constraints(wifiOnly))
                .build()
            // Only called when no run is picking up chapters (see BackgroundTranslation.start), so replacing
            // never interrupts work; it also restarts a worker that is just finishing.
            WorkManager.getInstance(context).enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        /**
         * Wi-Fi only means the Wi-Fi or Ethernet transport, as [networkIssue] and the downloader check it, not
         * "unmetered": a metered Wi-Fi (phone hotspot) must not hold the worker back forever.
         */
        internal fun constraints(wifiOnly: Boolean): Constraints {
            val builder = Constraints.Builder()
            if (!wifiOnly) return builder.setRequiredNetworkType(NetworkType.CONNECTED).build()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return builder.setRequiredNetworkType(NetworkType.UNMETERED).build()
            val wifi = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                // a VPN on top of Wi-Fi (Tailscale to the PC) must still count; the builder requires NOT_VPN by default
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            return builder.setRequiredNetworkRequest(wifi, NetworkType.UNMETERED).build()
        }

        fun stop(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(TAG)
        }

        fun isRunningFlow(context: Context): Flow<Boolean> = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(TAG)
            .asFlow()
            .map { list -> list.any { it.state == WorkInfo.State.RUNNING } }
    }
}
