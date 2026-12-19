package dev.marvinbarretto.jimbo.push

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.marvinbarretto.jimbo.MainActivity
import dev.marvinbarretto.jimbo.NotificationChannels
import dev.marvinbarretto.jimbo.R
import dev.marvinbarretto.jimbo.telemetry.PushCollector
import dev.marvinbarretto.jimbo.widgets.WidgetLinks
import java.time.Instant
import kotlinx.coroutines.runBlocking

/** Shows jimbo-api's data messages on the `boris` channel, the hourly question on `break`. */
class JimboMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        PushRegistration.enqueue(applicationContext, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val at = Instant.now()
        val messageId = message.messageId.orEmpty()
        val payload = PushPayload.parse(message.data)
        if (payload == null) Log.w(PUSH_TAG, "Message $messageId has no handle or title: not shown")
        else show(payload, messageId)
        // Already off the main thread, and the process may be stopped once this returns, so the write is awaited.
        val sentAt = message.sentTime.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
        runBlocking { PushEvents.record(applicationContext, PushCollector.received(messageId, sentAt, at)) }
    }

    private fun show(payload: PushPayload, messageId: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationChannels.ensureCreated(this)
        // A later phase of the same item replaces its earlier notification.
        val id = payload.handle.hashCode()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Extras do not tell two PendingIntents apart; the data URI does.
            data = Uri.parse("jimbo-push://open/${payload.handle}")
            putExtra(WidgetLinks.EXTRA_PATH, payload.path)
            putExtra(EXTRA_MESSAGE_ID, messageId)
        }
        val tap = PendingIntent.getActivity(this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, payload.channel)
            .setSmallIcon(R.drawable.ic_push)
            .setContentTitle(payload.title)
            .setContentText(payload.text)
            .setSubText(payload.subtext)
            .setStyle(NotificationCompat.BigTextStyle().bigText(payload.bigText))
            .setContentIntent(tap)
            .setAutoCancel(true)
        parseColor(payload.projectColor)?.let { builder.setColor(it) }
        payload.actor?.let { builder.setLargeIcon(monogram(it)) }
        NotificationManagerCompat.from(this).notify(id, builder.build())
    }

    private fun parseColor(raw: String?): Int? = raw?.let { runCatching { Color.parseColor(it) }.getOrNull() }

    /** The actor's initial on a disc in the actor's colour. */
    private fun monogram(actor: String): Bitmap {
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(ACTOR_COLORS[actor] ?: "#6b7280") }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = size * 0.5f
        paint.typeface = Typeface.DEFAULT_BOLD
        canvas.drawText(actor.take(1).uppercase(), size / 2f, size / 2f - (paint.ascent() + paint.descent()) / 2, paint)
        return bitmap
    }

    companion object {
        const val EXTRA_MESSAGE_ID = "jimbo_push_message_id"

        // The message carries no actor colour; these are jimbo-api's (services/morning-review-render.ts).
        private val ACTOR_COLORS = mapOf(
            "marvin" to "#c46a2e",
            "kipper" to "#2f8a78",
            "boris" to "#3f6fb8",
            "jeffrey" to "#3a93c2",
            "jimbo" to "#8a55c0",
        )
    }
}
