package ru.voboost

import android.app.job.JobParameters
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.voboost.ota.OtaRunResult
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class OtaJobServiceTest {
    @After
    fun resetRuntime() {
        OtaRuntime.testFactory = null
        Logger.shutdown()
    }

    @Test
    fun typedFailuresRemainErrorRecordsForEveryAttempt() {
        val reason = "signature verification failed\ntoken=private-token password=private-password Authorization: Bearer private-auth"
        val records =
            loggedOutcomes("error") {
                repeat(2) {
                    assertCompletion(expectedRetry = true) { OtaRunResult.Failed(reason) }
                }
            }

        assertEquals(2, records.size)
        records.forEach { record ->
            assertEquals("error", record.getString("level"))
            assertEquals("OtaJobService", record.getString("component"))
            val message = record.getString("message")
            assertTrue(message.contains("signature verification failed\n"))
            assertTrue(message.contains("[REDACTED]"))
            assertFalse(message.contains("private-token"))
            assertFalse(message.contains("private-password"))
            assertFalse(message.contains("private-auth"))
        }
    }

    @Test
    fun expectedOutcomesLogTransitionsAcrossJobsAndOnlyMilestonesAtInfo() {
        assertCompletion(expectedRetry = false) { OtaRunResult.CandidateAccepted }
        val records =
            loggedOutcomes("debug") {
                repeat(2) { assertCompletion(expectedRetry = false) { OtaRunResult.NoUpdate } }
                repeat(2) { assertCompletion(expectedRetry = true) { OtaRunResult.Retry } }
                repeat(2) { assertCompletion(expectedRetry = false) { OtaRunResult.CandidatePending } }
                assertCompletion(expectedRetry = false) { OtaRunResult.CandidateAccepted }
                assertCompletion(expectedRetry = false) { OtaRunResult.NoUpdate }
                assertCompletion(expectedRetry = false) { OtaRunResult.SelfUpdateRequested }
            }

        val info = records.filter { it.getString("level") == "info" }
        assertEquals(
            listOf("OTA candidate accepted", "OTA app update requested"),
            info.map { it.getString("message") },
        )
        val waits = records.filter { it.getString("message").startsWith("waiting:") }
        assertEquals(
            listOf("waiting: up-to-date", "waiting: retry-required", "waiting: candidate-pending", "waiting: up-to-date"),
            waits.map { it.getString("message") },
        )
        assertTrue(waits.all { it.getString("level") == "debug" })
        assertTrue(records.none { it.getString("level") == "error" })
    }

    private fun loggedOutcomes(
        level: String,
        run: () -> Unit,
    ): List<JSONObject> {
        val parent = File("build/test-work").absoluteFile.apply { mkdirs() }
        val directory = Files.createTempDirectory(parent.toPath(), "ota-job-logging-").toFile()
        try {
            Logger.init(directory, level)
            run()
            Logger.shutdown()
            return directory.listFiles().orEmpty().filter { it.extension == "jsonl" }
                .flatMap { it.readLines() }.map(::JSONObject)
                .filter { it.getString("component") == "OtaJobService" }
        } finally {
            Logger.shutdown()
            directory.deleteRecursively()
        }
    }

    @Test
    fun jobRunsOneInjectedBoundedAttempt() {
        val called = CountDownLatch(1)
        OtaRuntime.testFactory = {
            OtaJobRunner {
                called.countDown()
                OtaRunResult.NoUpdate
            }
        }
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()

        assertTrue(service.onStartJob(Mockito.mock(JobParameters::class.java)))
        assertTrue(called.await(5, TimeUnit.SECONDS))
        service.onDestroy()
    }

    @Test
    fun enabledJobKeepsRunnerConstructionAndBlockingWorkOffTheCallerThread() {
        val caller = Thread.currentThread()
        val constructionThread = AtomicReference<Thread>()
        val runnerThread = AtomicReference<Thread>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()
        val params = Mockito.mock(JobParameters::class.java)
        service.jobFinisher = { _, _ -> finished.countDown() }
        OtaRuntime.testFactory = {
            constructionThread.set(Thread.currentThread())
            OtaJobRunner {
                runnerThread.set(Thread.currentThread())
                entered.countDown()
                if (Thread.currentThread() !== caller) {
                    check(release.await(5, TimeUnit.SECONDS))
                }
                OtaRunResult.NoUpdate
            }
        }

        try {
            assertTrue(service.onStartJob(params))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue("construction ran on the JobScheduler caller", constructionThread.get() !== caller)
            assertTrue("runner ran on the JobScheduler caller", runnerThread.get() !== caller)
            assertEquals(1L, finished.count)
            assertTrue(service.onStopJob(params))
        } finally {
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            service.onDestroy()
        }
    }

    @Test
    fun disabledJobCompletesSynchronouslyWithoutAsyncOwnership() {
        assumeTrue(BuildConfig.OTA_DISABLED)
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()

        assertFalse(service.onStartJob(Mockito.mock(JobParameters::class.java)))
        service.onDestroy()
    }

    @Test
    fun asyncOutcomesAndExceptionsFinishExactlyOnce() {
        assertCompletion(expectedRetry = false) { OtaRunResult.NoUpdate }
        assertCompletion(expectedRetry = true) { OtaRunResult.Failed("malformed transaction") }
        assertCompletion(expectedRetry = true) { throw IOException("daemon IPC") }
        assertCompletion(expectedRetry = true, cancel = true) { awaitCancellation() }
    }

    private fun assertCompletion(
        expectedRetry: Boolean,
        cancel: Boolean = false,
        run: suspend () -> OtaRunResult,
    ) {
        OtaRuntime.testFactory = { OtaJobRunner(run) }
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()
        val completed = CountDownLatch(1)
        var count = 0
        var retry: Boolean? = null
        service.jobFinisher = { _, value ->
            count++
            retry = value
            completed.countDown()
        }
        val params = Mockito.mock(JobParameters::class.java)
        assertTrue(service.onStartJob(params))
        if (cancel) service.onStopJob(params)
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertEquals(1, count)
        assertEquals(expectedRetry, retry)
        service.onDestroy()
    }

    @Test
    fun lateCompletionOfStoppedJobDoesNotConsumeNewJobsCompletion() {
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        OtaRuntime.testFactory = {
            OtaJobRunner {
                oldEntered.countDown()
                check(releaseOld.await(5, TimeUnit.SECONDS))
                OtaRunResult.NoUpdate
            }
        }
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()
        val oldParams = Mockito.mock(JobParameters::class.java)
        val newParams = Mockito.mock(JobParameters::class.java)
        val oldDone = CountDownLatch(1)
        val newDone = CountDownLatch(1)
        val completions = java.util.concurrent.ConcurrentHashMap<JobParameters, Boolean>()
        service.jobFinisher = { params, retry ->
            completions[params] = retry
            if (params === oldParams) oldDone.countDown()
            if (params === newParams) newDone.countDown()
        }

        try {
            assertTrue(service.onStartJob(oldParams))
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
            assertTrue(service.onStopJob(oldParams))
            OtaRuntime.testFactory = { OtaJobRunner { OtaRunResult.NoUpdate } }
            assertTrue(service.onStartJob(newParams))
            assertTrue(newDone.await(5, TimeUnit.SECONDS))
            assertEquals(mapOf(newParams to false), completions)
        } finally {
            releaseOld.countDown()
            service.onDestroy()
        }
        assertTrue(oldDone.await(5, TimeUnit.SECONDS))
        assertEquals(mapOf(oldParams to true, newParams to false), completions)
    }

    @Test
    fun runnerConstructionFailureCompletesAsRetry() {
        assertConstructionFailureCompletesAsRetry(IOException("runner build failed"))
    }

    @Test
    fun runnerConstructionCancellationCompletesAsRetry() {
        assertConstructionFailureCompletesAsRetry(kotlinx.coroutines.CancellationException("construction cancelled"))
    }

    private fun assertConstructionFailureCompletesAsRetry(failure: Exception) {
        OtaRuntime.testFactory = { throw failure }
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()
        val completed = CountDownLatch(1)
        var count = 0
        var retry: Boolean? = null
        service.jobFinisher = { _, value ->
            count++
            retry = value
            completed.countDown()
        }
        assertTrue(service.onStartJob(Mockito.mock(JobParameters::class.java)))
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        service.onDestroy()
        assertEquals(1, count)
        assertEquals(true, retry)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationWhileConstructionIsSuspendedFinishesExactlyOnceAsRetry() {
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        var calls = 0
        OtaRuntime.testFactory = {
            calls++
            OtaJobRunner { error("runner must not execute") }
        }
        val service = Robolectric.buildService(OtaJobService::class.java).create().get()
        service.constructionDispatcher = dispatcher
        val completed = CountDownLatch(1)
        var count = 0
        var retry: Boolean? = null
        service.jobFinisher = { _, value ->
            count++
            retry = value
            completed.countDown()
        }
        val params = Mockito.mock(JobParameters::class.java)
        assertTrue(service.onStartJob(params))
        assertEquals("construction dispatcher has not run yet", 0, calls)
        assertTrue(service.onStopJob(params))
        dispatcher.scheduler.runCurrent()
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertEquals(1, count)
        assertEquals(true, retry)
        assertEquals("cancelled construction must not invoke the factory", 0, calls)
        service.onDestroy()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, count)
    }
}
