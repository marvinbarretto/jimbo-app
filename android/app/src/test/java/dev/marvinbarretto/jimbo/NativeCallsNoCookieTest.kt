package dev.marvinbarretto.jimbo

import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Native calls must reach the API as the phone, never on his WebView session cookie: Capacitor installs a
 * cookie handler over the WebView's store, and the API prefers a valid cookie to the key, so from 19 to
 * 30 Nov every share landed `via: dashboard` and the door flagged it.
 */
class NativeCallsNoCookieTest {

    @After fun reset() = CookieHandler.setDefault(null)

    @Test
    fun dropsAnInstalledCookieHandler() {
        CookieHandler.setDefault(CookieManager())
        JimboClient.dropWebViewCookies()
        assertNull(CookieHandler.getDefault())
    }

    @Test
    fun dropsItBeforeOpeningTheConnection() {
        val src = File("src/main/java/dev/marvinbarretto/jimbo/JimboClient.kt").readText()
        val send = src.substringAfter("private fun sendJson(")
        assertTrue(
            "sendJson must drop the cookie handler before openConnection",
            send.indexOf("dropWebViewCookies()") in 0 until send.indexOf("openConnection"),
        )
    }
}
