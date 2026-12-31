package com.example.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat

data class ParsedMakeCallRequest(
    val number: String,
    val simSlot: Int?,
)

/**
 * Phase 5 Call Log & Phone Call executor (no call recording / no RECORD_AUDIO).
 * - list_call_log: paginated real CallLog history with ISO 8601 timestamps.
 * - make_call: approval-gated TelecomManager / ACTION_CALL launcher with optional dual-SIM slot.
 */
object CallToolExecutor {

    private const val MAX_SCAN_ROWS = 1000
    private val phoneRegex = Regex("^[+]?[0-9()\\s\\-.#*]{2,32}$")

    fun hasReadCallLog(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCallPhone(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

    fun listCallLog(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadCallLog(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_CALL_LOG permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_CALL_LOG missing",
            )
        }

        val typeFilter = (args["callType"] as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val addressFilter = (args["address"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val entries = mutableListOf<Map<String, Any?>>()
            var scanned = 0
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION,
                CallLog.Calls.IS_READ,
                CallLog.Calls.NEW,
            )

            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && scanned < MAX_SCAN_ROWS) {
                    scanned++
                    val number = cursor.getString(1).orEmpty()
                    val typeLabel = callTypeLabel(cursor.getInt(3))
                    if (typeFilter != null && typeLabel != typeFilter) continue
                    if (addressFilter != null && !number.contains(addressFilter, ignoreCase = true)) continue

                    entries.add(
                        linkedMapOf(
                            "callId" to cursor.getLong(0),
                            "number" to number,
                            "cachedName" to cursor.getString(2),
                            "callType" to typeLabel,
                            "timestampIso" to IsoTime.formatMillisUtc(cursor.getLong(4)),
                            "durationSeconds" to cursor.getLong(5),
                            "read" to (cursor.getInt(6) == 1),
                            "isNew" to (cursor.getInt(7) == 1),
                        )
                    )
                }
            }

            val total = entries.size
            val page = entries.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "calls" to page,
                    "callRecordingSupported" to false,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Returned ${page.size} of $total call log entries",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Call log permission denied by OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied call log read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CALL_LOG_ERROR",
                errorMessage = "Failed to read call log: ${e.message}",
                activityDetail = "Call log read failed",
            )
        }
    }

    fun parseMakeCallRequest(args: Map<String, Any?>): Result<ParsedMakeCallRequest> {
        val number = (args["number"] as? String)?.trim().orEmpty()
        if (!phoneRegex.matches(number)) {
            return Result.failure(IllegalArgumentException("Phone number must be valid (2-32 digits/symbols)."))
        }
        val simSlot = (args["simSlot"] as? Number)?.toInt()?.takeIf { it in 0..3 }
        return Result.success(ParsedMakeCallRequest(number = number, simSlot = simSlot))
    }

    fun lookupDisplayName(context: Context, number: String): String? {
        if (!ContactsToolExecutor.hasReadPermission(context)) return null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number),
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun resolvePhoneAccountHandle(context: Context, simSlot: Int?): PhoneAccountHandle? {
        if (simSlot == null) return null
        if (!SmsToolExecutor.hasPhoneState(context)) return null
        return try {
            val telecom = context.getSystemService(TelecomManager::class.java) ?: return null
            val handles = telecom.callCapablePhoneAccounts
            if (simSlot in handles.indices) handles[simSlot] else null
        } catch (_: Exception) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun placeCall(
        context: Context,
        request: ParsedMakeCallRequest,
        handle: PhoneAccountHandle?,
    ): ToolExecutionResult {
        if (!hasCallPhone(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "CALL_PHONE permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: CALL_PHONE missing",
            )
        }

        val telUri = Uri.fromParts("tel", request.number, null)
        return try {
            val telecom = context.getSystemService(TelecomManager::class.java)
            if (telecom != null) {
                val extras = Bundle().apply {
                    if (handle != null) {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    }
                }
                telecom.placeCall(telUri, extras)
            } else {
                val intent = Intent(Intent.ACTION_CALL, telUri).apply {
                    if (handle != null) {
                        putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }

            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "status" to "call_placed",
                    "number" to request.number,
                    "simSlot" to request.simSlot,
                    "callRecordingSupported" to false,
                    "placedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Placed call to ${request.number}",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Call permission denied by OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied call placement",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CALL_FAILED",
                errorMessage = "Failed to place call: ${e.message}",
                activityDetail = "Call placement failed",
            )
        }
    }

    private fun callTypeLabel(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "incoming"
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        else -> "other"
    }
}
