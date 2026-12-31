package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

@Keep
@IgnoreExtraProperties
data class DeviceRegistration(
    @DocumentId val id: String = "",
    val userId: String = "",
    val deviceModel: String = "",
    val manufacturer: String = "",
    val androidVersion: String = "",
    val sdkInt: Long = 0L,
    val fcmToken: String? = null,
    val accessEnabled: Boolean = false,
    val workerUrl: String? = null,
    val toolSwitches: Map<String, Boolean> = emptyMap(),
    @ServerTimestamp val lastSeenAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ApiKeyRecord(
    @DocumentId val id: String = "",
    val userId: String = "",
    val name: String = "",
    val keyPrefix: String = "",
    val keyHash: String = "",
    val allowedTools: List<String> = emptyList(),
    val revoked: Boolean = false,
    val expiresAt: Timestamp? = null,
    val lastUsedAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class McpCommand(
    @DocumentId val id: String = "",
    val userId: String = "",
    val deviceId: String = "",
    val keyId: String = "",
    val keyName: String = "",
    val tool: String = "",
    val args: Map<String, Any?> = emptyMap(),
    val status: String = "PENDING",
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val claimedAt: Timestamp? = null,
    val expiresAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ActivityLogEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val keyName: String = "",
    val tool: String = "",
    val outcome: String = "SUCCESS",
    val detail: String = "",
    val isoTimestamp: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
)

data class CreatedKeyResult(
    val keyId: String,
    val name: String,
    val keyPrefix: String,
    val rawApiKey: String,
    val allowedTools: List<String>,
    val expiresAtIso: String,
)

data class StopEverythingSummary(
    val keysRevoked: Int,
    val commandsCancelled: Int,
)

enum class ToolCategory(val title: String, val subtitle: String) {
    DEVICE("Device", "Status, location, and notifications"),
    CONTACTS_CALENDAR("Contacts & Calendar", "People and schedule"),
    MESSAGES_CALLS("Messages & Calls", "SMS and phone calls"),
    FILES("Files", "Scoped strictly to folders you pick"),
    CAMERA("Camera", "Camera info and photos"),
}

data class ToolDescriptor(
    val name: String,
    val displayName: String,
    val description: String,
    val category: ToolCategory,
    val requiresNotificationListener: Boolean = false,
    val requiredPermissions: List<String> = emptyList(),
    val permissionTitleRes: Int? = null,
    val permissionRationaleRes: Int? = null,
) {
    // Convenience alias kept for concise callers
    val title: String get() = displayName
}

object ToolCatalog {
    const val DEVICE_STATUS = "device_status"
    const val SEARCH_CONTACTS = "search_contacts"
    const val GET_CONTACT = "get_contact"
    const val LIST_CALENDAR_EVENTS = "list_calendar_events"
    const val CREATE_CALENDAR_EVENT = "create_calendar_event"
    const val GET_LOCATION = "get_location"
    const val COMPOSE_SMS = "compose_sms"
    const val LIST_APP_NOTIFICATIONS = "list_app_notifications"
    const val LIST_SMS_THREADS = "list_sms_threads"
    const val READ_SMS = "read_sms"
    const val SEARCH_SMS = "search_sms"
    const val SEND_SMS = "send_sms"
    const val LIST_NOTIFICATIONS = "list_notifications"
    const val SEARCH_NOTIFICATIONS = "search_notifications"
    const val LIST_CALL_LOG = "list_call_log"
    const val MAKE_CALL = "make_call"
    const val LIST_FILES = "list_files"
    const val SEARCH_FILES = "search_files"
    const val READ_FILE_CHUNK = "read_file_chunk"
    const val WRITE_FILE_CHUNK = "write_file_chunk"
    const val DELETE_FILE = "delete_file"
    const val LIST_CAMERAS = "list_cameras"
    const val TAKE_PHOTO = "take_photo"

    val allTools: List<ToolDescriptor> = listOf(
        // Device
        ToolDescriptor(
            name = DEVICE_STATUS,
            displayName = "Device Status",
            description = "Battery, charging state, network, storage, and model info.",
            category = ToolCategory.DEVICE,
        ),
        ToolDescriptor(
            name = GET_LOCATION,
            displayName = "Location",
            description = "Current coordinates with accuracy and timestamp.",
            category = ToolCategory.DEVICE,
            requiredPermissions = listOf(
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            permissionTitleRes = com.example.R.string.permission_location_title,
            permissionRationaleRes = com.example.R.string.permission_location_rationale,
        ),
        ToolDescriptor(
            name = LIST_APP_NOTIFICATIONS,
            displayName = "App Notifications",
            description = "Read Phone MCP's own active notifications.",
            category = ToolCategory.DEVICE,
        ),
        ToolDescriptor(
            name = LIST_NOTIFICATIONS,
            displayName = "Read Notifications",
            description = "List notifications from apps in your allow list.",
            category = ToolCategory.DEVICE,
            requiresNotificationListener = true,
            permissionTitleRes = com.example.R.string.permission_notif_listener_title,
            permissionRationaleRes = com.example.R.string.permission_notif_listener_rationale,
        ),
        ToolDescriptor(
            name = SEARCH_NOTIFICATIONS,
            displayName = "Search Notifications",
            description = "Search notifications from allow-listed apps. OTPs and PINs are hidden.",
            category = ToolCategory.DEVICE,
            requiresNotificationListener = true,
            permissionTitleRes = com.example.R.string.permission_notif_listener_title,
            permissionRationaleRes = com.example.R.string.permission_notif_listener_rationale,
        ),

        // Contacts & Calendar
        ToolDescriptor(
            name = SEARCH_CONTACTS,
            displayName = "Search Contacts",
            description = "Find contacts by name, phone number, or email.",
            category = ToolCategory.CONTACTS_CALENDAR,
            requiredPermissions = listOf(android.Manifest.permission.READ_CONTACTS),
            permissionTitleRes = com.example.R.string.permission_contacts_title,
            permissionRationaleRes = com.example.R.string.permission_contacts_rationale,
        ),
        ToolDescriptor(
            name = GET_CONTACT,
            displayName = "Contact Details",
            description = "Read phone numbers, emails, company, and notes for a contact.",
            category = ToolCategory.CONTACTS_CALENDAR,
            requiredPermissions = listOf(android.Manifest.permission.READ_CONTACTS),
            permissionTitleRes = com.example.R.string.permission_contacts_title,
            permissionRationaleRes = com.example.R.string.permission_contacts_rationale,
        ),
        ToolDescriptor(
            name = LIST_CALENDAR_EVENTS,
            displayName = "List Events",
            description = "View upcoming or past calendar events in a date range.",
            category = ToolCategory.CONTACTS_CALENDAR,
            requiredPermissions = listOf(android.Manifest.permission.READ_CALENDAR),
            permissionTitleRes = com.example.R.string.permission_calendar_read_title,
            permissionRationaleRes = com.example.R.string.permission_calendar_read_rationale,
        ),
        ToolDescriptor(
            name = CREATE_CALENDAR_EVENT,
            displayName = "Create Event",
            description = "Add a new event directly to your calendar.",
            category = ToolCategory.CONTACTS_CALENDAR,
            requiredPermissions = listOf(
                android.Manifest.permission.READ_CALENDAR,
                android.Manifest.permission.WRITE_CALENDAR,
            ),
            permissionTitleRes = com.example.R.string.permission_calendar_write_title,
            permissionRationaleRes = com.example.R.string.permission_calendar_write_rationale,
        ),

        // Messages & Calls
        ToolDescriptor(
            name = LIST_SMS_THREADS,
            displayName = "SMS Threads",
            description = "List text conversations. OTPs and banking codes are hidden.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(android.Manifest.permission.READ_SMS),
            permissionTitleRes = com.example.R.string.permission_sms_read_title,
            permissionRationaleRes = com.example.R.string.permission_sms_read_rationale,
        ),
        ToolDescriptor(
            name = READ_SMS,
            displayName = "Read SMS",
            description = "Read messages in a thread or from a phone number.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(android.Manifest.permission.READ_SMS),
            permissionTitleRes = com.example.R.string.permission_sms_read_title,
            permissionRationaleRes = com.example.R.string.permission_sms_read_rationale,
        ),
        ToolDescriptor(
            name = SEARCH_SMS,
            displayName = "Search SMS",
            description = "Search text messages by keyword. Verification codes are filtered out.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(android.Manifest.permission.READ_SMS),
            permissionTitleRes = com.example.R.string.permission_sms_read_title,
            permissionRationaleRes = com.example.R.string.permission_sms_read_rationale,
        ),
        ToolDescriptor(
            name = SEND_SMS,
            displayName = "Send SMS",
            description = "Send a text message directly with optional SIM selection.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(
                android.Manifest.permission.SEND_SMS,
                android.Manifest.permission.READ_PHONE_STATE,
            ),
            permissionTitleRes = com.example.R.string.permission_sms_send_title,
            permissionRationaleRes = com.example.R.string.permission_sms_send_rationale,
        ),
        ToolDescriptor(
            name = COMPOSE_SMS,
            displayName = "Draft SMS",
            description = "Open Messages pre-filled with a recipient and message draft.",
            category = ToolCategory.MESSAGES_CALLS,
        ),
        ToolDescriptor(
            name = LIST_CALL_LOG,
            displayName = "Call History",
            description = "List recent calls with time, duration, and direction.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(android.Manifest.permission.READ_CALL_LOG),
            permissionTitleRes = com.example.R.string.permission_call_log_title,
            permissionRationaleRes = com.example.R.string.permission_call_log_rationale,
        ),
        ToolDescriptor(
            name = MAKE_CALL,
            displayName = "Make Call",
            description = "Place a phone call directly with optional SIM selection.",
            category = ToolCategory.MESSAGES_CALLS,
            requiredPermissions = listOf(android.Manifest.permission.CALL_PHONE),
            permissionTitleRes = com.example.R.string.permission_call_phone_title,
            permissionRationaleRes = com.example.R.string.permission_call_phone_rationale,
        ),

        // Files
        ToolDescriptor(
            name = LIST_FILES,
            displayName = "List Files",
            description = "Browse files and subfolders inside folders you picked.",
            category = ToolCategory.FILES,
        ),
        ToolDescriptor(
            name = SEARCH_FILES,
            displayName = "Search Files",
            description = "Find files by name inside your picked folders.",
            category = ToolCategory.FILES,
        ),
        ToolDescriptor(
            name = READ_FILE_CHUNK,
            displayName = "Read File",
            description = "Read files in chunks up to 256 KB from picked folders.",
            category = ToolCategory.FILES,
        ),
        ToolDescriptor(
            name = WRITE_FILE_CHUNK,
            displayName = "Write File",
            description = "Save or overwrite files inside your picked folders.",
            category = ToolCategory.FILES,
        ),
        ToolDescriptor(
            name = DELETE_FILE,
            displayName = "Delete File",
            description = "Delete a file from one of your picked folders.",
            category = ToolCategory.FILES,
        ),

        // Camera
        ToolDescriptor(
            name = LIST_CAMERAS,
            displayName = "List Cameras",
            description = "View available lenses, flash support, and max resolution.",
            category = ToolCategory.CAMERA,
        ),
        ToolDescriptor(
            name = TAKE_PHOTO,
            displayName = "Take Photo",
            description = "Capture a JPEG photo from the front or back camera.",
            category = ToolCategory.CAMERA,
            requiredPermissions = listOf(android.Manifest.permission.CAMERA),
            permissionTitleRes = com.example.R.string.permission_camera_title,
            permissionRationaleRes = com.example.R.string.permission_camera_rationale,
        ),
    )

    fun byCategory(category: ToolCategory): List<ToolDescriptor> =
        allTools.filter { it.category == category }

    fun byName(name: String): ToolDescriptor? = allTools.firstOrNull { it.name == name }

    fun defaultSwitches(): Map<String, Boolean> = allTools.associate { it.name to false }
}

object IsoTime {
    fun nowUtc(): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return sdf.format(java.util.Date())
    }

    fun formatMillisUtc(millis: Long): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return sdf.format(java.util.Date(millis))
    }

    fun formatTimestampUtc(ts: Timestamp?): String {
        if (ts == null) return "—"
        return formatMillisUtc(ts.toDate().time)
    }

    fun parseIsoToMillis(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            return try {
                java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
            } catch (_: Exception) {
                try {
                    java.time.Instant.parse(s).toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
        }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd",
        )
        for (pattern in patterns) {
            try {
                val sdf = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.isLenient = false
                val date = sdf.parse(s)
                if (date != null) return date.time
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return null
    }
}
