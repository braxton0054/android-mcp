package com.example.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

data class SimSlotInfo(
    val subscriptionId: Int,
    val simSlotIndex: Int,
    val label: String,
)

data class ParsedSendSmsRequest(
    val recipient: String,
    val body: String,
    val simSlot: Int?,
    val subscriptionId: Int?,
)

/**
 * Full real SMS executor (READ_SMS, SEND_SMS, READ_PHONE_STATE for dual SIM).
 * - Filters out one-time codes, PINs, and banking verification messages from all results.
 * - Filters sensitive messages BEFORE matching search queries (anti-oracle).
 * - Marks all message text as untrusted content.
 */
object SmsToolExecutor {

    private const val MAX_SCAN_ROWS = 1000
    private const val SEND_TIMEOUT_MS = 15_000L
    private val phoneRegex = Regex("^[+]?[0-9()\\s\\-.]{3,32}$")

    fun hasReadSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasSendSms(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasPhoneState(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun getActiveSims(context: Context): List<SimSlotInfo> {
        if (!hasPhoneState(context)) return emptyList()
        return try {
            val subMgr = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
            subMgr.activeSubscriptionInfoList.orEmpty().map { info ->
                val carrier = info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                val display = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                val label = listOfNotNull("SIM ${info.simSlotIndex + 1}", display ?: carrier)
                    .joinToString(" • ")
                SimSlotInfo(
                    subscriptionId = info.subscriptionId,
                    simSlotIndex = info.simSlotIndex,
                    label = label,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun resolveSim(context: Context, req: ParsedSendSmsRequest): SimSlotInfo? {
        val sims = getActiveSims(context)
        if (sims.isEmpty()) return null
        return when {
            req.subscriptionId != null -> sims.firstOrNull { it.subscriptionId == req.subscriptionId }
            req.simSlot != null -> sims.firstOrNull { it.simSlotIndex == req.simSlot }
            else -> sims.firstOrNull()
        }
    }

    fun listSmsThreads(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadSms(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_SMS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_SMS missing",
            )
        }
        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val projection = arrayOf(
                Telephony.Sms.THREAD_ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE,
                Telephony.Sms.READ,
            )

            data class ThreadAgg(
                val threadId: Long,
                val address: String,
                var count: Int,
                val lastDateMs: Long,
                val lastType: Int,
                val lastBody: String,
                var unreadCount: Int,
            )

            val byThread = linkedMapOf<Long, ThreadAgg>()
            var scanned = 0
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && scanned < MAX_SCAN_ROWS) {
                    scanned++
                    val threadId = cursor.getLong(0)
                    val address = cursor.getString(1).orEmpty()
                    val body = cursor.getString(2).orEmpty()
                    val dateMs = cursor.getLong(3)
                    val type = cursor.getInt(4)
                    val isRead = cursor.getInt(5) == 1

                    val existing = byThread[threadId]
                    if (existing == null) {
                        byThread[threadId] = ThreadAgg(
                            threadId = threadId,
                            address = address,
                            count = 1,
                            lastDateMs = dateMs,
                            lastType = type,
                            lastBody = body,
                            unreadCount = if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) 1 else 0,
                        )
                    } else {
                        existing.count += 1
                        if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                            existing.unreadCount += 1
                        }
                    }
                }
            }

            val allThreads = byThread.values.map { t ->
                val wrapped = SensitiveContentFilter.wrapUntrusted(t.lastBody, t.address)
                linkedMapOf<String, Any?>(
                    "threadId" to t.threadId,
                    "address" to t.address,
                    "messageCount" to t.count,
                    "unreadCount" to t.unreadCount,
                    "lastMessageIso" to IsoTime.formatMillisUtc(t.lastDateMs),
                    "lastDirection" to smsDirection(t.lastType),
                    "snippet" to wrapped["text"],
                    "redacted" to wrapped["redacted"],
                    "untrustedContent" to true,
                )
            }

            val total = allThreads.size
            val page = allThreads.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "threads" to page,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Returned ${page.size} of $total SMS threads",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "SMS permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied SMS read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "SMS_ERROR",
                errorMessage = "Failed to list SMS threads: ${e.message}",
                activityDetail = "SMS thread list failed",
            )
        }
    }

    fun readSms(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadSms(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_SMS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_SMS missing",
            )
        }
        val threadId = (args["threadId"] as? Number)?.toLong()?.takeIf { it > 0L }
        val address = (args["address"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (threadId == null && address == null) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Provide either threadId or address.",
                activityDetail = "Missing threadId/address",
            )
        }
        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val selectionParts = mutableListOf<String>()
            val selectionArgs = mutableListOf<String>()
            if (threadId != null) {
                selectionParts.add("${Telephony.Sms.THREAD_ID} = ?")
                selectionArgs.add(threadId.toString())
            }
            if (address != null) {
                selectionParts.add("${Telephony.Sms.ADDRESS} LIKE ?")
                selectionArgs.add("%$address%")
            }

            val messages = mutableListOf<Map<String, Any?>>()
            var scanned = 0
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.READ,
                    Telephony.Sms.SUBSCRIPTION_ID,
                ),
                selectionParts.joinToString(" AND "),
                selectionArgs.toTypedArray(),
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && scanned < MAX_SCAN_ROWS) {
                    scanned++
                    val sender = cursor.getString(2).orEmpty()
                    val body = cursor.getString(3).orEmpty()
                    val wrapped = SensitiveContentFilter.wrapUntrusted(body, sender)
                    messages.add(
                        linkedMapOf(
                            "messageId" to cursor.getLong(0),
                            "threadId" to cursor.getLong(1),
                            "address" to sender,
                            "body" to wrapped["text"],
                            "redacted" to wrapped["redacted"],
                            "redactionReason" to wrapped["redactionReason"],
                            "timestampIso" to IsoTime.formatMillisUtc(cursor.getLong(4)),
                            "direction" to smsDirection(cursor.getInt(5)),
                            "read" to (cursor.getInt(6) == 1),
                            "subscriptionId" to cursor.getInt(7),
                            "untrustedContent" to true,
                        )
                    )
                }
            }

            val total = messages.size
            val page = messages.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "messages" to page,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Read ${page.size} of $total SMS messages",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "SMS permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied SMS read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "SMS_ERROR",
                errorMessage = "Failed to read SMS messages: ${e.message}",
                activityDetail = "SMS read failed",
            )
        }
    }

    fun searchSms(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadSms(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_SMS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_SMS missing",
            )
        }
        val query = (args["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > 100) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Query must be between 1 and 100 characters.",
                activityDetail = "Invalid SMS search query",
            )
        }
        val addressFilter = (args["address"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val qLower = query.lowercase()
            val matches = mutableListOf<Map<String, Any?>>()
            var scanned = 0
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(
                    Telephony.Sms._ID,
                    Telephony.Sms.THREAD_ID,
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.DATE,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.SUBSCRIPTION_ID,
                ),
                null,
                null,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && scanned < MAX_SCAN_ROWS) {
                    scanned++
                    val sender = cursor.getString(2).orEmpty()
                    if (addressFilter != null && !sender.contains(addressFilter, ignoreCase = true)) {
                        continue
                    }
                    val body = cursor.getString(3).orEmpty()
                    // Anti-oracle: exclude OTPs, PINs, and banking verification messages BEFORE matching query.
                    if (SensitiveContentFilter.isSensitiveVerificationMessage(body, sender)) {
                        continue
                    }
                    val safeBody = SensitiveContentFilter.redactInlineSecrets(body)
                    if (!safeBody.lowercase().contains(qLower) && !sender.lowercase().contains(qLower)) {
                        continue
                    }
                    matches.add(
                        linkedMapOf(
                            "messageId" to cursor.getLong(0),
                            "threadId" to cursor.getLong(1),
                            "address" to sender,
                            "body" to safeBody,
                            "redacted" to false,
                            "timestampIso" to IsoTime.formatMillisUtc(cursor.getLong(4)),
                            "direction" to smsDirection(cursor.getInt(5)),
                            "subscriptionId" to cursor.getInt(6),
                            "untrustedContent" to true,
                        )
                    )
                }
            }

            val total = matches.size
            val page = matches.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "query" to query,
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "untrustedNotice" to SensitiveContentFilter.UNTRUSTED_NOTICE,
                    "messages" to page,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Matched ${page.size} of $total non-sensitive SMS",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "SMS permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied SMS search",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "SMS_ERROR",
                errorMessage = "Failed to search SMS messages: ${e.message}",
                activityDetail = "SMS search failed",
            )
        }
    }

    fun parseSendSmsRequest(args: Map<String, Any?>): Result<ParsedSendSmsRequest> {
        val recipient = (args["recipient"] as? String)?.trim().orEmpty()
        if (!phoneRegex.matches(recipient)) {
            return Result.failure(IllegalArgumentException("Recipient must be a valid phone number."))
        }
        val body = (args["body"] as? String)?.trim().orEmpty()
        if (body.isEmpty() || body.length > 1000) {
            return Result.failure(IllegalArgumentException("Message body must be 1 to 1000 characters."))
        }
        val simSlot = (args["simSlot"] as? Number)?.toInt()
        val subscriptionId = (args["subscriptionId"] as? Number)?.toInt()?.takeIf { it > 0 }
        return Result.success(ParsedSendSmsRequest(recipient, body, simSlot, subscriptionId))
    }

    suspend fun sendSms(
        context: Context,
        request: ParsedSendSmsRequest,
        resolvedSim: SimSlotInfo?,
    ): ToolExecutionResult {
        if (!hasSendSms(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "SEND_SMS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: SEND_SMS missing",
            )
        }

        val smsManager: SmsManager = try {
            val subId = resolvedSim?.subscriptionId ?: request.subscriptionId
            when {
                subId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    context.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
                subId != null ->
                    @Suppress("DEPRECATION")
                    SmsManager.getSmsManagerForSubscriptionId(subId)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    context.getSystemService(SmsManager::class.java)
                else ->
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
            }
        } catch (e: Exception) {
            return ToolExecutionResult.Failure(
                errorCode = "SIM_UNAVAILABLE",
                errorMessage = "Could not select the requested SIM: ${e.message}",
                activityDetail = "SIM selection failed",
            )
        }

        return try {
            val parts = smsManager.divideMessage(request.body)
            val totalParts = parts.size.coerceAtLeast(1)
            val action = "com.example.action.SMS_SENT_${UUID.randomUUID()}"

            val resultCode = withTimeoutOrNull(SEND_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val completed = AtomicInteger(0)
                    var firstFailureCode: Int? = null
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(ctx: Context?, intent: Intent?) {
                            if (resultCode != Activity.RESULT_OK && firstFailureCode == null) {
                                firstFailureCode = resultCode
                            }
                            if (completed.incrementAndGet() >= totalParts) {
                                runCatching { context.unregisterReceiver(this) }
                                if (cont.isActive) cont.resume(firstFailureCode ?: Activity.RESULT_OK)
                            }
                        }
                    }

                    ContextCompat.registerReceiver(
                        context,
                        receiver,
                        IntentFilter(action),
                        ContextCompat.RECEIVER_NOT_EXPORTED,
                    )
                    cont.invokeOnCancellation {
                        runCatching { context.unregisterReceiver(receiver) }
                    }

                    val sentIntents = ArrayList<PendingIntent>(totalParts)
                    for (i in 0 until totalParts) {
                        val intent = Intent(action).setPackage(context.packageName)
                        sentIntents.add(
                            PendingIntent.getBroadcast(
                                context,
                                (action.hashCode() + i),
                                intent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                            )
                        )
                    }

                    if (totalParts == 1) {
                        smsManager.sendTextMessage(request.recipient, null, request.body, sentIntents[0], null)
                    } else {
                        smsManager.sendMultipartTextMessage(request.recipient, null, parts, sentIntents, null)
                    }
                }
            }

            if (resultCode == null) {
                return ToolExecutionResult.Failure(
                    errorCode = "SEND_TIMEOUT",
                    errorMessage = "Timed out waiting for carrier confirmation after 15 seconds.",
                    activityDetail = "SMS carrier ack timed out",
                )
            }
            if (resultCode != Activity.RESULT_OK) {
                val reason = when (resultCode) {
                    SmsManager.RESULT_ERROR_NO_SERVICE -> "No cellular service"
                    SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio/airplane mode is off"
                    SmsManager.RESULT_ERROR_NULL_PDU -> "Null PDU error"
                    SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Carrier generic failure"
                    else -> "Carrier error code $resultCode"
                }
                return ToolExecutionResult.Failure(
                    errorCode = "SMS_SEND_FAILED",
                    errorMessage = "SMS failed to send: $reason",
                    activityDetail = "SMS failed: $reason",
                )
            }

            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "status" to "sent",
                    "recipient" to request.recipient,
                    "parts" to totalParts,
                    "sim" to (resolvedSim?.label ?: "Default SIM"),
                    "subscriptionId" to (resolvedSim?.subscriptionId ?: request.subscriptionId),
                    "sentAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "SMS sent via ${resolvedSim?.label ?: "Default SIM"} ($totalParts part${if (totalParts > 1) "s" else ""})",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "SMS send permission denied by OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied SMS send",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "SMS_SEND_FAILED",
                errorMessage = "Failed to send SMS: ${e.message}",
                activityDetail = "SMS send exception",
            )
        }
    }

    private fun smsDirection(type: Int): String = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> "incoming"
        Telephony.Sms.MESSAGE_TYPE_SENT -> "outgoing"
        Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
        Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
        else -> "other"
    }
}
