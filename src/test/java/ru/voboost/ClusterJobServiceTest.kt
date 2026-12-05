package ru.voboost

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import ru.voboost.cluster.ClusterDeliveryResult
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ClusterJobServiceTest {
    @After fun reset() {
        ClusterRuntime.testFactory = null
    }

    @Test fun activeDeliveryIsNotCancelledAndRetryCompletionSchedulesTheLatchedWake() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = deferWake()
        val release = CompletableDeferred<Unit>()
        val started = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val retryObserved = AtomicBoolean(false)
        val deferredAtFinish = AtomicBoolean(false)
        ClusterRuntime.testFactory = {
            ClusterJobRunner {
                started.countDown()
                try {
                    release.await()
                    throw java.io.IOException("offline")
                } catch (error: CancellationException) {
                    cancelled.set(true)
                    throw error
                }
            }
        }
        val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
        service.jobFinisher = { _, retry ->
            // JobService sends its framework callback through the main looper.
            Handler(Looper.getMainLooper()).post {
                retryObserved.set(retry)
                deferredAtFinish.set(wakeLatency(scheduler) == 120_000L)
            }
        }
        try {
            assertTrue(service.onStartJob(params(ClusterScheduler.WAKE_JOB_ID)))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(service.onStopJob(params(ClusterScheduler.REPAIR_JOB_ID)))
            assertEquals(JobScheduler.RESULT_SUCCESS, ClusterScheduler.wake(context))
            assertFalse(cancelled.get())
            assertEquals(120_000L, wakeLatency(scheduler))
            release.complete(Unit)
            assertTrue(await { wakeLatency(scheduler) == 0L })
            assertTrue(retryObserved.get())
            assertTrue(deferredAtFinish.get())
            assertFalse(cancelled.get())
        } finally {
            release.complete(Unit)
            service.onDestroy()
        }
    }

    @Test fun asyncOutcomesFinishOnceWithTheExpectedRetryDecision() {
        complete(false) { ClusterDeliveryResult.COMPLETE }
        complete(true) { ClusterDeliveryResult.RETRY }
        complete(true) { throw java.io.IOException("offline") }
        complete(true) { withTimeout(0) { awaitCancellation() } }
    }

    @Test fun stopWithSeparateParametersCancelsTheMatchingJob() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = deferWake()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        ClusterRuntime.testFactory = {
            ClusterJobRunner {
                started.countDown()
                try {
                    awaitCancellation()
                } finally {
                    cancelled.countDown()
                }
            }
        }
        val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
        val finishes = ConcurrentLinkedQueue<JobParameters>()
        service.jobFinisher = { params, _ -> finishes.add(params) }
        try {
            assertTrue(service.onStartJob(params(ClusterScheduler.WAKE_JOB_ID)))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(JobScheduler.RESULT_SUCCESS, ClusterScheduler.wake(context))

            assertTrue(service.onStopJob(params(ClusterScheduler.WAKE_JOB_ID)))
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(await { wakeLatency(scheduler) == 0L })
            assertTrue(finishes.isEmpty())
        } finally {
            service.onDestroy()
        }
    }

    @Test fun immediateStopRequestsRetryWithoutReportingCompletion() {
        val context = RuntimeEnvironment.getApplication()
        repeat(10) {
            val scheduler = deferWake()
            ClusterRuntime.testFactory = { ClusterJobRunner { awaitCancellation() } }
            val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
            val finishes = ConcurrentLinkedQueue<JobParameters>()
            service.jobFinisher = { params, _ -> finishes.add(params) }
            try {
                assertTrue(service.onStartJob(params(ClusterScheduler.WAKE_JOB_ID)))
                assertEquals(JobScheduler.RESULT_SUCCESS, ClusterScheduler.wake(context))
                assertTrue(service.onStopJob(params(ClusterScheduler.WAKE_JOB_ID)))
                assertTrue(await { wakeLatency(scheduler) == 0L })
                assertTrue(finishes.isEmpty())
            } finally {
                service.onDestroy()
            }
        }
    }

    @Test fun supersededRunCannotFinishTheReplacementOrReleaseItsWakeEarly() {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = deferWake()
        val started = CountDownLatch(1)
        val cleaningUp = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        ClusterRuntime.testFactory = {
            ClusterJobRunner {
                started.countDown()
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleaningUp.countDown()
                        release.await()
                    }
                }
            }
        }
        val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
        val finishes = ConcurrentLinkedQueue<Pair<JobParameters, Boolean>>()
        service.jobFinisher = { params, retry -> finishes.add(params to retry) }
        val replacement = params(ClusterScheduler.WAKE_JOB_ID)
        try {
            assertTrue(service.onStartJob(params(ClusterScheduler.WAKE_JOB_ID)))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(JobScheduler.RESULT_SUCCESS, ClusterScheduler.wake(context))
            assertTrue(service.onStartJob(replacement))
            assertTrue(cleaningUp.await(5, TimeUnit.SECONDS))
            assertTrue(await { finishes.isNotEmpty() })
            assertEquals(listOf(replacement to true), finishes.toList())
            assertEquals(120_000L, wakeLatency(scheduler))
            release.complete(Unit)
            assertTrue(await { wakeLatency(scheduler) == 0L })
            assertEquals(listOf(replacement to true), finishes.toList())
        } finally {
            release.complete(Unit)
            service.onDestroy()
        }
    }

    @Test fun staleQueuedCompletionDoesNotRemoveTheReplacement() {
        val main = shadowOf(Looper.getMainLooper())
        val oldRelease = CompletableDeferred<Unit>()
        val newRelease = CompletableDeferred<Unit>()
        val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
        val finishes = ConcurrentLinkedQueue<Pair<JobParameters, Boolean>>()
        service.jobFinisher = { params, retry -> finishes.add(params to retry) }
        val replacement = params(ClusterScheduler.WAKE_JOB_ID)
        ClusterRuntime.testFactory = {
            ClusterJobRunner {
                oldRelease.await()
                ClusterDeliveryResult.COMPLETE
            }
        }
        main.idle()
        try {
            assertTrue(service.onStartJob(params(ClusterScheduler.WAKE_JOB_ID)))
            oldRelease.complete(Unit)
            assertTrue(await(drainMain = false) { !main.isIdle })
            ClusterRuntime.testFactory = {
                ClusterJobRunner {
                    newRelease.await()
                    ClusterDeliveryResult.COMPLETE
                }
            }
            assertTrue(service.onStartJob(replacement))
            main.idle()
            assertTrue(finishes.isEmpty())
            newRelease.complete(Unit)
            assertTrue(await { finishes.isNotEmpty() })
            assertEquals(listOf(replacement to false), finishes.toList())
        } finally {
            oldRelease.complete(Unit)
            newRelease.complete(Unit)
            service.onDestroy()
        }
    }

    private fun complete(
        expected: Boolean,
        run: suspend () -> ClusterDeliveryResult,
    ) {
        ClusterRuntime.testFactory = { ClusterJobRunner { run() } }
        val service = Robolectric.buildService(ClusterJobService::class.java).create().get()
        val finishes = ConcurrentLinkedQueue<Pair<JobParameters, Boolean>>()
        service.jobFinisher = { params, retry -> finishes.add(params to retry) }
        val start = params(ClusterScheduler.WAKE_JOB_ID)
        try {
            assertTrue(service.onStartJob(start))
            assertTrue(await { finishes.isNotEmpty() })
            assertEquals(listOf(start to expected), finishes.toList())
        } finally {
            service.onDestroy()
        }
    }

    private fun params(id: Int): JobParameters = Mockito.mock(JobParameters::class.java).also { Mockito.`when`(it.jobId).thenReturn(id) }

    private fun deferWake(): JobScheduler {
        val context = RuntimeEnvironment.getApplication()
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
        scheduler.schedule(
            JobInfo.Builder(ClusterScheduler.WAKE_JOB_ID, ComponentName(context, ClusterJobService::class.java))
                .setMinimumLatency(120_000).build(),
        )
        return scheduler
    }

    private fun wakeLatency(scheduler: JobScheduler): Long = scheduler.getPendingJob(ClusterScheduler.WAKE_JOB_ID)!!.minLatencyMillis

    private fun await(
        drainMain: Boolean = true,
        condition: () -> Boolean,
    ): Boolean {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            if (drainMain) main.idle()
            if (condition()) return true
            Thread.sleep(1)
        } while (System.nanoTime() < deadline)
        return false
    }
}
