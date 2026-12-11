package dev.marvinbarretto.jimbo

import dev.marvinbarretto.jimbo.data.ScreenPostEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** A batch carries at most five screenshots (LOC-6703); text rows are never held back. */
class ScreenSyncBatchTest {

    private fun row(hash: String, image: Boolean) = ScreenPostEntity(
        contentHash = hash,
        handle = "samsbarwatford",
        kindHint = if (image) "story" else "feed_post",
        capturedAt = 0,
        caption = null,
        captionTruncated = false,
        altText = null,
        locationName = null,
        postedAtLabel = "2 hours ago",
        screenshotPath = if (image) "/data/screen/$hash.jpg" else null,
    )

    @Test
    fun `caps images per batch and keeps every text row`() {
        val rows = listOf(row("t1", false)) + (1..7).map { row("i$it", true) } + row("t2", false)
        val batch = ScreenSyncWorker.takeWithImageCap(rows, 5)
        assertEquals(listOf("t1", "i1", "i2", "i3", "i4", "i5", "t2"), batch.map { it.contentHash })
    }

    @Test
    fun `text-only queue goes out whole`() {
        val rows = (1..3).map { row("t$it", false) }
        assertEquals(rows, ScreenSyncWorker.takeWithImageCap(rows, 5))
    }
}
