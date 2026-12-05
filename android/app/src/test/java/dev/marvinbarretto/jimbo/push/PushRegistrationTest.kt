package dev.marvinbarretto.jimbo.push

import androidx.work.ListenableWorker
import dev.marvinbarretto.jimbo.BuildConfig
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The registration the WorkManager job runs: `PushRegistration.register(token, post)`, where `post` is
 * (path, jsonBody) -> (status, body), the shape of `JimboClient::postJson`. It returns the job's
 * `ListenableWorker.Result`.
 */
class PushRegistrationTest {
    private val token = "fcm-token-" + "a".repeat(140)

    private fun register(post: (String, String) -> Pair<Int, String>): ListenableWorker.Result =
        runBlocking { PushRegistration.register(token, post) }

    @Test fun `posts app, device id, platform and token to the devices endpoint`() {
        val calls = mutableListOf<Pair<String, String>>()
        val result = register { path, body -> calls += path to body; 200 to "{}" }

        assertEquals(1, calls.size)
        assertEquals("/api/push/devices", calls[0].first)
        val body = JSONObject(calls[0].second)
        assertEquals("jimbo-app", body.getString("app"))
        assertEquals(BuildConfig.JIMBO_DEVICE_ID, body.getString("device_id"))
        assertEquals("android", body.getString("platform"))
        assertEquals(token, body.getString("token"))
        assertEquals(ListenableWorker.Result.success(), result)
    }

    @Test fun `a server error is retried`() {
        assertEquals(ListenableWorker.Result.retry(), register { _, _ -> 503 to "unavailable" })
    }

    @Test fun `a network failure is retried`() {
        assertEquals(ListenableWorker.Result.retry(), register { _, _ -> throw IOException("offline") })
    }

    @Test fun `a token fetch that throws asks for a retry, not a crash`() {
        assertEquals(null, PushRegistration.fetchToken { throw IOException("FIS_AUTH_ERROR") })
    }

    @Test fun `a token fetch that answers passes the token on`() {
        assertEquals(token, PushRegistration.fetchToken { token })
    }
}
