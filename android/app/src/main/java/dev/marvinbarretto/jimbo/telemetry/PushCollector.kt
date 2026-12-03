package dev.marvinbarretto.jimbo.telemetry

import java.time.Duration
import java.time.Instant

/**
 * Push (push.received / push.tap / push.register). Events come from push/ and MainActivity, not from polling;
 * this entry gives the collector a setting row. Never the notification's title or any other of its text.
 */
class PushCollector : Collector {
    override val id: String = ID
    override val defaultEnabled: Boolean = true
    override val cadence: CollectorCadence = CollectorCadence.Realtime
    override suspend fun collect(window: TimeWindow): List<RawEvent> = emptyList()

    companion object {
        const val ID = "push"

        /** A message arrived. [sentAt] is FCM's send time, absent when it gave none. */
        fun received(messageId: String, sentAt: Instant?, at: Instant) = RawEvent(
            collector = ID, type = "push.received", ts = at,
            payload = buildMap {
                put("message_id", messageId)
                if (sentAt != null) {
                    put("sent_at", sentAt.toString())
                    put("lag_ms", Duration.between(sentAt, at).toMillis())
                }
            },
        )

        fun tap(messageId: String, path: String, at: Instant) = RawEvent(
            collector = ID, type = "push.tap", ts = at,
            payload = mapOf("message_id" to messageId, "path" to path),
        )

        /** A token registration attempt; no status when the request never got an answer. */
        fun register(ok: Boolean, httpStatus: Int?, at: Instant) = RawEvent(
            collector = ID, type = "push.register", ts = at,
            payload = buildMap { put("ok", ok); httpStatus?.let { put("http_status", it) } },
        )
    }
}
