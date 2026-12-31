package com.example.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactsToolExecutor {

    fun hasReadPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    fun searchContacts(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadPermission(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_CONTACTS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_CONTACTS missing",
            )
        }

        val query = (args["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > 100) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "Query must be between 1 and 100 characters.",
                activityDetail = "Invalid search query",
            )
        }

        val limit = ((args["limit"] as? Number)?.toInt() ?: 20).coerceIn(1, 50)
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, 1000)

        return try {
            val resolver = context.contentResolver
            val qLower = query.lowercase()
            val qDigits = query.filter { it.isDigit() }
            val matchedIds = linkedSetOf<String>()

            // 1. Match display names
            resolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ?",
                arrayOf("%$query%"),
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
                while (cursor.moveToNext()) {
                    matchedIds.add(cursor.getString(idCol))
                }
            }

            // 2. Match phone numbers
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val numCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val number = cursor.getString(numCol).orEmpty()
                    val numDigits = number.filter { it.isDigit() }
                    val matchesRaw = number.lowercase().contains(qLower)
                    val matchesDigits = qDigits.length >= 3 && numDigits.contains(qDigits)
                    if (matchesRaw || matchesDigits) {
                        matchedIds.add(cursor.getString(idCol))
                    }
                }
            }

            // 3. Match email addresses
            resolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Email.CONTACT_ID),
                "${ContactsContract.CommonDataKinds.Email.ADDRESS} LIKE ?",
                arrayOf("%$query%"),
                null,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
                while (cursor.moveToNext()) {
                    matchedIds.add(cursor.getString(idCol))
                }
            }

            val summaries = matchedIds.mapNotNull { id -> loadContactSummary(context, id) }
                .sortedBy { (it["displayName"] as? String)?.lowercase().orEmpty() }

            val total = summaries.size
            val page = summaries.drop(offset).take(limit)
            val data = linkedMapOf<String, Any?>(
                "query" to query,
                "totalMatched" to total,
                "offset" to offset,
                "limit" to limit,
                "hasMore" to (offset + page.size < total),
                "contacts" to page,
                "queriedAtIso" to IsoTime.nowUtc(),
            )
            ToolExecutionResult.Success(
                data = data,
                activityDetail = "Returned ${page.size} of $total contacts",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Contacts permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied contacts read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CONTACTS_ERROR",
                errorMessage = "Failed to search contacts: ${e.message}",
                activityDetail = "Contact search failed",
            )
        }
    }

    fun getContact(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasReadPermission(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "READ_CONTACTS permission is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: READ_CONTACTS missing",
            )
        }

        val contactId = (args["contactId"] as? String)?.trim().orEmpty()
        if (!contactId.matches(Regex("^[a-zA-Z0-9_-]{1,64}$"))) {
            return ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "contactId is invalid.",
                activityDetail = "Invalid contactId",
            )
        }

        return try {
            val resolver = context.contentResolver
            var displayName: String? = null
            var starred = false
            var lastUpdatedMs: Long? = null

            resolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                    ContactsContract.Contacts.STARRED,
                    ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
                ),
                "${ContactsContract.Contacts._ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    displayName = cursor.getString(0)
                    starred = cursor.getInt(1) == 1
                    if (!cursor.isNull(2)) {
                        lastUpdatedMs = cursor.getLong(2)
                    }
                }
            }

            if (displayName == null) {
                return ToolExecutionResult.Failure(
                    errorCode = "NOT_FOUND",
                    errorMessage = "Contact ID '$contactId' was not found on this phone.",
                    activityDetail = "Contact not found",
                )
            }

            val phones = mutableListOf<Map<String, Any?>>()
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.LABEL,
                ),
                "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val number = cursor.getString(0) ?: continue
                    val type = cursor.getInt(1)
                    val customLabel = cursor.getString(2)
                    val label = ContactsContract.CommonDataKinds.Phone
                        .getTypeLabel(context.resources, type, customLabel)
                        .toString()
                    phones.add(mapOf("number" to number, "label" to label))
                }
            }

            val emails = mutableListOf<Map<String, Any?>>()
            resolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.ADDRESS,
                    ContactsContract.CommonDataKinds.Email.TYPE,
                    ContactsContract.CommonDataKinds.Email.LABEL,
                ),
                "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
                arrayOf(contactId),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val address = cursor.getString(0) ?: continue
                    val type = cursor.getInt(1)
                    val customLabel = cursor.getString(2)
                    val label = ContactsContract.CommonDataKinds.Email
                        .getTypeLabel(context.resources, type, customLabel)
                        .toString()
                    emails.add(mapOf("address" to address, "label" to label))
                }
            }

            var organization: String? = null
            var jobTitle: String? = null
            var note: String? = null
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.Data.DATA1,
                    ContactsContract.Data.DATA4,
                ),
                "${ContactsContract.Data.CONTACT_ID} = ? AND (${ContactsContract.Data.MIMETYPE} = ? OR ${ContactsContract.Data.MIMETYPE} = ?)",
                arrayOf(
                    contactId,
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                    ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
                ),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val mime = cursor.getString(0)
                    when (mime) {
                        ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                            organization = organization ?: cursor.getString(1)
                            jobTitle = jobTitle ?: cursor.getString(2)
                        }
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE -> {
                            note = note ?: cursor.getString(1)?.take(500)
                        }
                    }
                }
            }

            val data = linkedMapOf<String, Any?>(
                "contactId" to contactId,
                "displayName" to displayName,
                "starred" to starred,
                "phoneNumbers" to phones,
                "emails" to emails,
                "organization" to organization,
                "jobTitle" to jobTitle,
                "note" to note,
                "lastUpdatedIso" to lastUpdatedMs?.let { IsoTime.formatMillisUtc(it) },
                "queriedAtIso" to IsoTime.nowUtc(),
            )
            ToolExecutionResult.Success(
                data = data,
                activityDetail = "Fetched contact details (${phones.size} phones, ${emails.size} emails)",
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Contacts permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied contacts read",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "CONTACTS_ERROR",
                errorMessage = "Failed to load contact: ${e.message}",
                activityDetail = "Contact lookup failed",
            )
        }
    }

    private fun loadContactSummary(context: Context, contactId: String): Map<String, Any?>? {
        val resolver = context.contentResolver
        var displayName: String? = null
        var starred = false
        var lastUpdatedMs: Long? = null

        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                ContactsContract.Contacts.STARRED,
                ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
            ),
            "${ContactsContract.Contacts._ID} = ?",
            arrayOf(contactId),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                displayName = cursor.getString(0)
                starred = cursor.getInt(1) == 1
                if (!cursor.isNull(2)) {
                    lastUpdatedMs = cursor.getLong(2)
                }
            }
        }
        if (displayName == null) return null

        var primaryPhone: String? = null
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(contactId),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) primaryPhone = cursor.getString(0)
        }

        var primaryEmail: String? = null
        resolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) primaryEmail = cursor.getString(0)
        }

        return linkedMapOf(
            "contactId" to contactId,
            "displayName" to displayName,
            "primaryPhone" to primaryPhone,
            "primaryEmail" to primaryEmail,
            "starred" to starred,
            "lastUpdatedIso" to lastUpdatedMs?.let { IsoTime.formatMillisUtc(it) },
        )
    }
}
