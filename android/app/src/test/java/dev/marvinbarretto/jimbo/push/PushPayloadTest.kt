package dev.marvinbarretto.jimbo.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The data map jimbo-api sends (its PhonePush schema: every value a string, optional fields left out).
 * `parse(data)` gives an object with `title`, `text`, `subtext` and `path`.
 */
class PushPayloadTest {
    private val full = mapOf(
        "kind" to "work.phase",
        "channel" to "boris",
        "phase" to "fix",
        "handle" to "APP-8317",
        "seq" to "8317",
        "title" to "jimbo-app registers for push",
        "project" to "jimbo-app",
        "project_color" to "#48c927",
        "theme" to "Notifications",
        "feature" to "Real push for jimbo-app",
        "actor" to "boris",
        "path" to "/m/item?seq=8317",
    )

    private fun parse(data: Map<String, String>) = PushPayload.parse(data)!!

    @Test fun `a full payload maps to title, text, subtext and path`() {
        val p = parse(full)
        assertEquals("APP-8317 jimbo-app registers for push", p.title)
        assertEquals("jimbo-app · Notifications · Real push for jimbo-app", p.text)
        assertEquals("fix", p.subtext)
        assertEquals("/m/item?seq=8317", p.path)
    }

    @Test fun `an absent theme is dropped with its separator`() {
        assertEquals("jimbo-app · Real push for jimbo-app", parse(full - "theme").text)
    }

    @Test fun `an absent feature is dropped with its separator`() {
        assertEquals("jimbo-app · Notifications", parse(full - "feature").text)
    }

    @Test fun `with neither theme nor feature the text is the project alone`() {
        val p = parse(full - "theme" - "feature")
        assertEquals("jimbo-app", p.text)
        assertFalse(p.title.contains("null"))
    }

    @Test fun `a path the app refuses becomes today`() {
        listOf("/vault-items/8317", "https://example.com/m/item", "/m/item');alert(1)//").forEach { bad ->
            assertEquals(bad, "/m/today", parse(full + ("path" to bad)).path)
        }
    }

    @Test fun `no path becomes today`() {
        assertEquals("/m/today", parse(full - "path").path)
    }
}
