package dev.marvinbarretto.jimbo.telemetry

import org.json.JSONObject

/**
 * ScreenCapturePolicy — what the Instagram screen-capture service may keep (LOC-6703).
 *
 * WHY THIS EXISTS
 * Marvin's feed mixes venues with friends. What is UPLOADED comes only from accounts
 * Localshout already knows (a venue, an artist, an organiser, an Instagram source):
 * the server turns it into events with nobody looking. A feed post is cropped to its
 * own picture, so an unlisted neighbour may be on screen; a story is the whole window,
 * so it may not. (The debug dump keeps everything, on the phone only: ScreenDebugDump.)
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
 *
 * [open] is the server saying "take every account" (`open` in the endpoint's body, from
 * `SCREEN_CAPTURE_OPEN`, 17 Dec 2026: the capture account follows no people). It only ever comes from a
 * fetched answer, so before the first fetch the phone is still closed.
 */
internal class ScreenAllowlist(handles: Collection<String>, val open: Boolean = false) {
    private val handles: Set<String> = handles.map { it.lowercase() }.toSet()

    val size: Int get() = handles.size

    /** False until a list has been fetched: an empty closed list captures nothing. */
    val isUsable: Boolean get() = open || handles.isNotEmpty()

    fun allows(handle: String): Boolean = handle.isNotBlank() && (open || handles.contains(handle.lowercase()))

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

/** Whether the endpoint's body says every account may be captured. False when absent or unreadable. */
internal fun parseAllowlistOpen(body: String): Boolean = try {
    JSONObject(body).optBoolean("open", false)
} catch (_: Exception) {
    false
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
 * How much of the picture must be on screen to image it. A post half scrolled under
 * the bottom bar would be imaged once, cut off, and then skipped as already done
 * when the whole picture came into view.
 */
private const val MIN_VISIBLE_FRACTION = 0.8

/**
 * A carousel page mid-swipe is a node sliding sideways (measured 15 Dec: 22 px wide, and
 * one image kept with the next page half in). A page is still when it spans the screen
 * from its left edge, give or take this many pixels.
 */
private const val SIDE_TOLERANCE_PX = 8

/**
 * Choose the one post on this settled screen to screenshot, or null.
 *
 * - Only an allowlisted post is imaged; a story only when nothing unlisted is beside it.
 * - A story: only when it is the sole post harvested. In the open story viewer
 *   there is one; the story tray at the top of the feed lists several at once, and
 *   a screenshot of the tray would be the home feed, not the story.
 * - A feed post or reel: whatever its caption says (a poster captioned "This
 *   weekend!" says nothing in words). Cropped to its **media block**
 *   ([HarvestedPost.mediaBounds]), which must be on screen, mostly visible and
 *   plausibly the image. The header's bounds are never used: they are 122 px tall,
 *   which failed the height check for every feed post until 15 Dec 2026.
 * - [alreadyImaged] skips pictures whose screenshot is queued or sent, by
 *   [HarvestedPost.imageKey]: one per single post, one per carousel page. Not
 *   stories: a story's text identity is handle + "13 hours ago", which every
 *   frame posted in that hour shares, so checking it imaged one frame and skipped
 *   the rest (12 Dec 2026: Sam's Bar showed 5 frames, 3 were imaged). A story is
 *   offered on every settle; [RecentFrames] drops a repeat after the capture.
 */
internal fun chooseScreenshotTarget(
    posts: List<HarvestedPost>,
    allowlist: ScreenAllowlist,
    screenWidth: Int,
    screenHeight: Int,
    alreadyImaged: (String) -> Boolean,
): ScreenshotTarget? =
    (decideScreenshot(posts, allowlist, screenWidth, screenHeight, alreadyImaged) as? ScreenshotDecision.Take)?.target

/** The outcome of [decideScreenshot]: a target, or why there is none (logged, never silent). */
internal sealed interface ScreenshotDecision {
    data class Take(val target: ScreenshotTarget) : ScreenshotDecision
    data class Skip(val reason: String) : ScreenshotDecision
}

/**
 * [chooseScreenshotTarget] with its reasoning. Until 15 Dec 2026 a refusal left no
 * log line at all, so a whole scroll of feed posts produced no pictures and nothing
 * said why.
 */
internal fun decideScreenshot(
    posts: List<HarvestedPost>,
    allowlist: ScreenAllowlist,
    screenWidth: Int,
    screenHeight: Int,
    alreadyImaged: (String) -> Boolean,
): ScreenshotDecision {
    if (posts.isEmpty()) return ScreenshotDecision.Skip("no posts")
    val allowed = posts.filter { allowlist.allows(it.handle) }
    val offList = posts.size - allowed.size
    val offListReason = "$offList of ${posts.size} posts on screen are off the allowlist"
    if (allowed.isEmpty()) return ScreenshotDecision.Skip(offListReason)

    // A story keeps the whole window, so it stays strict: nothing unlisted alongside it.
    // A feed post is cropped to its own picture, so an unlisted neighbour is not in the image.
    if (posts.any { it.kind == PostKind.STORY }) {
        if (offList > 0) return ScreenshotDecision.Skip(offListReason)
        val story = posts.singleOrNull() ?: return ScreenshotDecision.Skip("several stories on screen (the tray, not an open story)")
        return ScreenshotDecision.Take(ScreenshotTarget(story, crop = null))
    }

    val reasons = mutableListOf<String>()
    for (candidate in allowed) {
        val who = "@${candidate.handle}"
        if (alreadyImaged(candidate.imageKey)) { reasons += "$who already imaged"; continue }
        val media = candidate.mediaBounds
        if (media == null) { reasons += "$who has no picture on screen"; continue }
        if (media.height <= 0 || media.width < screenWidth * MIN_CROP_WIDTH_FRACTION) { reasons += "$who picture too small ${media.width}x${media.height}"; continue }
        if (kotlin.math.abs(media.left) > SIDE_TOLERANCE_PX || kotlin.math.abs(media.right - screenWidth) > SIDE_TOLERANCE_PX) {
            reasons += "$who picture still sliding (${media.left}..${media.right})"
            continue
        }
        // Android reports a part-scrolled picture's bounds already clipped to the screen, so
        // "how much of it is visible" can't be asked of the bounds alone. No feed picture is
        // wider than 1.91:1, and one ending at the screen's edge must be at least square.
        if (media.height < media.width * MIN_PICTURE_ASPECT ||
            (media.bottom >= screenHeight && media.top >= 0 && media.height < media.width)
        ) {
            reasons += "$who picture cut off ${media.width}x${media.height}"
            continue
        }
        val visibleTop = media.top.coerceAtLeast(0)
        val visibleBottom = media.bottom.coerceAtMost(screenHeight)
        val visible = visibleBottom - visibleTop
        if (visible < MIN_CROP_HEIGHT_PX || visible < media.height * MIN_VISIBLE_FRACTION) {
            reasons += "$who picture only $visible of ${media.height} px on screen"
            continue
        }
        return ScreenshotDecision.Take(ScreenshotTarget(candidate, crop = media))
    }
    return ScreenshotDecision.Skip(reasons.joinToString("; "))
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
 * Screenshots per rolling hour. Each image costs one vision call on the server
 * (Haiku, about $0.008), so this is the spend ceiling as much as a battery guard:
 * 100 an hour is at most about 80p. It was 30, which a carousel of 12 pages and a
 * handful of stories would have spent in one profile; overflow is counted
 * ([dropped]) and reported with the next upload, never silent.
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

internal const val DEFAULT_SCREENSHOTS_PER_HOUR = 100

/** Height over width of the widest picture Instagram shows (1.91:1), with a little slack. */
private const val MIN_PICTURE_ASPECT = 0.5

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
