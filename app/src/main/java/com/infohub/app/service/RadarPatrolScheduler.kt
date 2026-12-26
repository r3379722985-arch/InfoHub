package com.infohub.app.service

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context

object RadarPatrolScheduler {

    const val JOB_ID = 2001
    const val JOB_ID_WIDGET_REFRESH = 2002
    private const val HOUR_MS = 3_600_000L

    fun syncSchedule(context: Context, intervalHours: Int) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return

        if (intervalHours <= 0) {
            if (scheduler.getPendingJob(JOB_ID) != null) {
                scheduler.cancel(JOB_ID)
            }
            return
        }

        val normalizedHours = when (intervalHours) {
            1, 3, 6 -> intervalHours
            else -> 3
        }
        val periodMs = normalizedHours * HOUR_MS

        val existing = scheduler.getPendingJob(JOB_ID)
        if (existing != null &&
            existing.intervalMillis == periodMs &&
            existing.isPersisted
        ) {
            return
        }

        val component = ComponentName(appCtx, RadarPatrolJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(periodMs)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()

        scheduler.schedule(jobInfo)
    }

    /**
     * Schedules an immediate one-shot JobScheduler task for manual widget refresh,
     * avoiding network I/O inside BroadcastReceiver.goAsync() (10s ANR limit).
     */
    fun scheduleImmediateWidgetRefresh(context: Context) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return

        val component = ComponentName(appCtx, RadarPatrolJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID_WIDGET_REFRESH, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setOverrideDeadline(0L)
            .build()

        scheduler.schedule(jobInfo)
    }
}
