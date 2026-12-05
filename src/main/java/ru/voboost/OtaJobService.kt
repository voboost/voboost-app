package ru.voboost

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.voboost.ota.AndroidPackageUpdater
import ru.voboost.ota.LocalSocketDaemonOtaGateway
import ru.voboost.ota.OtaCoordinator
import ru.voboost.ota.OtaHttpTransport
import ru.voboost.ota.OtaRunResult
import ru.voboost.ota.OtaTransactionStore
import ru.voboost.ota.ReleaseSignatureVerifier
import ru.voboost.ota.parseHttpsUrl

internal fun interface OtaJobRunner {
    suspend fun run(): OtaRunResult
}

internal object OtaRuntime {
    /** One production runner per process; built off the main thread, reused for every job. */
    @Volatile
    private var cached: OtaJobRunner? = null

    @Volatile
    var testFactory: ((Context) -> OtaJobRunner?)? = null

    /** Static disabled state; never performs I/O and never calls the test factory. */
    fun isDisabled(): Boolean = testFactory == null && BuildConfig.OTA_DISABLED

    fun runner(context: Context): OtaJobRunner? {
        testFactory?.let { return it(context) }
        if (BuildConfig.OTA_DISABLED) return null
        return cached ?: synchronized(this) {
            cached ?: buildRunner(context.applicationContext).also { cached = it }
        }
    }

    private fun buildRunner(context: Context): OtaJobRunner {
        val publicKey =
            context.assets.open("config/release-public.pem").bufferedReader().use { it.readText() }
        val coordinator =
            OtaCoordinator(
                parseHttpsUrl(BuildConfig.CHANNEL_URL),
                ReleaseSignatureVerifier.fromPem(publicKey),
                OtaHttpTransport(),
                LocalSocketDaemonOtaGateway(),
                OtaTransactionStore(Paths(context)),
                AndroidPackageUpdater(context),
            )
        return OtaJobRunner(coordinator::run)
    }
}

/** JobScheduler owner for one bounded OTA attempt. */
class OtaJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeLock = Any()
    private var active: Job? = null
    internal var constructionDispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var jobFinisher: ((JobParameters, Boolean) -> Unit)? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (OtaRuntime.isDisabled()) {
            deploymentLog.waiting("channel-not-configured")
            return false
        }
        deploymentLog.recovered()
        val context = applicationContext
        var retry = true
        val launched: Job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val boundRunner =
                        withContext(constructionDispatcher) {
                            OtaRuntime.runner(context)
                        } ?: error("OTA runner is not available")
                    val result = boundRunner.run()
                    ensureActive()
                    retry = result is OtaRunResult.Retry || result is OtaRunResult.Failed
                    when (result) {
                        OtaRunResult.NoUpdate -> outcomeLog.waiting("up-to-date")
                        OtaRunResult.Retry -> outcomeLog.waiting("retry-required")
                        OtaRunResult.CandidatePending -> outcomeLog.waiting("candidate-pending")
                        OtaRunResult.CandidateAccepted -> {
                            outcomeLog.recovered()
                            Logger.info(LOG, "OTA candidate accepted")
                        }
                        OtaRunResult.SelfUpdateRequested -> {
                            outcomeLog.recovered()
                            Logger.info(LOG, "OTA app update requested")
                        }
                        is OtaRunResult.Failed -> {
                            outcomeLog.recovered()
                            Logger.error(LOG, "OTA job failed: ${result.reason}")
                        }
                    }
                } catch (_: CancellationException) {
                    Logger.debug(LOG, "OTA job cancelled")
                } catch (error: Exception) {
                    outcomeLog.recovered()
                    Logger.error(LOG, "OTA job failed: ${error.message}")
                }
            }
        synchronized(activeLock) {
            active = launched
        }
        // A stop can cancel the job before its body starts.
        launched.invokeOnCompletion { cause ->
            synchronized(activeLock) {
                if (active === launched) active = null
            }
            (jobFinisher ?: ::jobFinished)(params, retry || cause != null)
        }
        launched.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val job =
            synchronized(activeLock) {
                active.also { active = null }
            }
        job?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val LOG = "OtaJobService"
        val deploymentLog = LogEpisode { Logger.debug(LOG, it) }
        val outcomeLog = LogEpisode { Logger.debug(LOG, it) }
    }
}
