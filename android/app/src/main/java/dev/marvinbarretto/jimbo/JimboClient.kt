package dev.marvinbarretto.jimbo

import java.io.OutputStreamWriter
import java.net.CookieHandler
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * HTTP client that POSTs telemetry data to the Jimbo API.
 *
 * TLS is checked the normal way. Until 2026-10-13 this accepted any
 * certificate and any hostname, left over from a self-signed VPS cert; the API
 * now sits behind a real certificate (jimbo.fourfoldmedia.uk), and
 * TlsVerificationTest keeps verification switched on.
 */
object JimboClient {

    fun postTelemetryEvents(jsonBody: String): Pair<Int, String> =
        postJson("/api/telemetry/events", jsonBody)

    fun postGymSession(jsonBody: String): Pair<Int, String> =
        postJson("/api/gym/sessions", jsonBody)

    fun postGymCardio(sessionId: String, jsonBody: String): Pair<Int, String> =
        postJson("/api/gym/sessions/$sessionId/cardio", jsonBody)

    fun patchGymSession(sessionId: String, jsonBody: String): Pair<Int, String> =
        sendJson("PATCH", "/api/gym/sessions/$sessionId", jsonBody)

    fun getJson(path: String): Pair<Int, String> = sendJson("GET", path, null)

    /** Unshown entries of one Jimbo list (status want), at most [limit]. */
    fun getWantedListEntries(list: String, limit: Int = 50): Pair<Int, String> =
        sendJson("GET", "/api/lists/entries?list=$list&status=want&limit=$limit", null)

    fun patchListEntry(entryId: String, jsonBody: String): Pair<Int, String> =
        sendJson("PATCH", "/api/lists/entries/$entryId", jsonBody)

    /**
     * BuildConfig.JIMBO_API_URL comes from local.properties and JIMBO_API_KEY
     * from the environment at build time: `scripts/install-phone.sh` runs the
     * build under `op run`, so the key's only home is 1Password (Fleet/phone).
     */
    fun postJson(path: String, jsonBody: String): Pair<Int, String> =
        sendJson("POST", path, jsonBody)

    /**
     * Native calls carry the phone key and nothing else. Capacitor's CapacitorCookies.load() installs a
     * process-wide CookieHandler backed by the WebView's cookie store, enabled or not, so once the WebView
     * had opened in a process every call here also sent his signed-in /m session cookie. The API reads a
     * valid cookie before the key, so those calls landed as `via: dashboard` and the door flagged every
     * share ("source url is sent only via phone"), 19 to 30 Nov 2026 (jimbo
     * docs/checks/2026-11-30-shares-sent-with-the-webview-cookie.md). Nothing native uses that handler
     * (CapacitorHttp is off), so it is dropped before each connection opens, which is when Android's
     * HttpURLConnection copies the default.
     */
    internal fun dropWebViewCookies() {
        if (CookieHandler.getDefault() != null) CookieHandler.setDefault(null)
    }

    private fun sendJson(method: String, path: String, jsonBody: String?): Pair<Int, String> {
        dropWebViewCookies()
        val endpoint = "${BuildConfig.JIMBO_API_URL}$path"
        android.util.Log.d("JimboSync", "$method $endpoint (${jsonBody?.length ?: 0} bytes)")
        val url = URL(endpoint)

        val conn = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = method
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-API-Key", BuildConfig.JIMBO_API_KEY)
            doOutput = jsonBody != null
            connectTimeout = 15_000
            readTimeout = 30_000
        }

        if (jsonBody != null) OutputStreamWriter(conn.outputStream).use { it.write(jsonBody) }

        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            .bufferedReader().readText()
        android.util.Log.d("JimboSync", "$method response: $code — $body")
        return Pair(code, body)
    }
}
