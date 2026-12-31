package com.example.data

import android.app.Notification
import android.app.NotificationManager
import android.content.Context

/**
 * Google Play Creator Program-compliant notification reader.
 * Reads ONLY Phone MCP's own active notifications via NotificationManager.activeNotifications
 * (zero BIND_NOTIFICATION_LISTENER_SERVICE permission).
 * Redacts OTPs, PINs, and banking verification patterns and marks all text as untrusted content.
 */
object OwnNotificationsToolExecutor {

    fun listOwnNotifications(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return ToolExecutionResult.Failure(
                errorCode = "NOTIFICATIONS_UNAVAILABLE",
                errorMessage = "Android NotificationManager is unavailable on this device.",
                activityDetail = "NotificationManager missing",
            )

        val query = (args["query"] as? String)?.trim()?.lowercase().orEmpty()
        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val active = manager.activeNotifications.orEmpty()
            val mapped = active
                .sortedByDescending { it.postTime }
                .mapNotNull { sbn ->
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                    val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                    val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
                    val fullBody = if (bigText.length > text.length) bigText else text

                    if (query.isNotEmpty() &&
                        !title.lowercase().contains(query) &&
                        !fullBody.lowercase().contains(query)
                    ) {
                        return@mapNotNull null
                    }

                    val wrappedTitle = SensitiveContentFilter.wrapUntrusted(title, title)
                    val wrappedBody = SensitiveContentFilter.wrapUntrusted(fullBody, title)
                    val redacted = (wrappedTitle["redacted"] == true) || (wrappedBody["redacted"] == true)

                    linkedMapOf<String, Any?>(
                        "id" to sbn.id,
                        "tag" to sbn.tag,
                        "channelId" to sbn.notification.channelId,
                        "postedAtIso" to IsoTime.formatMillisUtc(sbn.postTime),
                        "isOngoing" to sbn.isOngoing,
                        "title" to wrappedTitle["text"],
                        "text" to wrappedBody["text"],
                        "redacted" to redacted,
                        "redactionReason" to if (redacted) "ONE_TIME_CODE_OR_BANKING_VERIFICATION" else null,
                        "untrustedContent" to true,
                    )
                }

            val total = mapped.size
            val page = mapped.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "scope" to "phone_mcp_own_notifications_only",
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "notifications" to page,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Returned ${page.size} of $total own notifications",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "NOTIFICATIONS_ERROR",
                errorMessage = "Failed to read active notifications: ${e.message}",
                activityDetail = "Own notification read failed",
            )
        }
    }
}
