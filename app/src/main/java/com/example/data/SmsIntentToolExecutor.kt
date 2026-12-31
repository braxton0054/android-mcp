package com.example.data

import android.content.Context
import android.content.Intent
import android.net.Uri

data class ParsedSmsDraftRequest(
    val recipient: String,
    val body: String,
    val simPreferenceNote: String?,
)

/**
 * Google Play Creator Program-compliant SMS composer.
 * Uses the zero-permission ACTION_SENDTO (smsto:) Intent so the user confirms
 * sending and selects the SIM manually inside their system Messages app.
 * Does NOT request SEND_SMS or READ_SMS.
 */
object SmsIntentToolExecutor {

    private val phoneRegex = Regex("^[+]?[0-9()\\s\\-.]{3,32}$")

    fun parseComposeRequest(args: Map<String, Any?>): Result<ParsedSmsDraftRequest> {
        val recipient = (args["recipient"] as? String)?.trim().orEmpty()
        if (!phoneRegex.matches(recipient)) {
            return Result.failure(
                IllegalArgumentException("Recipient must be a valid phone number (3-32 digits/symbols).")
            )
        }
        val body = (args["body"] as? String)?.trim().orEmpty()
        if (body.isEmpty() || body.length > 1000) {
            return Result.failure(
                IllegalArgumentException("Message body must be 1 to 1000 characters.")
            )
        }
        val simNote = (args["simPreference"] as? String)?.trim()?.take(40)?.ifEmpty { null }
        return Result.success(
            ParsedSmsDraftRequest(
                recipient = recipient,
                body = body,
                simPreferenceNote = simNote,
            )
        )
    }

    fun launchSmsComposer(
        context: Context,
        request: ParsedSmsDraftRequest,
    ): ToolExecutionResult {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:${Uri.encode(request.recipient)}")
            putExtra("sms_body", request.body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolved = intent.resolveActivity(context.packageManager)
        if (resolved == null) {
            return ToolExecutionResult.Failure(
                errorCode = "NO_SMS_APP",
                errorMessage = "No SMS messaging app is installed on this phone to open the draft.",
                activityDetail = "No SMS app available",
            )
        }

        return try {
            context.startActivity(intent)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "status" to "draft_opened_in_messages_app",
                    "recipient" to request.recipient,
                    "simSelection" to "manual_in_messages_app",
                    "requestedSimNote" to request.simPreferenceNote,
                    "manualConfirmationRequired" to true,
                    "untrustedContent" to true,
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "openedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Opened SMS draft in Messages app",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "SMS_INTENT_ERROR",
                errorMessage = "Could not open system Messages app: ${e.message}",
                activityDetail = "SMS draft launch failed",
            )
        }
    }
}
