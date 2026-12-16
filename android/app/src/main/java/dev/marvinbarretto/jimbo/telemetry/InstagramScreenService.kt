package dev.marvinbarretto.jimbo.telemetry

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import dev.marvinbarretto.jimbo.BuildConfig
import dev.marvinbarretto.jimbo.ScreenAllowlistStore
import dev.marvinbarretto.jimbo.ScreenAllowlistWorker
import dev.marvinbarretto.jimbo.ScreenSyncWorker
import java.io.File
import org.json.JSONObject
import java.util.Collections
import dev.marvinbarretto.jimbo.data.ScreenPostEntity
import dev.marvinbarretto.jimbo.data.StepsDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * InstagramScreenService — the Instagram screen-capture channel.
 *
 * WHAT IT DOES TODAY (LOC-6703, 11 Dec 2026)
 * Watches Instagram's accessibility event stream, waits for the human to stop
 * scrolling, then reads the visible posts out of the node tree. Only posts from
 * handles on Localshout's allowlist ([ScreenAllowlistStore]) are queued; every
 * other account is dropped here and never touches the database. When the screen
 * shows an allowlisted story (alone) or an allowlisted post whose caption is
 * missing or cut short, it takes a screenshot of **Instagram's window only**
 * (`takeScreenshotOfWindow`, so a notification sliding over it is not in the
 * image), checks the same post is still on screen afterwards, crops a feed post
 * to its media block, and queues the JPEG with the record. Rules:
 * [chooseScreenshotTarget]; budget: [ScreenshotThrottle], 100 an hour.
 *
 * WHY METADATA ONLY, MEASURED
 * Captions are a weak lane and the numbers say so. Of the captions Instagram
 * renders, ~51% are collapsed behind "… more" (median 74 chars) and expanding
 * one needs a tap, which the posture forbids. Stories carry no caption at all —
 * their content is purely pixels. Instagram's own image OCR is absent from the
 * tree (4 of 212 posts, and those were "Photo by X, N likes" attributions, not
 * OCR). So text is a bonus; the image is the real payload, and capturing it is
 * a separate, deliberately-gated step.
 *
 * WHAT AN AccessibilityService IS (concept mapping)
 * - It is a **system-level event listener**, closest thing in web-land to a
 *   `document.addEventListener` that the browser installs for you *across every
 *   page* — except the user must explicitly grant it in Settings → Accessibility,
 *   and the OS, not us, decides which apps' events reach the callback.
 * - `res/xml/instagram_screen_service.xml` is the **subscription declaration**:
 *   which packages, which event types, how aggressively to coalesce. Think of it
 *   as the options object you'd pass to `addEventListener` — but read by the OS at
 *   bind time, so it is a *capability boundary*, not a runtime filter we could bug.
 * - `onAccessibilityEvent` is the callback. It runs on the **main thread**, exactly
 *   like a DOM handler — so it must stay cheap. Anything slow (M2's tree walk,
 *   M4's screenshot) goes onto a coroutine, never inline here.
 * - `onServiceConnected` / `onUnbind` are the lifecycle pair — `ngOnInit` /
 *   `ngOnDestroy`. Timers armed in the first must be torn down in the second or
 *   they leak past the service's life.
 *
 * DEBOUNCING, ANDROID-STYLE
 * There is no `setTimeout`. The equivalent is a `Handler` bound to a `Looper`
 * (a message queue for a thread) plus `postDelayed`. Re-arming a debounce is
 * `removeCallbacks(runnable)` then `postDelayed(runnable, delay)` — the same
 * clearTimeout/setTimeout pair, spelled differently. Two timers run here:
 *   - settle (~700ms) — the human stopped scrolling
 *   - idle (~30s)     — the human left Instagram
 * The decision of what a fired timer *means* lives in [InstagramScreenTracker],
 * which is pure and unit-tested; this class only owns the wiring.
 *
 * POSTURE
 * Scoped by the OS to `com.instagram.android` alone, on Marvin's own device,
 * observing his own normal usage. It never injects input — nothing scrolls by
 * itself. See docs/plans/2026-07-29-jimbo-app-screen-capture-spec.md (LocalShout).
 */
private const val TAG = "JimboScreen"

/**
 * Re-enter M2a observation mode: log the whole node tree instead of harvested
 * posts. Flip this on when Instagram ships an update and the harvest goes empty —
 * the structure is the thing you need to see at that point, not the results.
 */
private const val DUMP_RAW_TREE = false

/** Screenshots are scaled to this width: the vision model downsizes past ~1568 px tall anyway. */
private const val MAX_IMAGE_WIDTH_PX = 720
private const val JPEG_QUALITY = 80

class InstagramScreenService : AccessibilityService() {

    // Bound to the main looper because that is the thread onAccessibilityEvent
    // arrives on — posting from and to the same thread means no synchronisation
    // is needed around the tracker's mutable state.
    private val handler = Handler(Looper.getMainLooper())

    // Background scope for tree walks. SupervisorJob so one failed walk does not
    // tear down the scope — closest analogue is an unhandled rejection in one
    // promise not killing the others.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val tracker = InstagramScreenTracker()

    private val throttle = ScreenshotThrottle()
    private val recentFrames = RecentFrames()
    /** Image keys ([HarvestedPost.imageKey]) imaged in this service's life: one per post, one per carousel page. */
    private val imaged: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** One screenshot in flight at a time; the OS also refuses calls under ~1 s apart. */
    @Volatile private var capturing = false
    /** Size of the debug dump folder; -1 until first counted. */
    @Volatile private var debugBytes = -1L

    private val settleRunnable = Runnable {
        val report = tracker.onSettleDeadline(System.currentTimeMillis()) ?: return@Runnable
        // The burst is closed; its ceiling timer is now moot.
        handler.removeCallbacks(churnRunnable)
        logSettle(report)
    }

    // Armed once when a burst opens and never re-armed by later events — a ceiling,
    // not a debounce. Without it, a continuously-updating screen (video, fast fling)
    // never goes quiet and so never harvests at all. See DEFAULT_MAX_BURST_MS.
    private val churnRunnable = Runnable {
        val report = tracker.onChurnDeadline(System.currentTimeMillis()) ?: return@Runnable
        logSettle(report)
    }

    private fun logSettle(report: SettleReport) {
        Log.d(
            TAG,
            "settle session=${report.sessionId} " +
                "kind=${if (report.forced) "forced-churn" else "quiet"} " +
                "burst=${report.burstDurationMs}ms " +
                "window=${report.windowChanges} content=${report.contentChanges}"
        )
        dumpTreeForObservation(report)
    }

    /**
     * M2b: harvest posts from the settled tree and log what we got.
     *
     * Set [DUMP_RAW_TREE] to re-enter M2a observation mode — a full structural
     * dump, needed whenever Instagram changes and the harvester stops matching.
     * It is off by default because it prints every text node on screen; the
     * harvest logs only post-shaped content, which is both quieter and narrower.
     */
    private fun dumpTreeForObservation(report: SettleReport) {
        if (!BuildConfig.DEBUG) return

        // The walk is dozens-to-hundreds of IPC calls into Instagram's process.
        // onAccessibilityEvent and the timers all run on the main thread; doing this
        // there would jank the phone he is holding. Hence the IO dispatcher.
        scope.launch {
            val root = try {
                rootInActiveWindow
            } catch (e: Exception) {
                Log.w(TAG, "tree unavailable for session=${report.sessionId}: ${e.message}")
                return@launch
            }

            if (root == null) {
                // Expected sometimes — the window can go away between settling and walking.
                Log.d(TAG, "tree session=${report.sessionId} — no active window root")
                return@launch
            }

            val node = AccessibilityNodeView(root)

            if (DUMP_RAW_TREE) {
                val dump = dumpTree(node, expectedPackage = INSTAGRAM_PACKAGE)
                Log.d(TAG, "tree session=${report.sessionId} ${dump.summary()}")
                if (dump.rejectedPackage != null) return@launch
                // One node per line: logcat truncates around 4k per entry, and a
                // feed tree easily exceeds that as a single blob.
                dump.lines.forEach { Log.d(TAG, it) }
                return@launch
            }

            if (node.packageName != INSTAGRAM_PACKAGE) return@launch

            val posts = harvestPosts(node)
            val allowlist = ScreenAllowlistStore.load(applicationContext)
            // Read before the lane runs: the dump keeps every account, so it is taken from
            // the same tree but never goes near the upload queue.
            val frame = debugFrame(node, posts, allowlist, report)
            val target = harvestForUpload(posts, allowlist, report.sessionId)
            if (target != null) frame?.put("screenshotDecision", "take @${target.post.handle}")

            if (frame == null && target == null) return@launch
            val upload = target?.takeIf {
                throttle.tryAcquire(System.currentTimeMillis()).also { ok ->
                    if (!ok) {
                        ScreenSyncWorker.screenshotDrops.incrementAndGet()
                        Log.w(TAG, "screenshot budget spent ($DEFAULT_SCREENSHOTS_PER_HOUR/h); @${it.handle()} not imaged")
                    }
                }
            }
            if (root.packageName?.toString() != INSTAGRAM_PACKAGE || capturing) {
                upload?.let { throttle.refund() }
                frame?.let { writeFrame(it, null) }
                return@launch
            }
            val rootBounds = Rect().also { root.getBoundsInScreen(it) }
            captureWindow(root.windowId, upload, frame, NodeBounds(rootBounds.left, rootBounds.top, rootBounds.right, rootBounds.bottom))
        }
    }

    private fun ScreenshotTarget.handle() = post.handle

    /**
     * The upload lane: allowlisted posts into the queue, and the post to screenshot if any.
     * The allowlist is its privacy wall: anything off it stops here, before the database,
     * and is logged only as a count (no friend's handle in logcat).
     */
    private suspend fun harvestForUpload(posts: List<HarvestedPost>, allowlist: ScreenAllowlist, sessionId: Long): ScreenshotTarget? {
        if (posts.isEmpty()) {
            Log.d(TAG, "harvest session=$sessionId — no posts on screen")
            return null
        }
        val kept = posts.filter { allowlist.allows(it.handle) }
        Log.d(
            TAG,
            "harvest session=$sessionId posts=${posts.size} allowlisted=${kept.size} " +
                "(list of ${allowlist.size})"
        )
        if (kept.isEmpty()) return null

        // A story's text row carries nothing (no caption in the viewer, and its
        // date is relative) unless Instagram gave it alt text; its screenshot
        // row is the payload. Queuing both left an empty twin per frame.
        enqueue(kept.filter { it.kind != PostKind.STORY || it.altText != null })
        kept.forEach { post ->
            Log.d(
                TAG,
                "  post ${post.contentHash} @${post.handle} kind=${post.kind.wireValue()} " +
                    "when=\"${post.postedAtLabel}\" caption=${captionState(post)}"
            )
        }

        val screen = resources.displayMetrics
        val decision = decideScreenshot(posts, allowlist, screen.widthPixels, screen.heightPixels) { imaged.contains(it) }
        if (decision is ScreenshotDecision.Skip) {
            Log.d(TAG, "no screenshot: ${decision.reason}")
            return null
        }
        return (decision as ScreenshotDecision.Take).target
    }

    /** This settle's debug record, or null when the dump is off or the screen is private. */
    private fun debugFrame(node: NodeView, posts: List<HarvestedPost>, allowlist: ScreenAllowlist, report: SettleReport): JSONObject? {
        if (!SCREEN_DEBUG_DUMP) return null
        privateScreenReason(node)?.let {
            Log.d(TAG, "dump skipped: $it")
            return null
        }
        val screen = resources.displayMetrics
        val decision = decideScreenshot(posts, allowlist, screen.widthPixels, screen.heightPixels) { imaged.contains(it) }
        return JSONObject()
            .put("capturedAt", System.currentTimeMillis())
            .put("session", report.sessionId)
            .put("forced", report.forced)
            .put("screenWidth", screen.widthPixels)
            .put("screenHeight", screen.heightPixels)
            .put("screenshotDecision", (decision as? ScreenshotDecision.Skip)?.reason ?: "take")
            .put("posts", postsToJson(posts, allowlist))
            .put("nodes", treeToJson(node))
    }

    /** `<time>.json` and, when there is one, `<time>.jpg` of the whole window. */
    private fun writeFrame(frame: JSONObject, image: Bitmap?) {
        try {
            val dir = File(noBackupFilesDir, "screen-debug").apply { mkdirs() }
            if (debugBytes < 0) debugBytes = dir.listFiles()?.sumOf { it.length() } ?: 0L
            if (debugBytes >= SCREEN_DEBUG_MAX_BYTES) {
                Log.w(TAG, "dump folder is full; pull it and clear it")
                return
            }
            val stamp = frame.getLong("capturedAt")
            if (image != null) {
                val jpg = File(dir, "$stamp.jpg")
                jpg.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                debugBytes += jpg.length()
            }
            val json = File(dir, "$stamp.json")
            json.writeText(frame.put("image", image != null).toString())
            debugBytes += json.length()
            Log.d(TAG, "dump $stamp posts=${frame.getJSONArray("posts").length()} nodes=${frame.getJSONArray("nodes").length()} image=${image != null}")
        } catch (e: Exception) {
            Log.w(TAG, "dump not written: ${e.message}")
        }
    }

    /**
     * Screenshot Instagram's window and queue the image for [target].
     *
     * `takeScreenshotOfWindow` (API 34) captures one window's pixels and nothing
     * layered over it — the status bar, a heads-up notification and the keyboard
     * are other windows. The callback hands back a GPU-backed buffer; copying it
     * into an ordinary bitmap is what makes it croppable and compressible.
     */
    private fun captureWindow(windowId: Int, target: ScreenshotTarget?, frame: JSONObject?, windowBounds: NodeBounds) {
        capturing = true
        try {
            takeScreenshotOfWindow(windowId, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bitmap = try {
                        Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        result.hardwareBuffer.close()
                    }
                    if (bitmap == null) {
                        capturing = false
                        target?.let { throttle.refund() }
                        frame?.let { f -> scope.launch { writeFrame(f.put("captureError", "empty"), null) } }
                        Log.w(TAG, "screenshot came back empty")
                        return
                    }
                    scope.launch {
                        try {
                            frame?.let { writeFrame(it, bitmap) }
                            if (target != null && !storeScreenshot(bitmap, target, windowBounds)) throttle.refund()
                        } catch (e: Exception) {
                            target?.let { throttle.refund() }
                            Log.w(TAG, "screenshot not stored: ${e.message}")
                        } finally {
                            bitmap.recycle()
                            capturing = false
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    capturing = false
                    target?.let { throttle.refund() }
                    frame?.let { f -> scope.launch { writeFrame(f.put("captureError", errorCode), null) } }
                    Log.w(TAG, "screenshot refused by the OS (code $errorCode)")
                }
            })
        } catch (e: Exception) {
            capturing = false
            target?.let { throttle.refund() }
            frame?.let { writeFrame(it.put("captureError", e.message), null) }
            Log.w(TAG, "screenshot call failed: ${e.message}")
        }
    }

    /**
     * Second look, crop, encode, queue. The screen is read again after the capture:
     * if Instagram is no longer in front or the post has gone, the image is thrown
     * away — it might show something else.
     */
    /** True when an image was kept; false when it was thrown away (its budget slot is refunded). */
    private suspend fun storeScreenshot(full: Bitmap, target: ScreenshotTarget, windowBounds: NodeBounds): Boolean {
        val again = try { rootInActiveWindow } catch (_: Exception) { null }
        val stillThere = again != null &&
            again.packageName?.toString() == INSTAGRAM_PACKAGE &&
            harvestPosts(AccessibilityNodeView(again)).any {
                // A feed crop may sit beside an unlisted neighbour, so the picture must not
                // have moved: a scroll mid-capture would crop someone else's pixels.
                it.imageKey == target.post.imageKey && (target.crop == null || it.mediaBounds == target.crop)
            }
        if (!stillThere) {
            Log.d(TAG, "screenshot discarded: @${target.post.handle} moved or left the screen during capture")
            return false
        }

        // Node bounds are screen coordinates; the window's pixels start at its own corner.
        val cropped = target.crop?.let { crop ->
            val local = NodeBounds(
                crop.left - windowBounds.left, crop.top - windowBounds.top,
                crop.right - windowBounds.left, crop.bottom - windowBounds.top,
            )
            val c = clampCrop(local, full.width, full.height) ?: run {
                Log.d(TAG, "screenshot discarded: @${target.post.handle} mostly off screen")
                return false
            }
            Bitmap.createBitmap(full, c.left, c.top, c.width, c.height)
        } ?: full

        val image = scaleToWidth(cropped, MAX_IMAGE_WIDTH_PX)
        val frameHash = averageHash(greyThumbnail(image))

        val dao = StepsDatabase.getInstance(applicationContext).screenPostDao()
        val post = target.post
        val hash = if (post.kind == PostKind.STORY) {
            if (recentFrames.isRepeat(post.handle, frameHash)) {
                Log.d(TAG, "screenshot discarded: @${post.handle} story frame already imaged")
                return false
            }
            storyFrameHash(post, frameHash)
        } else {
            post.imageKey
        }

        val dir = File(filesDir, "screen").apply { mkdirs() }
        val file = File(dir, "$hash.jpg")
        file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }

        val attached = dao.attachScreenshot(hash, file.absolutePath)
        if (attached == 0) {
            val inserted = dao.insertAll(listOf(toEntity(post, System.currentTimeMillis()).copy(contentHash = hash, screenshotPath = file.absolutePath)))
            if (inserted.firstOrNull() == -1L) {
                // A row with this hash already has an image: keep that one.
                file.delete()
                return false
            }
        }
        imaged.add(post.imageKey)
        recentFrames.remember(post.handle, frameHash)
        Log.i(TAG, "screenshot @${post.handle} kind=${post.kind.wireValue()} ${image.width}x${image.height} ${file.length() / 1024} KB → $hash")
        ScreenSyncWorker.syncSoon(applicationContext)
        return true
    }

    private fun scaleToWidth(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val height = (bitmap.height * maxWidth.toFloat() / bitmap.width).toInt()
        return Bitmap.createScaledBitmap(bitmap, maxWidth, height, true)
    }

    /** 8×8 greyscale thumbnail for [averageHash]. */
    private fun greyThumbnail(bitmap: Bitmap): IntArray {
        val thumb = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        val pixels = IntArray(64).also { thumb.getPixels(it, 0, 8, 0, 0, 8, 8) }
        return IntArray(64) { i ->
            val p = pixels[i]
            (((p shr 16) and 0xff) * 299 + ((p shr 8) and 0xff) * 587 + (p and 0xff) * 114) / 1000
        }
    }

    /**
     * Queue harvested posts for LocalShout.
     *
     * The DAO's primary key is the content hash with an IGNORE conflict policy,
     * so re-harvesting a post that is still on screen is a no-op at the database
     * level — no "have I already got this?" check is needed here.
     */
    private suspend fun enqueue(posts: List<HarvestedPost>) {
        val dao = StepsDatabase.getInstance(applicationContext).screenPostDao()
        val now = System.currentTimeMillis()
        dao.insertAll(posts.map { toEntity(it, now) })
    }

    private fun toEntity(post: HarvestedPost, now: Long) = ScreenPostEntity(
        contentHash = post.contentHash,
        handle = post.handle,
        kindHint = post.kind.wireValue(),
        capturedAt = now,
        caption = post.caption,
        captionTruncated = post.captionTruncated,
        altText = post.altText,
        locationName = post.locationName,
        postedAtLabel = post.postedAtLabel,
    )

    /** Whether the caption is usable, a stub, or absent — the M2a headline finding. */
    private fun captionState(post: HarvestedPost): String = when {
        post.caption == null -> "none"
        post.captionTruncated -> "TRUNCATED(${post.caption!!.length})"
        else -> "full(${post.caption!!.length})"
    }

    private val idleRunnable = Runnable {
        val report = tracker.onIdleDeadline(System.currentTimeMillis()) ?: return@Runnable
        Log.i(
            TAG,
            "instagram background — session=${report.sessionId} " +
                "duration=${report.durationMs}ms " +
                "window=${report.windowChanges} content=${report.contentChanges} " +
                "settles=${report.settles}"
        )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(
            TAG,
            "screen service connected — watching $INSTAGRAM_PACKAGE only, " +
                "tree dump ${if (BuildConfig.DEBUG) "ON (M2a observation)" else "off"}"
        )
        // Arm the queue drain here rather than in MainActivity: the service can
        // be running (and capturing) without the app UI ever being opened.
        ScreenSyncWorker.schedule(applicationContext)
        // Refresh the allowlist now and twice a day. Until the first fetch lands
        // the list is empty and nothing is captured.
        ScreenAllowlistWorker.schedule(applicationContext)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val windowStateChanged = when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> true
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> false
            // The XML subscribes to exactly those two types; anything else means
            // the config and this code have drifted apart.
            else -> {
                Log.w(TAG, "unexpected event type ${event.eventType} — check instagram_screen_service.xml")
                return
            }
        }

        val outcome = tracker.onEvent(
            packageName = event.packageName?.toString(),
            windowStateChanged = windowStateChanged,
            nowMs = System.currentTimeMillis(),
        )

        if (!outcome.accepted) {
            Log.w(TAG, "dropped event from ${event.packageName} — not $INSTAGRAM_PACKAGE")
            return
        }

        if (outcome.sessionStarted) {
            Log.i(TAG, "instagram foreground — session=${outcome.sessionId}")
        }

        // Re-arm both debounces. Every event pushes the settle and idle deadlines
        // further out; they only fire once the stream genuinely goes quiet.
        handler.removeCallbacks(settleRunnable)
        handler.postDelayed(settleRunnable, DEFAULT_SETTLE_DELAY_MS)
        handler.removeCallbacks(idleRunnable)
        handler.postDelayed(idleRunnable, DEFAULT_IDLE_TIMEOUT_MS)

        // The churn ceiling is deliberately NOT re-armed per event — arming it only
        // when a burst opens is what makes it a ceiling rather than a third debounce.
        if (outcome.burstStarted) {
            handler.postDelayed(churnRunnable, DEFAULT_MAX_BURST_MS)
        }
    }

    /**
     * The system calls this when it needs us to abandon whatever we were doing —
     * e.g. another accessibility service took over feedback. Nothing to abort in
     * M1; from M4 this is where an in-flight screenshot would be cancelled.
     */
    override fun onInterrupt() {
        Log.d(TAG, "interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        Log.i(TAG, "screen service unbound")
        handler.removeCallbacks(settleRunnable)
        handler.removeCallbacks(idleRunnable)
        handler.removeCallbacks(churnRunnable)
        tracker.reset()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
