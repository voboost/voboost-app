package ru.voboost

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.net.NetworkCapabilities
import android.os.Parcel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = App::class)
class PeriodicJobSchedulerTest {
    private val app get() = RuntimeEnvironment.getApplication() as App
    private val scheduler get() = app.getSystemService(JobScheduler::class.java)

    @After
    fun stopLogger() {
        Logger.shutdown()
    }

    @Test
    fun processStartupPreservesThePreviouslyScheduledPeriodicJobs() {
        val ota = scheduler.getPendingJob(OtaScheduler.JOB_ID)!!
        val repair = scheduler.getPendingJob(ClusterScheduler.REPAIR_JOB_ID)!!
        val capabilities = ReflectionHelpers.getField<NetworkCapabilities>(ota.requiredNetwork, "networkCapabilities")
        // Android 9 JobStatus scopes the returned job to its source UID before it crosses Binder.
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(
            capabilities,
            "setSingleUid",
            ClassParameter.from(Int::class.javaPrimitiveType, app.applicationInfo.uid),
        )
        val storedOta = throughBinder(ota)
        val storedRepair = throughBinder(repair)
        scheduler.schedule(storedOta)
        scheduler.schedule(storedRepair)

        app.onCreate()

        assertSame(storedOta, scheduler.getPendingJob(OtaScheduler.JOB_ID))
        assertSame(storedRepair, scheduler.getPendingJob(ClusterScheduler.REPAIR_JOB_ID))
    }

    @Suppress("DEPRECATION") // Assert the API 28 network policy against the compile-SDK surface.
    @Test
    fun processStartupReplacesAnOtaJobWithADifferentNetworkPolicy() {
        val stale =
            JobInfo.Builder(OtaScheduler.JOB_ID, ComponentName(app, OtaJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(true)
                .setPeriodic(12 * 60 * 60 * 1000L)
                .build()
        scheduler.schedule(stale)

        app.onCreate()

        assertEquals(JobInfo.NETWORK_TYPE_ANY, scheduler.getPendingJob(OtaScheduler.JOB_ID)!!.networkType)
    }

    @Test
    fun processStartupReplacesARepairJobWithADifferentPeriod() {
        val stale =
            JobInfo.Builder(ClusterScheduler.REPAIR_JOB_ID, ComponentName(app, ClusterJobService::class.java))
                .setPersisted(true)
                .setPeriodic(30 * 60 * 1000L)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
        scheduler.schedule(stale)

        app.onCreate()

        assertEquals(15 * 60 * 1000L, scheduler.getPendingJob(ClusterScheduler.REPAIR_JOB_ID)!!.intervalMillis)
    }

    private fun throughBinder(job: JobInfo): JobInfo {
        val parcel = Parcel.obtain()
        try {
            job.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return JobInfo.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }
}
