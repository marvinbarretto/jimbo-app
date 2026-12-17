package dev.marvinbarretto.jimbo

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import android.util.Base64
import dev.marvinbarretto.jimbo.data.ScreenPostEntity
import dev.marvinbarretto.jimbo.data.StepsDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ScreenSyncWorker — drains the harvested-post queue to LocalShout.
 *
 * CONCEPT MAPPING (JS / Angular)
 * WorkManager is the OS's **durable job scheduler**. Closest web analogue is a
 * service worker's Background Sync: you describe the work and its constraints
 * ("only on a network"), and the system runs it later — after the app is closed,
 * after a reboot, whenever conditions are met. Unlike `setInterval`, it survives
 * the process dying, which is the whole point.
 *
 * `CoroutineWorker.doWork()` is a suspend function, so awaiting inside it is
 * ordinary `await`-style code rather than callbacks.
 *
 * DELETE-ON-CONFIRM
 * Rows leave the queue only after the server answers 2xx. Any other outcome —
 * offline, 500, timeout — increments `attempts` and leaves them queued, because
 * deleting on failure loses captures that can never be re-harvested: the post
 * has scrolled away and there is no URL to fetch it back from.
 *
 * SCREENSHOTS (LOC-6703)
 * A row may point at a JPEG file. A batch carries at most [MAX_IMAGES_PER_BATCH] of
 * them, read and base64-encoded only while the batch is built. A batch with images
 * counts as sent only when the answer says how many images it stored
 * (`images_stored`): a server without image support would drop the field, answer
 * 200, and the image would be lost with its row. Image files are deleted with their rows.
 *
 * ALLOWLIST AT SEND TIME TOO
 * The service filters before queueing; this is the second check, for rows queued
 * under an older, longer list. A row whose handle is no longer allowed is deleted
 * unsent. With no list at all, nothing is sent.
 */
class ScreenSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!LocalShoutClient.isConfigured()) {
            Log.d(TAG, "no LocalShout ingest config; skipping (set localshout.* in local.properties)")
            return Result.success()
        }

        val dao = StepsDatabase.getInstance(applicationContext).screenPostDao()

        val exhausted = dao.exhausted(MAX_ATTEMPTS)
        exhausted.forEach { deleteImage(it) }
        val dropped = dao.dropExhausted(MAX_ATTEMPTS)
        if (dropped > 0) {
            // Visible drops, never silent — the house rule for anything bounded.
            Log.w(TAG, "dropped $dropped post(s) after $MAX_ATTEMPTS failed attempts")
        }

        val allowlist = ScreenAllowlistStore.load(applicationContext)
        if (!allowlist.isUsable) {
            Log.d(TAG, "no allowlist yet; nothing sent")
            return Result.success()
        }

        val queued = dao.pendingBatch(BATCH_SIZE)
        val (allowed, refused) = queued.partition { allowlist.allows(it.handle) }
        if (refused.isNotEmpty()) {
            refused.forEach { deleteImage(it) }
            dao.deleteSent(refused.map { it.contentHash })
            Log.w(TAG, "deleted ${refused.size} queued post(s) no longer on the allowlist, unsent")
        }

        val batch = takeWithImageCap(allowed, MAX_IMAGES_PER_BATCH)
        if (batch.isEmpty()) return Result.success()
        val imageCount = batch.count { it.screenshotPath != null }

        val (status, body) = LocalShoutClient.postScreenBatch(
            buildPayload(batch, dropped + screenshotDrops.getAndSet(0))
        )
        val imagesConfirmed = imageCount == 0 || runCatching { JSONObject(body).has("images_stored") }.getOrDefault(false)

        return when {
            status in 200..299 && !imagesConfirmed -> {
                dao.incrementAttempts(batch.map { it.contentHash })
                Log.e(TAG, "server took the batch but did not confirm its $imageCount image(s); kept for retry → $body")
                Result.retry()
            }

            status in 200..299 -> {
                batch.forEach { deleteImage(it) }
                dao.deleteSent(batch.map { it.contentHash })
                Log.i(TAG, "synced ${batch.size} post(s), $imageCount image(s) → $body")
                // More may be queued than one batch holds; ask to run again soon.
                if (dao.pendingCount() > 0) Result.retry() else Result.success()
            }

            // 4xx means this batch will never be accepted — malformed or
            // unauthorised. Retrying forever would just burn battery, so count
            // it against the attempt budget and let dropExhausted clear it.
            status in 400..499 -> {
                dao.incrementAttempts(batch.map { it.contentHash })
                Log.e(TAG, "rejected ($status): $body")
                Result.success()
            }

            else -> {
                dao.incrementAttempts(batch.map { it.contentHash })
                Log.w(TAG, "sync failed ($status); ${batch.size} post(s) stay queued")
                Result.retry()
            }
        }
    }

    private fun buildPayload(batch: List<ScreenPostEntity>, dropped: Int): String {
        val records = JSONArray()
        batch.forEach { post ->
            records.put(
                JSONObject().apply {
                    put("content_hash", post.contentHash)
                    put("handle", post.handle)
                    put("kind_hint", post.kindHint)
                    put("captured_at", Instant.ofEpochMilli(post.capturedAt).toString())
                    // JSONObject.put(null) silently omits the key, so nulls are
                    // written explicitly — the server schema expects the field.
                    put("caption", post.caption ?: JSONObject.NULL)
                    put("caption_truncated", post.captionTruncated)
                    put("alt_text", post.altText ?: JSONObject.NULL)
                    put("location_name", post.locationName ?: JSONObject.NULL)
                    put("posted_at_label", post.postedAtLabel ?: JSONObject.NULL)
                    put("screenshot_b64", readImageBase64(post) ?: JSONObject.NULL)
                }
            )
        }

        return JSONObject().apply {
            put("device_id", BuildConfig.JIMBO_DEVICE_ID)
            put("dropped_since_last", dropped)
            put("records", records)
        }.toString()
    }

    /** A missing file sends the record text-only rather than failing the batch. */
    private fun readImageBase64(post: ScreenPostEntity): String? {
        val path = post.screenshotPath ?: return null
        return try {
            Base64.encodeToString(File(path).readBytes(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "image for ${post.contentHash} unreadable (${e.message}); sending text only")
            null
        }
    }

    private fun deleteImage(post: ScreenPostEntity) {
        post.screenshotPath?.let { File(it).delete() }
    }

    companion object {
        private const val TAG = "JimboScreen"
        private const val WORK_NAME = "screen_sync"
        private const val WORK_NAME_NOW = "screen_sync_now"

        /** Matches the server schema's `records` ceiling. */
        private const val BATCH_SIZE = 50
        private const val MAX_ATTEMPTS = 5

        /**
         * Five ~400 KB JPEGs base64 to under 3 MB: one POST stays far below Cloud
         * Run's 32 MiB request limit and survives a weak mobile signal.
         */
        internal const val MAX_IMAGES_PER_BATCH = 5

        /** Screenshots the service's throttle refused, reported with the next batch. */
        val screenshotDrops = AtomicInteger(0)

        /**
         * Oldest-first prefix of [rows] holding at most [maxImages] rows with an image;
         * text rows after the cap still ride along. Pure, so it is unit-tested.
         */
        internal fun takeWithImageCap(rows: List<ScreenPostEntity>, maxImages: Int): List<ScreenPostEntity> {
            var images = 0
            return rows.filter { row ->
                if (row.screenshotPath == null) true
                else if (images < maxImages) { images++; true } else false
            }
        }

        /** Send soon after a screenshot, rather than waiting up to 15 minutes. */
        fun syncSoon(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_NOW,
                androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<ScreenSyncWorker>()
                    .setInitialDelay(2, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }

        /**
         * 15 minutes is WorkManager's minimum periodic interval — the OS refuses
         * anything shorter to protect battery. Nothing here is time-critical:
         * the extraction drain on the server runs hourly anyway.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ScreenSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
