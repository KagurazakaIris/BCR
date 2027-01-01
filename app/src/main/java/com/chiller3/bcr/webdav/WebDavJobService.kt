// SPDX-License-Identifier: GPL-3.0-only

package com.chiller3.bcr.webdav

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.chiller3.bcr.Notifications
import com.chiller3.bcr.R
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

class WebDavJobService : JobService() {
    private class Run {
        val stopped = AtomicBoolean()
        lateinit var future: Future<*>
    }

    private val runs = mutableMapOf<Int, Run>()
    private val main = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        val network = params.network ?: return false
        val run = Run()
        runs[params.jobId] = run
        run.future = executor.submit {
            var retry = false
            try {
                val result = WebDavQueue(this).drain(
                    connect = { network.openConnection(it) as HttpURLConnection },
                    checkActive = {
                        if (run.stopped.get()) throw InterruptedIOException()
                    },
                )
                if (!run.stopped.get()) {
                    retry = result.retry
                    val notifications = Notifications(this)
                    if (result.archived) {
                        notifications.notifyWebDav(R.string.webdav_notification_success)
                    }
                    if (result.blocked) {
                        notifications.notifyWebDav(R.string.webdav_notification_failure, failed = true)
                    }
                }
            } catch (_: Exception) {
                if (!run.stopped.get()) {
                    Log.w(TAG, "Could not process WebDAV queue")
                    Notifications(this).notifyWebDav(R.string.webdav_notification_failure, failed = true)
                    retry = true
                }
            } finally {
                main.post {
                    if (runs[params.jobId] === run) {
                        runs.remove(params.jobId)
                        jobFinished(params, retry)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stop(runs.remove(params.jobId))
        return true
    }

    override fun onDestroy() {
        runs.values.forEach(::stop)
        runs.clear()
        super.onDestroy()
    }

    private fun stop(run: Run?) {
        run?.stopped?.set(true)
        run?.future?.cancel(true)
    }

    companion object {
        private const val TAG = "WebDavJobService"
        private const val IMMEDIATE = -3
        private const val RECOVERY = -4
        private val executor = Executors.newSingleThreadExecutor()
        private val scheduleLock = Any()

        internal fun schedule(context: Context, force: Boolean = false) = synchronized(scheduleLock) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, WebDavJobService::class.java)
            cancelLegacyJobs(scheduler, component)
            fun builder(id: Int) = JobInfo.Builder(id, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)

            // The periodic job also covers a new entry committed just as a running job finishes.
            if (scheduler.getPendingJob(RECOVERY) == null) {
                submit(scheduler, builder(RECOVERY).setPeriodic(30 * 60 * 1000L).build())
            }
            if (force || scheduler.getPendingJob(IMMEDIATE) == null) {
                submit(scheduler, builder(IMMEDIATE).build())
            }
        }

        private fun submit(scheduler: JobScheduler, job: JobInfo) {
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                Log.w(TAG, "Could not schedule WebDAV upload")
            }
        }

        internal fun cancel(context: Context) = synchronized(scheduleLock) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            cancelLegacyJobs(scheduler, ComponentName(context, WebDavJobService::class.java))
            scheduler.cancel(IMMEDIATE)
            scheduler.cancel(RECOVERY)
        }

        private fun cancelLegacyJobs(scheduler: JobScheduler, component: ComponentName) {
            // Positive IDs also belonged to per-recording transcription jobs.
            for (id in listOf(1, 2)) {
                if (scheduler.getPendingJob(id)?.service == component) scheduler.cancel(id)
            }
        }
    }
}
