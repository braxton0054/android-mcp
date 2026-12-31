package com.example.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.util.TimeZone

data class ParsedCalendarEventRequest(
    val title: String,
    val startIso: String,
    val endIso: String,
    val startMs: Long,
    val endMs: Long,
    val description: String?,
    val location: String?,
    val allDay: Boolean,
    val requestedCalendarId: Long?,
)

object CalendarToolExecutor {

    fun hasReadPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun hasWritePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun parseCreateEventRequest(args: Map<String, Any?>): Result<ParsedCalendarEventRequest> {
        val title = (args["title"] as? String)?.trim().orEmpty()
        if (title.isEmpty() || title.length > 140) {
            return Result.failure(IllegalArgumentException("Event title must be 1 to 140 characters."))
        }
        val startIso = (args["startIso"] as? String)?.trim().orEmpty()
        val endIso = (args["endIso"] as? String)?.trim().orEmpty()
        val startMs = IsoTime.parseIsoToMillis(startIso)
            ?: return Result.failure(IllegalArgumentException("Invalid startIso timestamp: '$startIso'."))
        val endMs = IsoTime.parseIsoToMillis(endIso)
            ?: return Result.failure(IllegalArgumentException("Invalid endIso timestamp: '$endIso'."))
        if (endMs <= startMs) {
            return Result.failure(IllegalArgumentException("endIso must be later than startIso."))
        }
        val description = (args["description"] as? String)?.trim()?.take(500)?.ifEmpty { null }
        val location = (args["location"] as? String)?.trim()?.take(200)?.ifEmpty { null }
        val allDay = (args["allDay"] as? Boolean) ?: false
        val calendarId = (args["calendarId"] as? Number)?.toLong()?.takeIf { it > 0L }

        return Result.success(
            ParsedCalendarEventRequest(
                title = title,
                startIso = IsoTime.formatMillisUtc(startMs),
                endIso = IsoTime.formatMillisUtc(endMs),
                startMs = startMs,
                endMs = endMs,
                description = description,
                location = location,
                allDay = allDay,
                requestedCalendarId = calendarId,
            )
        )
    }

    fun listEvents(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadPermission(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_CALENDAR permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_CALENDAR missing",
            )
        }

        val nowMs = System.currentTimeMillis()
        val startRaw = args["startIso"] as? String
        val endRaw = args["endIso"] as? String
        val startMs = if (!startRaw.isNullOrBlank()) {
            IsoTime.parseIsoToMillis(startRaw) ?: return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Invalid startIso timestamp.",
                activityDetail = "Invalid startIso",
            )
        } else {
            nowMs
        }
        val endMs = if (!endRaw.isNullOrBlank()) {
            IsoTime.parseIsoToMillis(endRaw) ?: return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Invalid endIso timestamp.",
                activityDetail = "Invalid endIso",
            )
        } else {
            nowMs + 7L * 86_400_000L
        }
        if (endMs <= startMs) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_TIME_RANGE",
                errorMessage = "endIso must be later than startIso.",
                activityDetail = "Invalid calendar range",
            )
        }

        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(builder, startMs)
            ContentUris.appendId(builder, endMs)

            val projection = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.DESCRIPTION,
                CalendarContract.Instances.ORGANIZER,
            )

            val allEvents = mutableListOf<Map<String, Any?>>()
            context.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    allEvents.add(
                        linkedMapOf(
                            "eventId" to cursor.getLong(0),
                            "calendarId" to cursor.getLong(1),
                            "calendarName" to cursor.getString(2),
                            "title" to (cursor.getString(3) ?: "(Untitled)"),
                            "startIso" to IsoTime.formatMillisUtc(cursor.getLong(4)),
                            "endIso" to IsoTime.formatMillisUtc(cursor.getLong(5)),
                            "allDay" to (cursor.getInt(6) == 1),
                            "location" to cursor.getString(7),
                            "description" to cursor.getString(8)?.take(400),
                            "organizer" to cursor.getString(9),
                        )
                    )
                }
            }

            val total = allEvents.size
            val page = allEvents.drop(offset).take(limit)
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "windowStartIso" to IsoTime.formatMillisUtc(startMs),
                    "windowEndIso" to IsoTime.formatMillisUtc(endMs),
                    "totalMatched" to total,
                    "offset" to offset,
                    "limit" to limit,
                    "hasMore" to (offset + page.size < total),
                    "events" to page,
                    "queriedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Returned ${page.size} of $total calendar events",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Calendar permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied calendar read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CALENDAR_ERROR",
                errorMessage = "Failed to list calendar events: ${e.message}",
                activityDetail = "Calendar query failed",
            )
        }
    }

    fun resolveWritableCalendar(context: Context, requestedCalendarId: Long?): Pair<Long, String>? {
        if (!hasReadPermission(context)) return null
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val selection = "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val selectionArgs = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())

        val candidates = mutableListOf<Triple<Long, String, Boolean>>()
        context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: "Calendar #$id"
                val primary = cursor.getInt(2) == 1
                candidates.add(Triple(id, name, primary))
            }
        }
        if (candidates.isEmpty()) return null
        val match = if (requestedCalendarId != null) {
            candidates.firstOrNull { it.first == requestedCalendarId }
        } else {
            candidates.firstOrNull { it.third } ?: candidates.first()
        }
        return match?.let { it.first to it.second }
    }

    fun insertEvent(
        context: Context,
        request: ParsedCalendarEventRequest,
        calendarId: Long,
        calendarName: String,
    ): ToolExecutionResult {
        if (!hasWritePermission(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_CALENDAR and WRITE_CALENDAR permissions are required.",
                outcome = "DENIED",
                activityDetail = "Blocked: calendar write permission missing",
            )
        }

        return try {
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, request.title)
                put(CalendarContract.Events.DTSTART, request.startMs)
                put(CalendarContract.Events.DTEND, request.endMs)
                put(CalendarContract.Events.EVENT_TIMEZONE, if (request.allDay) "UTC" else TimeZone.getDefault().id)
                put(CalendarContract.Events.ALL_DAY, if (request.allDay) 1 else 0)
                if (!request.description.isNullOrBlank()) {
                    put(CalendarContract.Events.DESCRIPTION, request.description)
                }
                if (!request.location.isNullOrBlank()) {
                    put(CalendarContract.Events.EVENT_LOCATION, request.location)
                }
            }
            val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                ?: return ToolExecutionResult.Failure(
                    errorCode = "CALENDAR_INSERT_FAILED",
                    errorMessage = "Android Calendar provider did not return an event URI.",
                    activityDetail = "Calendar insert returned null",
                )
            val eventId = uri.lastPathSegment?.toLongOrNull()
            ToolExecutionResult.Success(
                data = linkedMapOf(
                    "eventId" to eventId,
                    "calendarId" to calendarId,
                    "calendarName" to calendarName,
                    "title" to request.title,
                    "startIso" to request.startIso,
                    "endIso" to request.endIso,
                    "allDay" to request.allDay,
                    "location" to request.location,
                    "createdAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = "Created calendar event #$eventId",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Calendar write permission denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied calendar write",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CALENDAR_ERROR",
                errorMessage = "Failed to insert calendar event: ${e.message}",
                activityDetail = "Calendar insert failed",
            )
        }
    }
}
