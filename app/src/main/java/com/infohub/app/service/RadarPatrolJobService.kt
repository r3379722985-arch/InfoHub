package com.infohub.app.service

import android.app.job.JobParameters
import android.app.job.JobService
import com.infohub.app.InfoHubApp
import com.infohub.app.net.CancellationToken
import com.infohub.app.widget.InfoHubWidgetProvider
import java.util.concurrent.ConcurrentHashMap

class RadarPatrolJobService : JobService() {

    private val activeTokens = ConcurrentHashMap<Int, CancellationToken>()

    override fun onStartJob(params: JobParameters?): Boolean {
        if (params == null) return false
        val app = application as? InfoHubApp ?: return false
        val jobId = params.jobId
        val token = CancellationToken()
        activeTokens.put(jobId, token)?.cancel()

        app.executor.execute {
            var shouldReschedule = false
            try {
                val summary = app.repository.refreshAllEnabledSources(token)
                if (!token.isCancelled) {
                    InfoHubWidgetProvider.requestUpdate(applicationContext)
                    if (summary.highScoreNewItems.isNotEmpty()) {
                        NotificationHelper.notifyHighScoreItems(
                            applicationContext,
                            summary.highScoreNewItems
                        )
                    }
                } else {
                    shouldReschedule = true
                }
            } catch (_: Throwable) {
                shouldReschedule = token.isCancelled
            } finally {
                activeTokens.remove(jobId, token)
                jobFinished(params, shouldReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        if (params != null) {
            activeTokens.remove(params.jobId)?.cancel()
        }
        return true
    }
}
