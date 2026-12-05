package dev.marvinbarretto.jimbo.push

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import dev.marvinbarretto.jimbo.BuildConfig
import dev.marvinbarretto.jimbo.JimboClient
import dev.marvinbarretto.jimbo.telemetry.PushCollector
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Tells jimbo-api this install's FCM token (POST /api/push/devices), at launch and when the token changes. */
object PushRegistration {
    private const val WORK_NAME = "jimbo_push_register"
    private const val TOKEN_WORK_NAME = "jimbo_push_token"
    internal const val KEY_TOKEN = "token"

    /** At launch. A build with no google-services.json has no Firebase app: push is skipped. */
    fun start(context: Context) {
        val app = context.applicationContext
        if (FirebaseApp.getApps(app).isEmpty()) {
            Log.i(PUSH_TAG, "No google-services.json in this build: push skipped")
            return
        }
        // The token fetch is a job too, retried with backoff: on 5 Dec 2026 the first two fetches after an install
        // failed (FIS_AUTH_ERROR) and Firebase does not retry, so the phone stayed unregistered until a restart.
        // KEEP, so a relaunch does not reset a backoff already running.
        val request = OneTimeWorkRequestBuilder<PushTokenWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(TOKEN_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /** One token fetch: the token, or null to retry. [fetch] blocks until Firebase answers or throws. */
    internal fun fetchToken(fetch: () -> String): String? = try {
        fetch()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** One job at a time; the newest token replaces any still waiting. */
    fun enqueue(context: Context, token: String) {
        val request = OneTimeWorkRequestBuilder<PushRegistrationWorker>()
            .setInputData(Data.Builder().putString(KEY_TOKEN, token).build())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** One attempt: anything but a 2xx answer is retried. [post] is (path, jsonBody) -> (status, body). */
    suspend fun register(token: String, post: (String, String) -> Pair<Int, String>): ListenableWorker.Result {
        val body = JSONObject()
            .put("app", "jimbo-app")
            .put("device_id", BuildConfig.JIMBO_DEVICE_ID)
            .put("platform", "android")
            .put("token", token)
            .toString()
        return try {
            val (status, _) = withContext(Dispatchers.IO) { post("/api/push/devices", body) }
            if (status in 200..299) ListenableWorker.Result.success() else ListenableWorker.Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No log here (this runs on a plain JVM in tests): the worker logs the outcome.
            ListenableWorker.Result.retry()
        }
    }
}

class PushRegistrationWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val token = inputData.getString(PushRegistration.KEY_TOKEN) ?: return Result.failure()
        var status: Int? = null
        val result = PushRegistration.register(token) { path, body ->
            JimboClient.postJson(path, body).also { status = it.first }
        }
        val ok = result == Result.success()
        Log.i(PUSH_TAG, "register ok=$ok status=$status")
        PushEvents.record(applicationContext, PushCollector.register(ok, status, Instant.now()))
        return result
    }
}

class PushTokenWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val token = withContext(Dispatchers.IO) {
            PushRegistration.fetchToken { Tasks.await(FirebaseMessaging.getInstance().token, 60, TimeUnit.SECONDS) }
        }
        if (token == null) {
            Log.w(PUSH_TAG, "No FCM token yet (attempt ${runAttemptCount + 1}): retrying")
            return Result.retry()
        }
        PushRegistration.enqueue(applicationContext, token)
        return Result.success()
    }
}
