package dev.marvinbarretto.jimbo.push

import dev.marvinbarretto.jimbo.telemetry.PushCollector
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `push` collector's events, built by `PushCollector` (as WalkCollector builds walk events):
 * `received(messageId, sentAt, at)`, `tap(messageId, path, at)`, `register(ok, httpStatus, at)`.
 * None takes a title, and no payload carries one, under any key.
 */
class PushTelemetryTest {
    private val sent = Instant.parse("2026-12-03T10:00:00Z")
    private val at = sent.plusMillis(1500)

    // No key names a title, and no value holds text beyond the expected strings.
    private fun assertNoTitle(payload: Map<String, Any?>, vararg strings: String) {
        assertTrue(payload.keys.none { it.contains("title", ignoreCase = true) })
        payload.filterKeys { it != "sent_at" }.values
            .filterNot { it == null || it is Number || it is Boolean }
            .forEach { assertTrue("unexpected text in the payload: $it", it in strings) }
        // sent_at is a time, as a number or an ISO string, so it cannot hold a title either.
        payload["sent_at"]?.let { assertTrue(it.toString().matches(Regex("[0-9TZ:.+\\- ]+"))) }
    }

    @Test fun `is the push collector`() {
        assertEquals("push", PushCollector().id)
    }

    @Test fun `received carries the message id, when it was sent and the lag`() {
        val event = PushCollector.received("m-1", sentAt = sent, at = at)
        val payload = event.payload.orEmpty()
        assertEquals("push", event.collector)
        assertEquals("push.received", event.type)
        assertTrue(payload.containsKey("sent_at"))
        assertNoTitle(payload, "m-1")
        assertEquals("m-1", payload["message_id"])
        assertEquals(1500L, (payload["lag_ms"] as Number).toLong())
    }

    @Test fun `tap carries the message id and the path`() {
        val event = PushCollector.tap("m-1", "/m/item?seq=8317", at = at)
        assertEquals("push", event.collector)
        assertEquals("push.tap", event.type)
        val payload = event.payload.orEmpty()
        assertEquals("m-1", payload["message_id"])
        assertEquals("/m/item?seq=8317", payload["path"])
        assertNoTitle(payload, "m-1", "/m/item?seq=8317")
    }

    @Test fun `register carries ok and the http status`() {
        val event = PushCollector.register(ok = true, httpStatus = 200, at = at)
        assertEquals("push", event.collector)
        assertEquals("push.register", event.type)
        val payload = event.payload.orEmpty()
        assertEquals(true, payload["ok"])
        assertEquals(200, payload["http_status"])
        assertNoTitle(payload)
    }

    @Test fun `a failed register says so`() {
        val payload = PushCollector.register(ok = false, httpStatus = 503, at = at).payload.orEmpty()
        assertEquals(false, payload["ok"])
        assertEquals(503, payload["http_status"])
    }
}
