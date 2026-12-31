package com.example.data

import android.content.Context
import com.example.service.McpNotificationListenerService

/**
 * Executes list_notifications and search_notifications against McpNotificationListenerService,
 * enforcing the user's per-app allow list, OTP/PIN/banking redaction, anti-oracle filtering,
 * and untrusted-content markers.
 */
object NotificationListenerToolExecutor {

    suspend fun listNotifications(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!McpNotificationListenerService.isEnabled(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Notification Access is disabled. Enable Phone MCP in Android Notification Access settings.",
                outcome = "DENIED",
                activityDetail = "Blocked: NotificationListener disabled",
            )
        }

        val allowed = PreferencesStore(context).getAllowedNotificationPackages()
        val filterPkg = (args["packageName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (filterPkg != null && filterPkg !in allowed) {
            return ToolExecutionResult.Failure(
                errorCode = "APP_NOT_ALLOWED",
                errorMessage = "Package '$filterPkg' is not in your Notification Allow List.",
                outcome = "DENIED",
                activityDetail = "Blocked: app not allow-listed",
            )
        }

        if (allowed.isEmpty()) {
            return ToolExecutionResult.Success(
                data = linkedMapOf(
                    "totalMatched" to 0,
                    "offset" to 0,
                    "limit" to 20,
                    "hasMore" to false,
                    "allowedApps" to emptyList<String>(),
                    "note" to "No apps are in your Notification Allow List yet. Add allowed apps on the Bridge tab.",
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "notifications" to emptyList<Map<String, Any?>>(),
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "0 notifications (allow list empty)",
            )
        }

        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        val allItems = McpNotificationListenerService.snapshotForAllowed(context, allowed)
            .filter { filterPkg == null || it.packageName == filterPkg }
            .map { n ->
                val wrappedTitle = SensitiveContentFilter.wrapUntrusted(n.title, "${n.appLabel} ${n.title}")
                val wrappedText = SensitiveContentFilter.wrapUntrusted(n.text, "${n.appLabel} ${n.title}")
                val redacted = (wrappedTitle["redacted"] == true) || (wrappedText["redacted"] == true)
                linkedMapOf<String, Any?>(
                    "packageName" to n.packageName,
                    "appLabel" to n.appLabel,
                    "title" to wrappedTitle["text"],
                    "text" to wrappedText["text"],
                    "postedAtIso" to IsoTime.formatMillisUtc(n.postedAtMs),
                    "isOngoing" to n.isOngoing,
                    "redacted" to redacted,
                    "redactionReason" to if (redacted) "ONE_TIME_CODE_OR_BANKING_VERIFICATION" else null,
                    "untrustedContent" to true,
                )
            }

        val total = allItems.size
        val page = allItems.drop(offset).take(limit)
        return ToolExecutionResult.Success(
            data = linkedMapOf(
                "totalMatched" to total,
                "offset" to offset,
                "limit" to limit,
                "hasMore" to (offset + page.size < total),
                "allowedApps" to allowed.sorted(),
                "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                "notifications" to page,
                "queriedAtIso" to IsoTime.nowUtc(),
            ),
            activityDetail = "Returned ${page.size} of $total allow-listed notifications",
        )
    }

    suspend fun searchNotifications(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!McpNotificationListenerService.isEnabled(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Notification Access is disabled. Enable Phone MCP in Android Notification Access settings.",
                outcome = "DENIED",
                activityDetail = "Blocked: NotificationListener disabled",
            )
        }
        val query = (args["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > 100) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Query must be between 1 and 100 characters.",
                activityDetail = "Invalid notification query",
            )
        }

        val allowed = PreferencesStore(context).getAllowedNotificationPackages()
        val filterPkg = (args["packageName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (filterPkg != null && filterPkg !in allowed) {
            return ToolExecutionResult.Failure(
                errorCode = "APP_NOT_ALLOWED",
                errorMessage = "Package '$filterPkg' is not in your Notification Allow List.",
                outcome = "DENIED",
                activityDetail = "Blocked: app not allow-listed",
            )
        }

        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)
        val qLower = query.lowercase()

        val matches = McpNotificationListenerService.snapshotForAllowed(context, allowed)
            .filter { filterPkg == null || it.packageName == filterPkg }
            .mapNotNull { n ->
                // Anti-oracle: exclude OTPs, PINs, and banking verification alerts BEFORE matching query.
                if (SensitiveContentFilter.isSensitiveVerificationMessage(n.text, "${n.appLabel} ${n.title}") ||
                    SensitiveContentFilter.isSensitiveVerificationMessage(n.title, n.appLabel)
                ) {
                    return@mapNotNull null
                }
                val safeTitle = SensitiveContentFilter.redactInlineSecrets(n.title)
                val safeText = SensitiveContentFilter.redactInlineSecrets(n.text)
                if (!safeTitle.lowercase().contains(qLower) &&
                    !safeText.lowercase().contains(qLower) &&
                    !n.appLabel.lowercase().contains(qLower)
                ) {
                    return@mapNotNull null
                }
                linkedMapOf<String, Any?>(
                    "packageName" to n.packageName,
                    "appLabel" to n.appLabel,
                    "title" to safeTitle,
                    "text" to safeText,
                    "postedAtIso" to IsoTime.formatMillisUtc(n.postedAtMs),
                    "isOngoing" to n.isOngoing,
                    "redacted" to false,
                    "untrustedContent" to true,
                )
            }

        val total = matches.size
        val page = matches.drop(offset).take(limit)
        return ToolExecutionResult.Success(
            data = linkedMapOf(
                "query" to query,
                "totalMatched" to total,
                "offset" to offset,
                "limit" to limit,
                "hasMore" to (offset + page.size < total),
                "allowedApps" to allowed.sorted(),
                "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                "notifications" to page,
                "queriedAtIso" to IsoTime.nowUtc(),
            ),
            activityDetail = "Matched ${page.size} of $total non-sensitive notifications",
        )
    }
}
