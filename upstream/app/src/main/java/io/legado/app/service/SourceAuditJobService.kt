package io.legado.app.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.source.BookSourceCleanup
import io.legado.app.help.source.SourceAudit
import io.legado.app.help.source.SourceAuditGate
import io.legado.app.help.source.SourceAuditStore
import io.legado.app.help.source.SourceEndpointCheck
import io.legado.app.model.cloud.CloudReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx

/** A single persistent system job. No foreground notification, wake lock or private timer. */
class SourceAuditJobService : JobService() {
    companion object {
        internal const val ID = 0x534155
        private const val PERIOD = 15 * 60_000L
        private val scheduler get() = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        private fun enabled() = BookSourceCleanup.enabled && LocalConfig.privacyPolicyOk && !CloudReader.isEnabled()

        internal fun constraints(context: Context): JobInfo {
            val builder = JobInfo.Builder(ID, ComponentName(context, SourceAuditJobService::class.java))
                .setRequiresCharging(true).setPersisted(true).setPeriodic(PERIOD)
            if (Build.VERSION.SDK_INT >= 28) {
                builder.setRequiredNetwork(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED).build())
            } else builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            return builder.build()
        }

        internal fun scheduled(): Boolean = runCatching { scheduler.allPendingJobs.any { it.id == ID } }
            .getOrDefault(false)

        /** Called on IO after privacy acceptance, and after a settings change. */
        @Synchronized internal fun reconcile() {
            try {
                if (!enabled()) {
                    SourceAuditGate.stop()
                    scheduler.cancel(ID)
                } else if (!scheduled() && scheduler.schedule(constraints(appCtx)) != JobScheduler.RESULT_SUCCESS) {
                    AppLog.put("暂未安排后台书源校验，下次启动重试")
                }
            } catch (_: Exception) {
                AppLog.put("后台书源校验安排失败，下次启动重试")
            }
        }

        internal fun permitted(charging: Boolean, wifi: Boolean, unmetered: Boolean,
            validated: Boolean, cellular: Boolean, vpn: Boolean): Boolean =
            charging && wifi && unmetered && validated && !cellular && !vpn
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var current: Job? = null

    @Suppress("DEPRECATION")
    private fun available(params: JobParameters): Network? {
        if (!enabled()) return null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = when {
            Build.VERSION.SDK_INT >= 28 -> params.network?.takeIf { it == cm.activeNetwork }
            Build.VERSION.SDK_INT >= 23 -> cm.activeNetwork
            else -> cm.allNetworks.firstOrNull { cm.getNetworkInfo(it)?.type == ConnectivityManager.TYPE_WIFI }
        } ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val charging = if (Build.VERSION.SDK_INT >= 23) {
            (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging
        } else {
            val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0 &&
                battery?.getIntExtra(BatteryManager.EXTRA_STATUS, 0) in
                listOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
        }
        return network.takeIf {
            permitted(charging, caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (Build.VERSION.SDK_INT < 23 || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR), caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val wifi = available(params) ?: return@launch
                withTimeoutOrNull(180_000L) {
                    coroutineScope {
                        // Cancel even a slow in-flight GET if conditions change. The client is
                        // pinned to the original Wi-Fi network, including DNS resolution.
                        val monitor = launch {
                            while (isActive) {
                                delay(1_000)
                                if (available(params) != wifi) {
                                    this@coroutineScope.cancel()
                                    break
                                }
                            }
                        }
                        try {
                            SourceEndpointCheck.onNetwork(wifi).use { endpoint ->
                                SourceAudit(appDb, SourceAuditStore.local, endpoint,
                                    eligible = { available(params) == wifi }).runBatch()
                            }
                        } finally { monitor.cancel() }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AppLog.put("后台书源校验已暂停，稍后继续")
            }
        }
        if (!SourceAuditGate.claim(job)) {
            job.cancel()
            return false
        }
        current = job
        job.invokeOnCompletion {
            SourceAuditGate.release(job)
            main.post {
                if (current === job) {
                    current = null
                    jobFinished(params, false)
                }
            }
        }
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val stopped = current
        current = null
        stopped?.cancel()
        return false // Periodic jobs get their next scheduled window. Never spin on failure.
    }

    override fun onDestroy() {
        current = null
        scope.cancel()
        super.onDestroy()
    }
}
