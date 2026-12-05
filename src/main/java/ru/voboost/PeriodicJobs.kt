package ru.voboost

import android.app.job.JobInfo
import android.app.job.JobScheduler

internal fun JobScheduler.ensurePeriodic(job: JobInfo): Int {
    val pending = getPendingJob(job.id)
    if (pending != null && pending.hasSamePeriodicConfiguration(job)) {
        return JobScheduler.RESULT_SUCCESS
    }
    return schedule(job)
}

@Suppress("DEPRECATION") // The app uses the API 28 network types.
private fun JobInfo.hasSamePeriodicConfiguration(job: JobInfo): Boolean =
    // Android scopes the stored network request to the app UID. Compare the
    // requested network type so that system-added scope does not reset the job.
    service == job.service &&
        isPersisted == job.isPersisted &&
        isPeriodic == job.isPeriodic &&
        intervalMillis == job.intervalMillis &&
        flexMillis == job.flexMillis &&
        initialBackoffMillis == job.initialBackoffMillis &&
        backoffPolicy == job.backoffPolicy &&
        networkType == job.networkType &&
        isRequireCharging == job.isRequireCharging &&
        isRequireBatteryNotLow == job.isRequireBatteryNotLow &&
        isRequireDeviceIdle == job.isRequireDeviceIdle &&
        isRequireStorageNotLow == job.isRequireStorageNotLow
