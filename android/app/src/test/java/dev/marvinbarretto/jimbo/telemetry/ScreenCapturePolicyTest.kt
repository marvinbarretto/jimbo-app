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
    private val screenHeight = 2400
    private val nothingImaged: (String) -> Boolean = { false }

    private fun post(
        handle: String,
        kind: PostKind = PostKind.FEED_PHOTO,
        caption: String? = null,
        truncated: Boolean = false,
        label: String = "2 hours ago",
        bounds: NodeBounds? = NodeBounds(0, 566, 1080, 688),
        mediaBounds: NodeBounds? = NodeBounds(0, 688, 1080, 2128),
        page: Int? = null,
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
        mediaBounds = mediaBounds,
        carouselPage = page,
        carouselPages = page?.let { 12 },
    )

    @Test
    fun `allowlist matches whatever the case and refuses everyone else`() {
        assertTrue(allowlist.allows("samsbarwatford"))
        assertTrue(allowlist.allows("HornsWatford"))
        assertFalse(allowlist.allows("a_friend"))
        assertFalse(ScreenAllowlist.EMPTY.allows("samsbarwatford"))
    }

    @Test
    fun `an open allowlist takes any account, even before it has a single handle`() {
        val open = ScreenAllowlist(emptyList(), open = true)
        assertTrue(open.allows("some_new_venue"))
        assertTrue(open.isUsable)
        assertFalse(open.allows(""))
    }

    @Test
    fun `a closed empty list is not usable, so the phone sends nothing before its first fetch`() {
        assertFalse(ScreenAllowlist.EMPTY.isUsable)
        assertFalse(ScreenAllowlist(listOf("hornswatford")).allows("some_new_venue"))
        assertTrue(ScreenAllowlist(listOf("hornswatford")).isUsable)
    }

    @Test
    fun `reads the open flag, and is closed when it is missing or the body is broken`() {
        assertTrue(parseAllowlistOpen("""{"handles":[],"open":true}"""))
        assertFalse(parseAllowlistOpen("""{"handles":["a"],"open":false}"""))
        assertFalse(parseAllowlistOpen("""{"handles":["a"]}"""))
        assertFalse(parseAllowlistOpen("<html>502</html>"))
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
        val target = chooseScreenshotTarget(listOf(story), allowlist, screenWidth, screenHeight, nothingImaged)
        assertEquals(story, target?.post)
        assertNull("a story keeps the whole Instagram window", target?.crop)

        // The story tray lists several accounts at once: that is the feed, not a story.
        val tray = listOf(story, post("hornswatford", kind = PostKind.STORY, bounds = null))
        assertNull(chooseScreenshotTarget(tray, allowlist, screenWidth, screenHeight, nothingImaged))
    }

    @Test
    fun `crops a listed post beside an unlisted one, and never takes the unlisted one`() {
        val venue = post("samsbarwatford")
        val friend = post("a_friend")
        assertEquals(venue, chooseScreenshotTarget(listOf(friend, venue), allowlist, screenWidth, screenHeight, nothingImaged)?.post)
        assertNull(chooseScreenshotTarget(listOf(friend), allowlist, screenWidth, screenHeight, nothingImaged))
        // A story is the whole window, so a neighbour still blocks it.
        val story = post("samsbarwatford", kind = PostKind.STORY, bounds = null)
        assertNull(chooseScreenshotTarget(listOf(story, friend), allowlist, screenWidth, screenHeight, nothingImaged))
        assertNull(chooseScreenshotTarget(listOf(post("a_friend", kind = PostKind.STORY)), allowlist, screenWidth, screenHeight, nothingImaged))
    }

    @Test
    fun `screenshots a feed post whatever its caption says, cropped to its media`() {
        val full = post("samsbarwatford", caption = "This weekend!")
        assertEquals(full, chooseScreenshotTarget(listOf(full), allowlist, screenWidth, screenHeight, nothingImaged)?.post)

        val stub = post("samsbarwatford", caption = "Live music Friday", truncated = true)
        val target = chooseScreenshotTarget(listOf(stub), allowlist, screenWidth, screenHeight, nothingImaged)
        assertEquals(stub, target?.post)
        assertEquals(NodeBounds(0, 688, 1080, 2128), target?.crop)
    }

    @Test
    fun `never crops to the header row, which is what failed every feed post before 15 Dec`() {
        // Measured on the Pixel: the node named "x posted a carousel in ..." is the 122 px header.
        // With no media block found the post cannot be imaged, and the header is not a stand-in.
        val headerOnly = post("samsbarwatford", mediaBounds = null)
        assertNull(chooseScreenshotTarget(listOf(headerOnly), allowlist, screenWidth, screenHeight, nothingImaged))
    }

    @Test
    fun `skips a media block that is too small, or too far off screen, to be the whole picture`() {
        val sliver = post("samsbarwatford", mediaBounds = NodeBounds(0, 688, 1080, 900))
        assertNull(chooseScreenshotTarget(listOf(sliver), allowlist, screenWidth, screenHeight, nothingImaged))
        val narrow = post("samsbarwatford", mediaBounds = NodeBounds(0, 688, 400, 2128))
        assertNull(chooseScreenshotTarget(listOf(narrow), allowlist, screenWidth, screenHeight, nothingImaged))
        // Half under the bottom of the screen: wait for it to be scrolled into view.
        val cutOff = post("samsbarwatford", mediaBounds = NodeBounds(0, 1500, 1080, 2940))
        assertNull(chooseScreenshotTarget(listOf(cutOff), allowlist, screenWidth, screenHeight, nothingImaged))
        // The Prince George, 16 Dec: bounds already clipped to a strip at the screen's foot.
        val strip = post("samsbarwatford", mediaBounds = NodeBounds(0, 2043, 1080, 2400))
        assertNull(chooseScreenshotTarget(listOf(strip), allowlist, screenWidth, screenHeight, nothingImaged))
        val halfClipped = post("samsbarwatford", mediaBounds = NodeBounds(0, 1500, 1080, 2400))
        assertNull(chooseScreenshotTarget(listOf(halfClipped), allowlist, screenWidth, screenHeight, nothingImaged))
        // A little tucked under the top edge is fine.
        val nearlyAll = post("samsbarwatford", mediaBounds = NodeBounds(0, -100, 1080, 1340))
        assertEquals(nearlyAll, chooseScreenshotTarget(listOf(nearlyAll), allowlist, screenWidth, screenHeight, nothingImaged)?.post)
    }

    @Test
    fun `images every carousel page, even when the caption is complete`() {
        val page1 = post("gunnersburypark", kind = PostKind.FEED_CAROUSEL, caption = "What's On? December", page = 1)
        val page2 = post("gunnersburypark", kind = PostKind.FEED_CAROUSEL, caption = "What's On? December", page = 2)
        val allowed = ScreenAllowlist(listOf("gunnersburypark"))
        assertNotEquals(page1.imageKey, page2.imageKey)
        assertEquals(page1.contentHash, page2.contentHash)

        // Page 1 done: page 2 is still offered; page 1 is not offered again.
        val done = setOf(page1.imageKey)
        assertEquals(page2, chooseScreenshotTarget(listOf(page2), allowed, screenWidth, screenHeight) { it in done }?.post)
        assertNull(chooseScreenshotTarget(listOf(page1), allowed, screenWidth, screenHeight) { it in done })
    }

    @Test
    fun `skips a feed post already imaged`() {
        val stub = post("samsbarwatford", caption = "Introducing", truncated = true)
        assertNull(chooseScreenshotTarget(listOf(stub), allowlist, screenWidth, screenHeight) { it == stub.imageKey })
    }

    @Test
    fun `offers a story again after one frame from the same hour was imaged`() {
        // Every frame posted in one hour shares the text hash; the pixels tell them apart.
        val story = post("samsbarwatford", kind = PostKind.STORY, label = "13 hours ago")
        val target = chooseScreenshotTarget(listOf(story), allowlist, screenWidth, screenHeight) { it == story.contentHash }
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

    @Test
    fun `says why it did not screenshot, so a silent scroll can be explained`() {
        fun reason(vararg posts: HarvestedPost) =
            (decideScreenshot(posts.toList(), allowlist, screenWidth, screenHeight, nothingImaged) as ScreenshotDecision.Skip).reason

        assertEquals("1 of 1 posts on screen are off the allowlist", reason(post("a_friend")))
        assertEquals("@samsbarwatford has no picture on screen", reason(post("samsbarwatford", mediaBounds = null)))
        assertEquals(
            "@samsbarwatford picture cut off 1080x300",
            reason(post("samsbarwatford", mediaBounds = NodeBounds(0, 1000, 1080, 1300))),
        )
        assertEquals(
            "@samsbarwatford picture only 400 of 1440 px on screen",
            reason(post("samsbarwatford", mediaBounds = NodeBounds(0, 2000, 1080, 3440))),
        )
    }

    @Test
    fun `waits for a carousel page to stop sliding`() {
        val sliding = post("samsbarwatford", page = 3, mediaBounds = NodeBounds(-420, 688, 660, 2128))
        assertNull(chooseScreenshotTarget(listOf(sliding), allowlist, screenWidth, screenHeight, nothingImaged))
        val still = post("samsbarwatford", page = 3, mediaBounds = NodeBounds(0, 688, 1080, 2128))
        assertEquals(still, chooseScreenshotTarget(listOf(still), allowlist, screenWidth, screenHeight, nothingImaged)?.post)
    }
}
