package dev.marvinbarretto.jimbo.push

import dev.marvinbarretto.jimbo.NotificationChannels
import dev.marvinbarretto.jimbo.widgets.WidgetLinks

/**
 * One FCM data message from jimbo-api (its PhonePush schema: every value a string, optional fields left out),
 * as the notification shows it. Kept free of Android types so it is unit-testable on the JVM.
 */
data class PushPayload(
    val handle: String,
    val title: String,
    val text: String,
    val bigText: String,
    val subtext: String?,
    val path: String,
    val projectColor: String?,
    val actor: String?,
    val channel: String,
) {
    companion object {
        /** Null for a message with no handle or no title: there is nothing to show. */
        fun parse(data: Map<String, String>): PushPayload? {
            fun field(key: String) = data[key]?.takeIf { it.isNotBlank() }
            val handle = field("handle") ?: return null
            val title = field("title") ?: return null
            val project = field("project")
            val theme = field("theme")
            val feature = field("feature")
            val text = listOfNotNull(project, theme, feature).joinToString(" · ")
            // Expanded, the feature's name leads on its own line so a long one is not cut.
            val bigText = if (feature == null) text else
                listOf(feature, listOfNotNull(project, theme).joinToString(" · ")).filter { it.isNotEmpty() }.joinToString("\n")
            return PushPayload(
                handle = handle,
                title = "$handle $title",
                text = text,
                bigText = bigText,
                subtext = field("phase"),
                path = WidgetLinks.sanitize(data["path"]) ?: WidgetLinks.TODAY,
                projectColor = field("project_color"),
                actor = field("actor"),
                channel = if (field("kind") == "hourly.question") NotificationChannels.BREAK else NotificationChannels.BORIS,
            )
        }
    }
}
