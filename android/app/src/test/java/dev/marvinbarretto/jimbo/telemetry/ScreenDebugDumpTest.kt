package dev.marvinbarretto.jimbo.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The debug dump records everything except direct messages and passwords (LOC-6703). */
class ScreenDebugDumpTest {

    private class Node(
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hint: String? = null,
        override val isPassword: Boolean = false,
        private val children: List<Node> = emptyList(),
    ) : NodeView {
        override val packageName = INSTAGRAM_PACKAGE
        override val className = "android.view.View"
        override val viewId: String? = null
        override val isClickable = false
        override val childCount get() = children.size
        override fun child(index: Int): NodeView = children[index]
    }

    private fun screen(vararg nodes: Node) = Node(children = nodes.toList())

    @Test
    fun `skips message threads, the inbox and password screens`() {
        assertEquals("message thread", privateScreenReason(screen(Node(hint = "Message\u2026"))))
        assertEquals("messages", privateScreenReason(screen(Node(contentDescription = "Audio call"))))
        assertEquals("messages", privateScreenReason(screen(Node(text = "Requests"))))
        assertEquals("password field", privateScreenReason(screen(Node(isPassword = true))))
    }

    @Test
    fun `keeps a feed, a story and a profile`() {
        assertNull(privateScreenReason(screen(Node(contentDescription = "samsbarwatford posted a photo 2 hours ago"))))
        assertNull("a story's reply box", privateScreenReason(screen(Node(hint = "Send message"))))
        assertNull("a profile's button", privateScreenReason(screen(Node(text = "Message"))))
    }

    @Test
    fun `writes every node with its depth and words`() {
        val json = treeToJson(screen(Node(text = "Friday 8pm")))
        assertEquals(2, json.length())
        assertEquals(1, json.getJSONObject(1).getInt("d"))
        assertEquals("Friday 8pm", json.getJSONObject(1).getString("text"))
    }
}
