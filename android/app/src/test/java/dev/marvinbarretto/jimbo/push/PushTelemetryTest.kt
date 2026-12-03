package dev.marvinbarretto.jimbo.push

import dev.marvinbarretto.jimbo.telemetry.PushCollector
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `push` collector's events, built by `PushCollector` (as WalkCollector builds walk events):
 * `received(messageId, sentAt, at)`, `tap(messageId, path, at)`, `register(ok, httpStatus, at)`.
 * None takes a title, and each payload holds only the keys listed here.
 */
class PushTelemetryTest {
    private val sent = Instant.parse("2026-12-03T10:00:00Z")
    private val at = sent.plusMillis(1500)

    @Test fun `is the push collector`() {
        assertEquals("push", PushCollector().id)
    }

    @Test fun `received carries the message id, when it was sent and the lag`() {
        val event = PushCollector.received("m-1", sentAt = sent, at = at)
        val payload = event.payload.orEmpty()
        assertEquals("push", event.collector)
        assertEquals("push.received", event.type)
        assertEquals(setOf("message_id", "sent_at", "lag_ms"), payload.keys)
        assertEquals("m-1", payload["message_id"])
        assertEquals(1500L, (payload["lag_ms"] as Number).toLong())
    }

    @Test fun `tap carries the message id and the path`() {
        val event = PushCollector.tap("m-1", "/m/item?seq=8317", at = at)
        assertEquals("push", event.collector)
        assertEquals("push.tap", event.type)
        assertEquals(mapOf("message_id" to "m-1", "path" to "/m/item?seq=8317"), event.payload)
    }

    @Test fun `register carries ok and the http status`() {
        val event = PushCollector.register(ok = true, httpStatus = 200, at = at)
        assertEquals("push", event.collector)
        assertEquals("push.register", event.type)
        assertEquals(mapOf("ok" to true, "http_status" to 200), event.payload)
    }

    @Test fun `a failed register says so`() {
        val payload = PushCollector.register(ok = false, httpStatus = 503, at = at).payload.orEmpty()
        assertEquals(false, payload["ok"])
        assertEquals(503, payload["http_status"])
    }
}
