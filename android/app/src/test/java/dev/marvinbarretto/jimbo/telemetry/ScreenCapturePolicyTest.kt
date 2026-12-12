package dev.marvinbarretto.jimbo.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture rules for LOC-6703: only allowlisted accounts, and a screenshot only
 * when nothing else is on screen. The handles are real ones from the 11 Dec scroll
 * (samsbarwatford, hornswatford); "a_friend" stands for any personal account.
 */
class ScreenCapturePolicyTest {

    private val allowlist = ScreenAllowlist(listOf("SamsBarWatford", "hornswatford"))
    private val screenWidth = 1080
    private val nothingImaged: (String) -> Boolean = { false }

    private fun post(
        handle: String,
        kind: PostKind = PostKind.FEED_PHOTO,
        caption: String? = null,
        truncated: Boolean = false,
        label: String = "2 hours ago",
        bounds: NodeBounds? = NodeBounds(0, 400, 1080, 1480),
    ) = HarvestedPost(
        handle = handle,
        kind = kind,
        caption = caption,
        captionTruncated = truncated,
        altText = null,
        locationName = null,
        postedAtLabel = label,
        contentHash = contentHash(handle, kind.wireValue(), label),
        bounds = bounds,
    )

    @Test
    fun `allowlist matches whatever the case and refuses everyone else`() {
        assertTrue(allowlist.allows("samsbarwatford"))
        assertTrue(allowlist.allows("HornsWatford"))
        assertFalse(allowlist.allows("a_friend"))
        assertFalse(ScreenAllowlist.EMPTY.allows("samsbarwatford"))
    }

    @Test
    fun `parses the endpoint body and refuses a broken one`() {
        assertEquals(
            listOf("hornswatford", "samsbarwatford"),
            parseAllowlistBody("""{"handles":["hornswatford","samsbarwatford",""],"counts":{}}"""),
        )
        assertNull(parseAllowlistBody("""{"error":"Unauthorized"}"""))
        assertNull(parseAllowlistBody("<html>502</html>"))
    }

    @Test
    fun `screenshots a story only when it is the only post on screen`() {
        val story = post("samsbarwatford", kind = PostKind.STORY, bounds = null)
        val target = chooseScreenshotTarget(listOf(story), allowlist, screenWidth, nothingImaged)
        assertEquals(story, target?.post)
        assertNull("a story keeps the whole Instagram window", target?.crop)

        // The story tray lists several accounts at once: that is the feed, not a story.
        val tray = listOf(story, post("hornswatford", kind = PostKind.STORY, bounds = null))
        assertNull(chooseScreenshotTarget(tray, allowlist, screenWidth, nothingImaged))
    }

    @Test
    fun `never screenshots a screen that shows an account off the allowlist`() {
        val venue = post("samsbarwatford")
        val friend = post("a_friend")
        assertNull(chooseScreenshotTarget(listOf(venue, friend), allowlist, screenWidth, nothingImaged))
        assertNull(chooseScreenshotTarget(listOf(post("a_friend", kind = PostKind.STORY)), allowlist, screenWidth, nothingImaged))
    }

    @Test
    fun `screenshots a feed post only when its caption is missing or cut short, cropped to its media`() {
        val full = post("samsbarwatford", caption = "Live music Friday 8pm, free entry")
        assertNull(chooseScreenshotTarget(listOf(full), allowlist, screenWidth, nothingImaged))

        val stub = post("samsbarwatford", caption = "Live music Friday", truncated = true)
        val target = chooseScreenshotTarget(listOf(stub), allowlist, screenWidth, nothingImaged)
        assertEquals(stub, target?.post)
        assertEquals(NodeBounds(0, 400, 1080, 1480), target?.crop)
    }

    @Test
    fun `skips a feed post whose described node is too small to be the image`() {
        val header = post("samsbarwatford", bounds = NodeBounds(0, 300, 1080, 420))
        assertNull(chooseScreenshotTarget(listOf(header), allowlist, screenWidth, nothingImaged))
        val noBounds = post("samsbarwatford", bounds = null)
        assertNull(chooseScreenshotTarget(listOf(noBounds), allowlist, screenWidth, nothingImaged))
    }

    @Test
    fun `skips a feed post already imaged`() {
        val stub = post("samsbarwatford", caption = "Introducing", truncated = true)
        assertNull(chooseScreenshotTarget(listOf(stub), allowlist, screenWidth) { it == stub.contentHash })
    }

    @Test
    fun `offers a story again after one frame from the same hour was imaged`() {
        // Every frame posted in one hour shares the text hash; the pixels tell them apart.
        val story = post("samsbarwatford", kind = PostKind.STORY, label = "13 hours ago")
        val target = chooseScreenshotTarget(listOf(story), allowlist, screenWidth) { it == story.contentHash }
        assertEquals(story, target?.post)
    }

    @Test
    fun `clamps a crop to the bitmap and gives up on a sliver`() {
        assertEquals(NodeBounds(0, 2000, 1080, 2400), clampCrop(NodeBounds(-5, 2000, 1100, 2600), 1080, 2400))
        assertNull(clampCrop(NodeBounds(0, 2350, 1080, 2600), 1080, 2400))
    }

    @Test
    fun `throttle allows the hourly budget, counts overflow, and refills as the hour rolls`() {
        val throttle = ScreenshotThrottle(maxPerHour = 2, windowMs = 1_000)
        assertTrue(throttle.tryAcquire(0))
        assertTrue(throttle.tryAcquire(10))
        assertFalse(throttle.tryAcquire(20))
        assertEquals(1, throttle.drainDropped())
        assertEquals(0, throttle.drainDropped())
        assertTrue(throttle.tryAcquire(1_005))
    }

    @Test
    fun `a discarded screenshot gives its slot back`() {
        val throttle = ScreenshotThrottle(maxPerHour = 1, windowMs = 1_000)
        assertTrue(throttle.tryAcquire(0))
        throttle.refund()
        assertTrue(throttle.tryAcquire(10))
        assertFalse(throttle.tryAcquire(20))
    }

    @Test
    fun `average hash tells frames apart and tolerates small changes`() {
        val poster = IntArray(64) { if (it < 32) 20 else 220 }
        val posterWithNewLabel = poster.copyOf().also { it[0] = 240 } // the "2h" corner changed
        val otherPoster = IntArray(64) { if (it % 2 == 0) 20 else 220 }

        assertTrue(hammingDistance(averageHash(poster), averageHash(posterWithNewLabel)) <= 6)
        assertTrue(hammingDistance(averageHash(poster), averageHash(otherPoster)) > 6)
    }

    @Test
    fun `two story frames from the same hour get different identities`() {
        val story = post("samsbarwatford", kind = PostKind.STORY)
        assertNotEquals(storyFrameHash(story, 0x0F0FL), storyFrameHash(story, 0x7070L))
        assertEquals(storyFrameHash(story, 0x0F0FL), storyFrameHash(story, 0x0F0FL))
    }

    @Test
    fun `recent frames spot a repeat even after its label moved on`() {
        val frames = RecentFrames()
        frames.remember("samsbarwatford", 0x00FFL)
        assertTrue(frames.isRepeat("SamsBarWatford", 0x01FFL))
        assertFalse(frames.isRepeat("samsbarwatford", 0x7FFF_0000_0000L))
        assertFalse(frames.isRepeat("hornswatford", 0x00FFL))
    }
}
