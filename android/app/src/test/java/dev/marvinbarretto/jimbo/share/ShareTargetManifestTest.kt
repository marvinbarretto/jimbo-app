package dev.marvinbarretto.jimbo.share

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One entry in the share sheet, and it is the one with the note field. With an instant "Jimbo" beside
 * "Jimbo + note", the note one went unused from 6 Dec 2026. The name stays: Android ranks targets by component.
 */
class ShareTargetManifestTest {

    @Test
    fun theOnlyShareTargetIsTheNoteSheet() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val targets = Regex("""<activity\b.*?</activity>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifest)
            .map { it.value }
            .filter { "android.intent.action.SEND" in it }
            .toList()

        assertEquals(
            listOf(".share.ShareActivity"),
            targets.map { Regex("""android:name="([^"]+)"""").find(it)!!.groupValues[1] },
        )
        assertEquals(true, "@style/ShareSheet" in targets.single())
    }
}
