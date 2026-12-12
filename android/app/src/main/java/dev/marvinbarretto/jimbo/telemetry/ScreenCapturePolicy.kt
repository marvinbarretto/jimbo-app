package dev.marvinbarretto.jimbo.telemetry

import org.json.JSONObject

/**
 * ScreenCapturePolicy — what the Instagram screen-capture service may keep (LOC-6703).
 *
 * WHY THIS EXISTS
 * Marvin's feed mixes venues with friends. The service may capture only accounts
 * Localshout already knows (a venue, an artist, an organiser, an Instagram source);
 * everything else is never written to the phone's queue, so it can never reach the
 * server. A screenshot is stricter still: it is taken only when every post on screen
 * is allowlisted, so a friend's post can't sit at the edge of a venue's image.
 *
 * CONCEPT MAPPING (JS)
 * Every function here is pure — data in, data out, no Android imports — the same
 * reason you keep a reducer free of `window`: the JVM unit tests drive it with plain
 * objects (`ScreenCapturePolicyTest`). The service owns the side effects (the tree
 * walk, the screenshot, the database); this file owns the decisions.
 */

/**
 * The handles the phone may capture, lower case. Fetched from Localshout's
 * `GET /api/ingest/screen/allowlist` and held in shared prefs ([ScreenAllowlistStore]).
 * Empty means "capture nothing" — the list fails closed: no list, no capture.
 */
internal class ScreenAllowlist(handles: Collection<String>) {
    private val handles: Set<String> = handles.map { it.lowercase() }.toSet()

    val size: Int get() = handles.size

    fun allows(handle: String): Boolean = handles.contains(handle.lowercase())

    companion object {
        val EMPTY = ScreenAllowlist(emptyList())
    }
}

/**
 * Parse the allowlist endpoint's body: `{"handles":["samsbarwatford", …], …}`.
 * Null when the body is not that shape, so a broken answer never replaces a good
 * list with an empty one.
 */
internal fun parseAllowlistBody(body: String): List<String>? = try {
    val array = JSONObject(body).getJSONArray("handles")
    (0 until array.length()).map { array.getString(it) }.filter { it.isNotBlank() }
} catch (_: Exception) {
    null
}

/** What the service should screenshot after a settle, if anything. */
internal data class ScreenshotTarget(
    val post: HarvestedPost,
    /** Region of the window to keep; null keeps the whole Instagram window. */
    val crop: NodeBounds?,
)

/** A feed post's media block narrower or shorter than this is not the image. */
private const val MIN_CROP_HEIGHT_PX = 300
private const val MIN_CROP_WIDTH_FRACTION = 0.5

/**
 * Choose the one post on this settled screen to screenshot, or null.
 *
 * - Nothing is imaged if any post on screen is off the allowlist.
 * - A story: only when it is the sole post harvested. In the open story viewer
 *   there is one; the story tray at the top of the feed lists several at once, and
 *   a screenshot of the tray would be the home feed, not the story.
 * - A feed post or reel: only when its caption is missing or cut short by
 *   Instagram (otherwise the text already carries it), cropped to its media block,
 *   and only if that block is plausibly the image.
 * - [alreadyImaged] skips feed posts whose screenshot is queued or sent. Not
 *   stories: a story's text identity is handle + "13 hours ago", which every
 *   frame posted in that hour shares, so checking it imaged one frame and skipped
 *   the rest (12 Dec 2026: Sam's Bar showed 5 frames, 3 were imaged). A story is
 *   offered on every settle; [RecentFrames] drops a repeat after the capture.
 */
internal fun chooseScreenshotTarget(
    posts: List<HarvestedPost>,
    allowlist: ScreenAllowlist,
    screenWidth: Int,
    alreadyImaged: (String) -> Boolean,
): ScreenshotTarget? {
    if (posts.isEmpty()) return null
    if (posts.any { !allowlist.allows(it.handle) }) return null

    if (posts.any { it.kind == PostKind.STORY }) {
        val story = posts.singleOrNull() ?: return null
        return ScreenshotTarget(story, crop = null)
    }

    val candidate = posts.firstOrNull { post ->
        (post.caption == null || post.captionTruncated) && !alreadyImaged(post.contentHash)
    } ?: return null
    val bounds = candidate.bounds ?: return null
    if (bounds.height < MIN_CROP_HEIGHT_PX || bounds.width < screenWidth * MIN_CROP_WIDTH_FRACTION) return null
    return ScreenshotTarget(candidate, crop = bounds)
}

