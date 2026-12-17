package dev.marvinbarretto.jimbo.telemetry

import org.json.JSONArray
import org.json.JSONObject

/**
 * ScreenDebugDump — everything a settled Instagram screen offers, for working out what
 * can be got from a scroll (LOC-6703, 16 Dec 2026).
 *
 * WHY
 * The capture lane keeps only what its rules recognise, so a missed poster leaves no
 * evidence. In debug mode the service also writes every settle to disk: the whole node
 * tree, a screenshot of Instagram's window and what the harvester made of it, with no
 * allowlist. Extraction and crop rules can then be tried against real frames offline.
 *
 * WHERE IT GOES
 * The app's `noBackupFilesDir/screen-debug/` only: never uploaded, never in a Google
 * backup, pulled to the Mac by `scripts/pull-screen-debug.sh`. It holds friends' posts.
 * Direct messages and password screens are not recorded ([privateScreenReason]).
 *
 * Pure, like the harvester: a tree in, data out. The service owns the files.
 */

/** Turn the dump off here. Debug builds only either way. */
internal const val SCREEN_DEBUG_DUMP = false

/** Stop writing past this, so a long week of scrolling can't fill the phone. */
internal const val SCREEN_DEBUG_MAX_BYTES = 2L * 1024 * 1024 * 1024

private const val MAX_NODES = 4000
private const val MAX_DEPTH = 80

/** Flatten the tree depth-first, keeping each node's depth. Capped against a runaway tree. */
private fun walk(root: NodeView): List<Pair<Int, NodeView>> {
    val out = mutableListOf<Pair<Int, NodeView>>()
    fun visit(node: NodeView, depth: Int) {
        if (out.size >= MAX_NODES || depth > MAX_DEPTH) return
        out += depth to node
        for (i in 0 until node.childCount) visit(node.child(i) ?: continue, depth + 1)
    }
    visit(root, 0)
    return out
}

private val MESSAGE_BOX = Regex("""^Message(…|\.\.\.)$""")
private val MESSAGE_LABELS = setOf("Audio call", "Video call", "New message", "Requests")

/**
 * Why this screen must not be recorded, or null when it may. Pessimistic: a false match
 * costs one frame. A story's "Send message" reply box and a profile's "Message" button
 * do not match.
 */
internal fun privateScreenReason(root: NodeView): String? {
    for ((_, node) in walk(root)) {
        if (node.isPassword) return "password field"
        val text = node.text?.trim().orEmpty()
        val desc = node.contentDescription?.trim().orEmpty()
        val hint = node.hint?.trim().orEmpty()
        if (MESSAGE_BOX.matches(hint) || MESSAGE_BOX.matches(text)) return "message thread"
        if (desc in MESSAGE_LABELS || text in MESSAGE_LABELS) return "messages"
    }
    return null
}

internal fun treeToJson(root: NodeView): JSONArray = JSONArray().also { array ->
    for ((depth, node) in walk(root)) {
        val o = JSONObject().put("d", depth).put("cls", shortClassName(node.className))
        node.viewId?.let { o.put("id", shortViewId(it)) }
        node.text?.takeIf { it.isNotBlank() }?.let { o.put("text", it) }
        node.contentDescription?.takeIf { it.isNotBlank() }?.let { o.put("desc", it) }
        node.hint?.takeIf { it.isNotBlank() }?.let { o.put("hint", it) }
        node.bounds?.let { o.put("b", boundsToJson(it)) }
        if (node.isClickable) o.put("click", true)
        array.put(o)
    }
}

private fun boundsToJson(b: NodeBounds) = JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom)

internal fun postsToJson(posts: List<HarvestedPost>, allowlist: ScreenAllowlist): JSONArray =
    JSONArray().also { array ->
        for (p in posts) {
            array.put(
                JSONObject()
                    .put("handle", p.handle)
                    .put("allowlisted", allowlist.allows(p.handle))
                    .put("kind", p.kind.wireValue())
                    .put("hash", p.contentHash)
                    .putOpt("caption", p.caption)
                    .put("captionTruncated", p.captionTruncated)
                    .putOpt("altText", p.altText)
                    .putOpt("location", p.locationName)
                    .putOpt("when", p.postedAtLabel)
                    .putOpt("bounds", p.bounds?.let(::boundsToJson))
                    .putOpt("mediaBounds", p.mediaBounds?.let(::boundsToJson))
                    .putOpt("carouselPage", p.carouselPage)
                    .putOpt("carouselPages", p.carouselPages),
            )
        }
    }
