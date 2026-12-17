package dev.marvinbarretto.jimbo

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.marvinbarretto.jimbo.telemetry.ScreenAllowlist
import dev.marvinbarretto.jimbo.telemetry.parseAllowlistBody
import dev.marvinbarretto.jimbo.telemetry.parseAllowlistOpen
import java.util.concurrent.TimeUnit

/**
 * The phone's copy of Localshout's Instagram allowlist (LOC-6703).
 *
 * The screen-capture service keeps only posts from handles on this list: venues,
 * artists, organisers and Instagram sources Localshout knows. It lives in shared
 * prefs — a small key-value file, the Android cousin of `localStorage` — because the
 * service reads it on every settle and it is a few dozen strings.
 *
 * FAILS CLOSED
 * Before the first successful fetch the list is empty, and an empty list captures
 * nothing. A failed or malformed fetch keeps the last good copy rather than wiping it.
 */
internal object ScreenAllowlistStore {
    private const val PREFS = "screen_allowlist"
    private const val KEY_HANDLES = "handles"
    private const val KEY_FETCHED_AT = "fetched_at"
    private const val KEY_OPEN = "open"

    fun load(context: Context): ScreenAllowlist {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ScreenAllowlist(prefs.getStringSet(KEY_HANDLES, emptySet()) ?: emptySet(), prefs.getBoolean(KEY_OPEN, false))
    }

    fun save(context: Context, handles: List<String>, open: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_HANDLES, handles.map { it.lowercase() }.toSet())
            .putBoolean(KEY_OPEN, open)
            .putLong(KEY_FETCHED_AT, nowMs)
            .apply()
    }

    fun fetchedAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_FETCHED_AT, 0L)
}

/**
 * Fetches the allowlist twice a day, and once whenever the capture service connects,
 * so a handle added in Localshout's admin reaches the phone within hours.
 */
class ScreenAllowlistWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!LocalShoutClient.isConfigured()) {
            Log.d(TAG, "no LocalShout ingest config; allowlist not fetched, capture stays off")
            return Result.success()
        }
        val (status, body) = LocalShoutClient.getAllowlist()
        if (status !in 200..299) {
            Log.w(TAG, "allowlist fetch failed ($status); keeping the last copy")
            return if (status == -1 || status >= 500) Result.retry() else Result.success()
        }
        val handles = parseAllowlistBody(body)
        if (handles == null) {
            Log.w(TAG, "allowlist body unreadable; keeping the last copy")
            return Result.success()
        }
        val open = parseAllowlistOpen(body)
        ScreenAllowlistStore.save(applicationContext, handles, open)
        Log.i(TAG, "allowlist: ${handles.size} handles, open=$open")
        return Result.success()
    }

    companion object {
        private const val TAG = "JimboScreen"
        private const val PERIODIC = "screen_allowlist"
        private const val NOW = "screen_allowlist_now"

        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        fun schedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.enqueueUniquePeriodicWork(
                PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ScreenAllowlistWorker>(12, TimeUnit.HOURS).setConstraints(network).build(),
            )
            wm.enqueueUniqueWork(
                NOW,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<ScreenAllowlistWorker>().setConstraints(network).build(),
            )
        }
    }
}
