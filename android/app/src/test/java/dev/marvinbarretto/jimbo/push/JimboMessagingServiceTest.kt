package dev.marvinbarretto.jimbo.push

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.google.firebase.messaging.RemoteMessage
import dev.marvinbarretto.jimbo.MainActivity
import dev.marvinbarretto.jimbo.widgets.WidgetLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Runs the real service on a data message and reads what it posted.
 *
 * Needs, in android/app/build.gradle: `testImplementation "org.robolectric:robolectric:<4.14 or later>"`
 * and `testOptions { unitTests { includeAndroidResources = true } }`.
 * A plain Application stands in for JimboApplication, and there is no google-services.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JimboMessagingServiceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = app.getSystemService(NotificationManager::class.java)

    private val data = mapOf(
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

    private fun receive(payload: Map<String, String>): Notification {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(JimboMessagingService::class.java).create().get()
        service.onMessageReceived(
            RemoteMessage.Builder("jimbo@fcm.googleapis.com").setMessageId("m-1").setData(payload).build(),
        )
        val posted = shadowOf(manager).allNotifications
        assertEquals(1, posted.size)
        return posted.single()
    }

    private fun tapPath(n: Notification): String? =
        shadowOf(n.contentIntent).savedIntent.getStringExtra(WidgetLinks.EXTRA_PATH)

    @Test fun `posts on the boris channel, which exists`() {
        val n = receive(data)
        assertEquals("boris", n.channelId)
        assertNotNull(manager.getNotificationChannel("boris"))
    }

    @Test fun `the hourly question pops up on its own channel`() {
        val n = receive(data + ("kind" to "hourly.question"))
        assertEquals("break", n.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("break").importance)
    }

    @Test fun `is a BigText notification carrying the feature's full name`() {
        val extras = receive(data).extras
        assertEquals(Notification.BigTextStyle::class.java.name, extras.getString(Notification.EXTRA_TEMPLATE))
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(big, big.contains("Real push for jimbo-app"))
    }

    @Test fun `a tap opens MainActivity with the path`() {
        val n = receive(data)
        val intent = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals("/m/item?seq=8317", tapPath(n))
    }

    @Test fun `a refused path taps through to today`() {
        assertEquals("/m/today", tapPath(receive(data + ("path" to "https://example.com/"))))
    }
}