/**
 * Clamp a crop to the bitmap it applies to. Null when nothing usable is left —
 * the post has scrolled almost out of the window since its bounds were read.
 */
internal fun clampCrop(crop: NodeBounds, width: Int, height: Int): NodeBounds? {
    val clamped = NodeBounds(
        left = crop.left.coerceIn(0, width),
        top = crop.top.coerceIn(0, height),
        right = crop.right.coerceIn(0, width),
        bottom = crop.bottom.coerceIn(0, height),
    )
    return if (clamped.height < MIN_CROP_HEIGHT_PX / 2 || clamped.width <= 0) null else clamped
}

/**
 * Screenshots per rolling hour. Each image costs one vision call on the server, so
 * this is the spend ceiling as much as a battery guard. 30 an hour covers a
 * 5-minute scroll past a dozen venue stories with room to spare; overflow is
 * counted ([dropped]) and reported with the next upload, never silent.
 */
internal class ScreenshotThrottle(
    private val maxPerHour: Int = DEFAULT_SCREENSHOTS_PER_HOUR,
    private val windowMs: Long = 3_600_000L,
) {
    private val taken = ArrayDeque<Long>()
    var dropped: Int = 0
        private set

    /** True, and counted, when a screenshot may be taken at [nowMs]. */
    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        while (taken.isNotEmpty() && nowMs - taken.first() >= windowMs) taken.removeFirst()
        if (taken.size >= maxPerHour) {
            dropped++
            return false
        }
        taken.addLast(nowMs)
        return true
    }

    /**
     * Give back the last screenshot's slot when it was thrown away (a repeat story
     * frame, a post that left the screen): the budget counts images kept, which
     * are what the server pays a vision call for.
     */
    @Synchronized
    fun refund() {
        taken.removeLastOrNull()
    }

    /** Read and reset the overflow counter, for the next upload's `dropped_since_last`. */
    @Synchronized
    fun drainDropped(): Int = dropped.also { dropped = 0 }
}

internal const val DEFAULT_SCREENSHOTS_PER_HOUR = 30

/**
 * 64-bit average hash of an 8×8 greyscale thumbnail: bit i is 1 when pixel i is
 * brighter than the mean. Two screenshots of the same story frame hash within a
 * few bits of each other even when the progress bar and "2h" label differ.
 * [grey] is 64 values, 0–255, row by row.
 */
internal fun averageHash(grey: IntArray): Long {
    require(grey.size == 64) { "averageHash needs an 8x8 thumbnail" }
    val mean = grey.average()
    var hash = 0L
    grey.forEachIndexed { i, v -> if (v > mean) hash = hash or (1L shl i) }
    return hash
}

internal fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

/**
 * Identity for an imaged story frame. The text hash (handle, kind, "2 hours ago")
 * gives two frames posted in the same hour one identity, so the second poster would
 * be lost; adding the frame's average hash keeps them apart.
 */
internal fun storyFrameHash(post: HarvestedPost, imageHash: Long): String =
    contentHash(post.handle, post.kind.wireValue(), post.postedAtLabel ?: "", java.lang.Long.toHexString(imageHash))

/**
 * Story frames already imaged this session, per handle. The same frame seen again
 * an hour later carries a new label ("3 hours ago"), so the label cannot dedupe it;
 * the image hash can. A frame within [maxDistance] bits of one already seen is a repeat.
 */
internal class RecentFrames(private val maxDistance: Int = 6, private val perHandle: Int = 40) {
    private val seen = mutableMapOf<String, ArrayDeque<Long>>()

    fun isRepeat(handle: String, imageHash: Long): Boolean =
        seen[handle.lowercase()]?.any { hammingDistance(it, imageHash) <= maxDistance } == true

    fun remember(handle: String, imageHash: Long) {
        val list = seen.getOrPut(handle.lowercase()) { ArrayDeque() }
        list.addLast(imageHash)
        while (list.size > perHandle) list.removeFirst()
    }
}
