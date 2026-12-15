package dev.marvinbarretto.jimbo.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Harvester tests. The fixtures are transcribed from trees actually measured on
 * device on 2026-07-29 — real handles, real captions, real contentDescriptions —
 * so a passing test means the parser handles Instagram as it really is, not as
 * we imagined it.
 */
class InstagramPostHarvesterTest {

    private class Node(
        override val packageName: String? = INSTAGRAM_PACKAGE,
        override val className: String? = "android.view.ViewGroup",
        override val viewId: String? = null,
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val isClickable: Boolean = false,
        override val bounds: NodeBounds? = null,
        private val children: List<NodeView?> = emptyList(),
    ) : NodeView {
        override val childCount: Int get() = children.size
        override fun child(index: Int): NodeView? = children[index]
    }

    private fun caption(text: String) = Node(
        className = "com.instagram.ui.text.IgTextLayoutView",
        text = text,
    )

    @Test
    fun `harvests handle, kind, location and date from the container description`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "adamspubquiz posted a photo in Watford, United Kingdom on 6 days ago")
            )
        )

        val posts = harvestPosts(tree)

        assertEquals(1, posts.size)
        assertEquals("adamspubquiz", posts[0].handle)
        assertEquals(PostKind.FEED_PHOTO, posts[0].kind)
        assertEquals("Watford, United Kingdom", posts[0].locationName)
        assertEquals("6 days ago", posts[0].postedAtLabel)
    }

    @Test
    fun `handles a post with no location`() {
        val tree = Node(children = listOf(Node(contentDescription = "aeg_presents posted a photo 1 day ago")))

        val post = harvestPosts(tree).single()

        assertNull(post.locationName)
        assertEquals("1 day ago", post.postedAtLabel)
    }

    @Test
    fun `maps every observed media word to a kind`() {
        val descs = mapOf(
            "a posted a photo 1 day ago" to PostKind.FEED_PHOTO,
            "b posted a video 25 May" to PostKind.FEED_VIDEO,
            "c posted a carousel 4 days ago" to PostKind.FEED_CAROUSEL,
            "d posted a reel 2 days ago" to PostKind.REEL,
        )

        descs.forEach { (desc, expected) ->
            val post = harvestPosts(Node(children = listOf(Node(contentDescription = desc)))).single()
            assertEquals(desc, expected, post.kind)
        }
    }

    @Test
    fun `absolute dates parse as readily as relative ones`() {
        val tree = Node(
            children = listOf(Node(contentDescription = "churchofclown posted a carousel in Church of Clown on 19 July"))
        )

        val post = harvestPosts(tree).single()

        assertEquals("Church of Clown", post.locationName)
        assertEquals("19 July", post.postedAtLabel)
    }

    @Test
    fun `attaches the caption and strips the handle prefix`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "daypartyuk posted a photo 2 days ago"),
                caption("daypartyuk Saturday 22nd August • Zoo Watford • 3PM–8PM • Book now before tickets sell out!"),
            )
        )

        val post = harvestPosts(tree).single()

        assertEquals(
            "Saturday 22nd August • Zoo Watford • 3PM–8PM • Book now before tickets sell out!",
            post.caption,
        )
        assertFalse(post.captionTruncated)
    }

    @Test
    fun `flags a caption Instagram collapsed behind more`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "the_zoo_watford posted a photo 1 day ago"),
                caption("the_zoo_watford Introducing at The Zoo 🦓… more"),
            )
        )

        val post = harvestPosts(tree).single()

        assertTrue(post.captionTruncated)
        // The "… more" affordance itself is not part of the caption.
        assertEquals("Introducing at The Zoo 🦓", post.caption)
    }

    @Test
    fun `captures instagram's generated alt text as the free OCR signal`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "madsquirrelwatford posted a photo 2 days ago"),
                Node(
                    className = "android.widget.ImageView",
                    contentDescription = "May be an image of text that says 'LIVE MUSIC SATURDAY 8PM THE MAD SQUIRREL'",
                ),
                caption("madsquirrelwatford KIDS EAT FREE🫨🍕… more"),
            )
        )

        val post = harvestPosts(tree).single()

        // The caption is a useless stub, but the poster's text came through free.
        assertTrue(post.captionTruncated)
        assertTrue(post.altText!!.contains("LIVE MUSIC SATURDAY 8PM"))
    }

    @Test
    fun `ignores chrome image descriptions that are not alt text`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "pathan056056 posted a video 25 May"),
                Node(className = "android.widget.ImageView", contentDescription = "Profile picture of pathan056056"),
                Node(className = "android.widget.ImageView", contentDescription = "More actions for this post"),
            )
        )

        assertNull(harvestPosts(tree).single().altText)
    }

    @Test
    fun `harvests a story with its handle and age`() {
        // The real story tree: no caption anywhere, content lives in pixels.
        val tree = Node(
            children = listOf(
                Node(
                    contentDescription = "thefalteringfullback's story, 31 minutes ago",
                    children = listOf(
                        Node(className = "android.widget.TextView", text = "thefalteringfullback"),
                        Node(className = "android.widget.TextView", text = "31m"),
                    ),
                ),
                Node(className = "android.widget.ImageView", contentDescription = "Like Story"),
            )
        )

        val post = harvestPosts(tree).single()

        assertEquals("thefalteringfullback", post.handle)
        assertEquals(PostKind.STORY, post.kind)
        assertEquals("31 minutes ago", post.postedAtLabel)
        assertNull(post.caption)
    }

    @Test
    fun `skips story tray avatars, which carry a tray position instead of a date`() {
        // 12 Dec 2026: the home feed's tray read as stories with no date or content.
        val tree = Node(
            children = listOf(
                Node(contentDescription = "emptychairsuk's story, 3 of 27, Unseen."),
                Node(contentDescription = "samsbarwatford's story, 4 of 27, Seen."),
                Node(contentDescription = "hornswatford's story, 13 hours ago"),
            )
        )

        val posts = harvestPosts(tree)

        assertEquals(listOf("hornswatford"), posts.map { it.handle })
    }

    @Test
    fun `one settle spanning two posts yields two records`() {
        // The measured 135-node tree: a finished reel plus the top of the next post.
        val tree = Node(
            children = listOf(
                Node(contentDescription = "pathan056056 posted a video 25 May"),
                Node(contentDescription = "aeg_presents posted a photo 1 day ago"),
            )
        )

        val posts = harvestPosts(tree)

        assertEquals(2, posts.size)
        assertEquals(listOf("pathan056056", "aeg_presents"), posts.map { it.handle })
    }

    @Test
    fun `the same post seen twice hashes identically so it dedupes`() {
        val first = harvestPosts(
            Node(children = listOf(Node(contentDescription = "churchofclown posted a photo 3 days ago")))
        ).single()
        // Same post re-rendered further up the screen, caption now expanded.
        val second = harvestPosts(
            Node(
                children = listOf(
                    Node(contentDescription = "churchofclown posted a photo 3 days ago"),
                    caption("churchofclown The Cure Ate Her | Molly McLean Saturday, August 29"),
                )
            )
        ).single()

        assertEquals(first.contentHash, second.contentHash)
    }

    @Test
    fun `different posts from one account hash differently`() {
        val a = harvestPosts(
            Node(children = listOf(Node(contentDescription = "churchofclown posted a photo 3 days ago")))
        ).single()
        val b = harvestPosts(
            Node(children = listOf(Node(contentDescription = "churchofclown posted a photo 5 days ago")))
        ).single()

        assertTrue(a.contentHash != b.contentHash)
    }

    @Test
    fun `refuses a tree belonging to another app`() {
        val shade = Node(
            packageName = "com.android.systemui",
            children = listOf(Node(packageName = "com.android.systemui", text = "overdraft notice")),
        )

        assertEquals(emptyList<HarvestedPost>(), harvestPosts(shade))
    }

    @Test
    fun `a tree with no posts yields nothing rather than a junk record`() {
        val tree = Node(
            children = listOf(
                Node(className = "android.widget.TextView", text = "Suggested for you"),
                Node(className = "android.widget.Button", contentDescription = "Like"),
            )
        )

        assertEquals(emptyList<HarvestedPost>(), harvestPosts(tree))
    }

    // The shape and bounds of a home-feed post as measured on the Pixel on 15 Dec 2026
    // (1080x2400): a 122 px header row named "<handle> posted a carousel ...", then, as a
    // siblings after it, the media block "Photo 2 of 12 by <name>, ..." spanning the picture.
    // Names and text are invented; the structure and numbers are the real ones.
    private fun feedPost(media: String, headerBounds: NodeBounds = NodeBounds(0, 566, 1080, 688)) = Node(
        children = listOf(
            Node(contentDescription = "gunnersburypark posted a carousel in Gunnersbury Park on 6 days ago", bounds = headerBounds),
            Node(contentDescription = "User avatars", bounds = NodeBounds(26, 566, 120, 688)),
            Node(contentDescription = "More actions for this post", className = "android.widget.ImageView"),
            Node(contentDescription = media, className = "android.widget.FrameLayout", bounds = NodeBounds(0, 688, 1080, 2128)),
            Node(contentDescription = "Like"),
            caption("gunnersburypark What's On? December. Films, markets and"),
        )
    )

    @Test
    fun `a feed post's picture bounds come from the media block, not the header`() {
        val post = harvestPosts(feedPost("Photo 2 of 12 by Gunnersbury Park, 0 likes, 0 comments")).single()

        assertEquals(NodeBounds(0, 566, 1080, 688), post.bounds)
        assertEquals(NodeBounds(0, 688, 1080, 2128), post.mediaBounds)
        assertEquals(2, post.carouselPage)
        assertEquals(12, post.carouselPages)
    }

    @Test
    fun `each carousel page images under its own key but the post keeps one identity`() {
        val page2 = harvestPosts(feedPost("Photo 2 of 12 by Gunnersbury Park, 0 likes, 0 comments")).single()
        val page3 = harvestPosts(feedPost("Photo 3 of 12 by Gunnersbury Park, 0 likes, 0 comments")).single()

        assertEquals(page2.contentHash, page3.contentHash)
        assertNotEquals(page2.imageKey, page3.imageKey)
    }

    @Test
    fun `a single photo or video has a media block and no page, and images under its content hash`() {
        for (desc in listOf("Photo by Gunnersbury Park, 4 likes, 0 comments", "Video by Gunnersbury Park, 4 likes, 0 comments")) {
            val post = harvestPosts(feedPost(desc)).single()
            assertEquals(NodeBounds(0, 688, 1080, 2128), post.mediaBounds)
            assertNull(post.carouselPage)
            assertEquals(post.contentHash, post.imageKey)
            // The "Photo by X, N likes" attribution is not Instagram's OCR.
            assertNull(post.altText)
        }
    }

    @Test
    fun `a media block with no header above it belongs to a post scrolled off the top`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "Photo 4 of 12 by Gunnersbury Park, 0 likes, 0 comments", bounds = NodeBounds(0, 0, 1080, 900)),
                Node(contentDescription = "someoneelse posted a photo 1 day ago", bounds = NodeBounds(0, 1500, 1080, 1620)),
            )
        )

        val post = harvestPosts(tree).single()

        assertEquals("someoneelse", post.handle)
        assertNull(post.mediaBounds)
    }

    @Test
    fun `a second media block does not replace the first`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "gunnersburypark posted a carousel 6 days ago"),
                Node(contentDescription = "Photo 1 of 12 by Gunnersbury Park, 0 likes, 0 comments", bounds = NodeBounds(0, 688, 1080, 2128)),
                Node(contentDescription = "Photo 2 of 12 by Gunnersbury Park, 0 likes, 0 comments", bounds = NodeBounds(1080, 688, 2160, 2128)),
            )
        )

        assertEquals(1, harvestPosts(tree).single().carouselPage)
    }

    @Test
    fun `a profile grid tile is not a post's media block`() {
        val tree = Node(
            children = listOf(
                Node(contentDescription = "gunnersburypark posted a photo 1 day ago"),
                Node(contentDescription = "Photo by Gunnersbury Park at row 1, column 2", bounds = NodeBounds(362, 1302, 718, 1777)),
            )
        )

        assertNull(harvestPosts(tree).single().mediaBounds)
    }
}
