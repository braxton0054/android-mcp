package com.example.data

import android.content.Context
import android.os.Build
import com.example.R
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.Date

class McpRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("Sign in with Google before accessing Firestore.")
    }

    private fun deviceDoc(uid: String, deviceId: String) =
        db.collection("users").document(uid).collection("devices").document(deviceId)

    private fun keysCollection(uid: String) =
        db.collection("users").document(uid).collection("apiKeys")

    private fun commandsCollection(uid: String) =
        db.collection("users").document(uid).collection("commands")

    private fun resultsCollection(uid: String) =
        db.collection("users").document(uid).collection("commandResults")

    private fun logsCollection(uid: String) =
        db.collection("users").document(uid).collection("activityLogs")

    fun observeDevice(userId: String, deviceId: String): Flow<DeviceRegistration?> = flow {
        val path = "users/$userId/devices/$deviceId"
        emitAll(
            deviceDoc(userId, deviceId)
                .snapshots()
                .map { snap ->
                    if (snap.exists()) {
                        snap.toObject(DeviceRegistration::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    } else {
                        null
                    }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == userId) {
                        handleFirestoreError(fsErr ?: error, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    fun observeApiKeys(userId: String): Flow<List<ApiKeyRecord>> = flow {
        val path = "users/$userId/apiKeys"
        emitAll(
            keysCollection(userId)
                .snapshots()
                .map { snap ->
                    snap.toObjects(ApiKeyRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .sortedByDescending { it.createdAt ?: Timestamp(0, 0) }
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == userId) {
                        handleFirestoreError(fsErr ?: error, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeActivityLogs(userId: String): Flow<List<ActivityLogEntry>> = flow {
        val path = "users/$userId/activityLogs"
        emitAll(
            logsCollection(userId)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(100)
                .snapshots()
                .map { snap ->
                    snap.toObjects(ActivityLogEntry::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == userId) {
                        handleFirestoreError(fsErr ?: error, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observePendingCommands(userId: String): Flow<List<McpCommand>> = flow {
        val path = "users/$userId/commands"
        emitAll(
            commandsCollection(userId)
                .whereEqualTo("status", "PENDING")
                .snapshots()
                .map { snap ->
                    snap.toObjects(McpCommand::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsErr = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsErr == null && error is CancellationException) throw error
                    if (auth.currentUser?.uid == userId) {
                        handleFirestoreError(fsErr ?: error, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun ensureDeviceRegistered(
        deviceId: String,
        cachedWorkerUrl: String = "",
        fcmToken: String? = null,
    ): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            val existing = ref.get().await()
            if (!existing.exists()) {
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("deviceModel", Build.MODEL.take(120).ifBlank { "Android" })
                    put("manufacturer", Build.MANUFACTURER.take(80).ifBlank { "Unknown" })
                    put("androidVersion", Build.VERSION.RELEASE.take(40).ifBlank { "Unknown" })
                    put("sdkInt", Build.VERSION.SDK_INT.toLong())
                    put("accessEnabled", true)
                    put("toolSwitches", ToolCatalog.defaultSwitches())
                    if (cachedWorkerUrl.isNotBlank()) put("workerUrl", cachedWorkerUrl.take(300))
                    if (!fcmToken.isNullOrBlank()) put("fcmToken", fcmToken.take(512))
                    put("lastSeenAt", FieldValue.serverTimestamp())
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                ref.set(payload).await()
            } else {
                val updates = mutableMapOf<String, Any>(
                    "deviceModel" to Build.MODEL.take(120).ifBlank { "Android" },
                    "manufacturer" to Build.MANUFACTURER.take(80).ifBlank { "Unknown" },
                    "androidVersion" to Build.VERSION.RELEASE.take(40).ifBlank { "Unknown" },
                    "sdkInt" to Build.VERSION.SDK_INT.toLong(),
                    "lastSeenAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
                if (!fcmToken.isNullOrBlank()) {
                    updates["fcmToken"] = fcmToken.take(512)
                }
                if (existing.getString("workerUrl").isNullOrBlank() && cachedWorkerUrl.isNotBlank()) {
                    updates["workerUrl"] = cachedWorkerUrl.take(300)
                }
                ref.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun updateAccessEnabled(deviceId: String, enabled: Boolean): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            ref.update(
                mapOf(
                    "accessEnabled" to enabled,
                    "lastSeenAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateToolSwitch(deviceId: String, toolName: String, enabled: Boolean): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            val snap = ref.get().await()
            val currentSwitches = (snap.get("toolSwitches") as? Map<*, *>)
                ?.entries
                ?.mapNotNull { (k, v) -> if (k is String && v is Boolean) k to v else null }
                ?.toMap()
                ?.toMutableMap()
                ?: ToolCatalog.defaultSwitches().toMutableMap()
            currentSwitches[toolName] = enabled
            ref.update(
                mapOf(
                    "toolSwitches" to currentSwitches,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateWorkerUrl(deviceId: String, url: String): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            val cleaned = url.trim().trimEnd('/')
            require(cleaned.isEmpty() || cleaned.startsWith("https://")) {
                "Server URL must start with https://"
            }
            require(cleaned.length <= 300) { "Server URL must be 300 characters or fewer." }
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            ref.update(
                mapOf(
                    "workerUrl" to cleaned,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateFcmToken(deviceId: String, token: String): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            if (token.isBlank()) return Result.success(Unit)
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            ref.update(
                mapOf(
                    "fcmToken" to token.take(512),
                    "lastSeenAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun touchLastSeen(deviceId: String): Result<Unit> {
        var path = "users/unauthenticated/devices/$deviceId"
        return try {
            val uid = requireUserId()
            val ref = deviceDoc(uid, deviceId)
            path = ref.path
            ref.update("lastSeenAt", FieldValue.serverTimestamp()).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun revokeKeyDirectly(keyId: String): Result<Unit> {
        var path = "users/unauthenticated/apiKeys/$keyId"
        return try {
            val uid = requireUserId()
            val ref = keysCollection(uid).document(keyId)
            path = ref.path
            ref.update(
                mapOf(
                    "revoked" to true,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun recordActivity(
        keyName: String,
        tool: String,
        outcome: String,
        detail: String,
    ): Result<Unit> {
        var path = "users/unauthenticated/activityLogs"
        return try {
            val uid = requireUserId()
            val ref = logsCollection(uid).document()
            path = ref.path
            val safeOutcome = if (outcome in listOf("SUCCESS", "DENIED", "ERROR", "EXPIRED", "CANCELLED")) outcome else "ERROR"
            ref.set(
                mapOf(
                    "userId" to uid,
                    "keyName" to keyName.take(60).ifBlank { "Unknown" },
                    "tool" to tool.take(64).ifBlank { "unknown" },
                    "outcome" to safeOutcome,
                    "detail" to detail.take(160).ifBlank { "Completed" },
                    "isoTimestamp" to IsoTime.nowUtc(),
                    "createdAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun clearActivityLogs(userId: String): Result<Unit> {
        val path = "users/$userId/activityLogs"
        return try {
            val uid = requireUserId()
            check(uid == userId)
            val snap = logsCollection(uid).limit(100).get().await()
            if (!snap.isEmpty) {
                val batch = db.batch()
                snap.documents.forEach { batch.delete(it.reference) }
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun claimAndProcessCommand(
        context: Context,
        deviceId: String,
        commandId: String,
    ): Result<Unit> {
        var path = "users/unauthenticated/commands/$commandId"
        return try {
            val uid = requireUserId()
            val cmdRef = commandsCollection(uid).document(commandId)
            path = cmdRef.path

            val claimed: McpCommand? = db.runTransaction { tx ->
                val snap = tx.get(cmdRef)
                if (!snap.exists()) return@runTransaction null
                val cmd = snap.toObject(McpCommand::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    ?: return@runTransaction null
                if (cmd.status != "PENDING") return@runTransaction null
                val expiresMs = cmd.expiresAt?.toDate()?.time ?: 0L
                if (expiresMs <= System.currentTimeMillis()) {
                    tx.update(
                        cmdRef,
                        mapOf(
                            "status" to "EXPIRED",
                            "errorCode" to "EXPIRED",
                            "errorMessage" to "Command expired before phone claimed it.",
                            "updatedAt" to FieldValue.serverTimestamp(),
                        )
                    )
                    return@runTransaction null
                }
                tx.update(
                    cmdRef,
                    mapOf(
                        "status" to "RUNNING",
                        "claimedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                cmd
            }.await()

            if (claimed == null) return Result.success(Unit)

            val devSnap = deviceDoc(uid, deviceId).get().await()
            val accessOn = devSnap.getBoolean("accessEnabled") == true
            val switches = devSnap.get("toolSwitches") as? Map<*, *>
            val toolEnabled = switches?.get(claimed.tool) == true

            val resultRef = resultsCollection(uid).document(commandId)
            val resultExpiry = Timestamp(Date(System.currentTimeMillis() + 600_000L))

            if (!accessOn) {
                writeCommandFailure(uid, cmdRef, resultRef, claimed, "ACCESS_OFF", "Remote access is paused on this phone.", resultExpiry)
                recordActivity(claimed.keyName, claimed.tool, "DENIED", "Blocked: access is paused")
                return Result.success(Unit)
            }
            if (!toolEnabled) {
                writeCommandFailure(uid, cmdRef, resultRef, claimed, "TOOL_DISABLED", "Tool '${claimed.tool}' is turned off on this phone.", resultExpiry)
                recordActivity(claimed.keyName, claimed.tool, "DENIED", "Blocked: tool switch is off")
                return Result.success(Unit)
            }

            when (claimed.tool) {
                ToolCatalog.DEVICE_STATUS -> {
                    val data = DeviceStatusCollector.collect(context)
                    writeCommandSuccess(uid, cmdRef, resultRef, claimed, data, "Returned device status")
                }

                ToolCatalog.SEARCH_CONTACTS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, ContactsToolExecutor.searchContacts(context, claimed.args))
                }

                ToolCatalog.GET_CONTACT -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, ContactsToolExecutor.getContact(context, claimed.args))
                }

                ToolCatalog.LIST_CALENDAR_EVENTS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, CalendarToolExecutor.listEvents(context, claimed.args))
                }

                ToolCatalog.CREATE_CALENDAR_EVENT -> {
                    handleCreateCalendarEvent(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.GET_LOCATION -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, LocationToolExecutor.getLocation(context, claimed.args))
                }

                ToolCatalog.COMPOSE_SMS -> {
                    handleComposeSms(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.LIST_APP_NOTIFICATIONS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, OwnNotificationsToolExecutor.listOwnNotifications(context, claimed.args))
                }

                ToolCatalog.LIST_SMS_THREADS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SmsToolExecutor.listSmsThreads(context, claimed.args))
                }

                ToolCatalog.READ_SMS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SmsToolExecutor.readSms(context, claimed.args))
                }

                ToolCatalog.SEARCH_SMS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SmsToolExecutor.searchSms(context, claimed.args))
                }

                ToolCatalog.SEND_SMS -> {
                    handleSendSms(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.LIST_NOTIFICATIONS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, NotificationListenerToolExecutor.listNotifications(context, claimed.args))
                }

                ToolCatalog.SEARCH_NOTIFICATIONS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, NotificationListenerToolExecutor.searchNotifications(context, claimed.args))
                }

                ToolCatalog.LIST_CALL_LOG -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, CallToolExecutor.listCallLog(context, claimed.args))
                }

                ToolCatalog.MAKE_CALL -> {
                    handleMakeCall(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.LIST_FILES -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.listFiles(context, claimed.args))
                }

                ToolCatalog.SEARCH_FILES -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.searchFiles(context, claimed.args))
                }

                ToolCatalog.READ_FILE_CHUNK -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.readFileChunk(context, claimed.args))
                }

                ToolCatalog.WRITE_FILE_CHUNK -> {
                    handleWriteFileChunk(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.DELETE_FILE -> {
                    handleDeleteFile(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                ToolCatalog.LIST_CAMERAS -> {
                    applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, CameraToolExecutor.listCameras(context))
                }

                ToolCatalog.TAKE_PHOTO -> {
                    handleTakePhoto(context, uid, cmdRef, resultRef, claimed, resultExpiry)
                }

                else -> {
                    writeCommandFailure(uid, cmdRef, resultRef, claimed, "UNKNOWN_TOOL", "Tool '${claimed.tool}' is not available.", resultExpiry)
                    recordActivity(claimed.keyName, claimed.tool, "DENIED", "Unsupported tool")
                }
            }

            sweepExpiredResults(uid)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private suspend fun handleTakePhoto(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        if (!CameraToolExecutor.hasCameraPermission(context)) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "PERMISSION_MISSING", "Camera permission is not granted.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "DENIED", "Camera permission missing")
            return
        }
        val parsed = CameraToolExecutor.parseTakePhotoRequest(claimed.args).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "INVALID_INPUT", err.message ?: "Invalid photo arguments.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Invalid photo request")
            return
        }
        val cameraInfo = CameraToolExecutor.resolveCamera(context, parsed.lens, parsed.maxDimension).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "CAMERA_NOT_FOUND", err.message ?: "Requested camera not found.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Camera unavailable")
            return
        }
        val outcome = CameraToolExecutor.capturePhotoDirect(context, parsed, cameraInfo)
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, outcome)
    }

    private suspend fun handleWriteFileChunk(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        when (val staged = SafFileToolExecutor.stageWriteChunk(context, claimed.args)) {
            is WriteStageResult.StagedChunk -> applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, staged.result)
            is WriteStageResult.Failed -> applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, staged.result)
            is WriteStageResult.ReadyToCommit -> applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.commitStagedFile(context, staged.prep))
            is WriteStageResult.NeedsOverwriteApproval -> applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.commitStagedFile(context, staged.prep))
        }
    }

    private suspend fun handleDeleteFile(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        val target = SafFileToolExecutor.inspectForDelete(context, claimed.args).getOrElse { err ->
            val raw = err.message ?: "Could not locate file to delete."
            val code = raw.substringBefore(":", "DELETE_TARGET_ERROR").trim()
                .takeIf { it.matches(Regex("^[A-Z0-9_]{3,40}$")) } ?: "DELETE_TARGET_ERROR"
            val cleanMsg = raw.substringAfter(":", raw).trim()
            writeCommandFailure(uid, cmdRef, resultRef, claimed, code, cleanMsg, resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", cleanMsg.take(120))
            return
        }
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SafFileToolExecutor.deleteFile(context, target))
    }

    private suspend fun handleMakeCall(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        if (!CallToolExecutor.hasCallPhone(context)) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "PERMISSION_MISSING", "Phone call permission is not granted.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "DENIED", "Call permission missing")
            return
        }
        val parsed = CallToolExecutor.parseMakeCallRequest(claimed.args).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "INVALID_INPUT", err.message ?: "Invalid phone number.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Invalid phone number")
            return
        }
        val handle = CallToolExecutor.resolvePhoneAccountHandle(context, parsed.simSlot)
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, CallToolExecutor.placeCall(context, parsed, handle))
    }

    private suspend fun handleSendSms(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        if (!SmsToolExecutor.hasSendSms(context)) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "PERMISSION_MISSING", "Send SMS permission is not granted.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "DENIED", "Send SMS permission missing")
            return
        }
        val parsed = SmsToolExecutor.parseSendSmsRequest(claimed.args).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "INVALID_INPUT", err.message ?: "Invalid SMS payload.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Invalid SMS payload")
            return
        }
        val resolvedSim = SmsToolExecutor.resolveSim(context, parsed)
        if ((parsed.simSlot != null || parsed.subscriptionId != null) && resolvedSim == null && SmsToolExecutor.hasPhoneState(context)) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "SIM_UNAVAILABLE", "Requested SIM slot is not active.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Requested SIM unavailable")
            return
        }
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SmsToolExecutor.sendSms(context, parsed, resolvedSim))
    }

    private suspend fun handleComposeSms(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        val parsed = SmsIntentToolExecutor.parseComposeRequest(claimed.args).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "INVALID_INPUT", err.message ?: "Invalid SMS draft.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Invalid SMS draft")
            return
        }
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, SmsIntentToolExecutor.launchSmsComposer(context, parsed))
    }

    private suspend fun handleCreateCalendarEvent(
        context: Context,
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        claimed: McpCommand,
        resultExpiry: Timestamp,
    ) {
        if (!CalendarToolExecutor.hasWritePermission(context)) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "PERMISSION_MISSING", "Calendar permission is not granted.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "DENIED", "Calendar permission missing")
            return
        }
        val parsed = CalendarToolExecutor.parseCreateEventRequest(claimed.args).getOrElse { err ->
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "INVALID_INPUT", err.message ?: "Invalid event payload.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "Invalid event payload")
            return
        }
        val calendar = CalendarToolExecutor.resolveWritableCalendar(context, parsed.requestedCalendarId)
        if (calendar == null) {
            writeCommandFailure(uid, cmdRef, resultRef, claimed, "NO_WRITABLE_CALENDAR", "No writable calendar found on this phone.", resultExpiry)
            recordActivity(claimed.keyName, claimed.tool, "ERROR", "No writable calendar")
            return
        }
        val (calendarId, calendarName) = calendar
        applyToolResult(uid, cmdRef, resultRef, claimed, resultExpiry, CalendarToolExecutor.insertEvent(context, parsed, calendarId, calendarName))
    }

    private suspend fun applyToolResult(
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        cmd: McpCommand,
        resultExpiry: Timestamp,
        result: ToolExecutionResult,
    ) {
        when (result) {
            is ToolExecutionResult.Success -> writeCommandSuccess(uid, cmdRef, resultRef, cmd, result.data, result.activityDetail)
            is ToolExecutionResult.Failure -> {
                writeCommandFailure(uid, cmdRef, resultRef, cmd, result.errorCode, result.errorMessage, resultExpiry)
                recordActivity(cmd.keyName, cmd.tool, result.outcome, result.activityDetail)
            }
        }
    }

    private suspend fun writeCommandSuccess(
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        cmd: McpCommand,
        data: Map<String, Any?>,
        activityDetail: String,
    ) {
        val resultExpiry = Timestamp(Date(System.currentTimeMillis() + 600_000L))
        resultRef.set(
            mapOf(
                "userId" to uid,
                "commandId" to cmd.id,
                "tool" to cmd.tool,
                "ok" to true,
                "data" to data,
                "expiresAt" to resultExpiry,
                "createdAt" to FieldValue.serverTimestamp(),
            )
        ).await()
        cmdRef.update(
            mapOf(
                "status" to "COMPLETED",
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        ).await()
        recordActivity(cmd.keyName, cmd.tool, "SUCCESS", activityDetail)
    }

    private suspend fun writeCommandFailure(
        uid: String,
        cmdRef: com.google.firebase.firestore.DocumentReference,
        resultRef: com.google.firebase.firestore.DocumentReference,
        cmd: McpCommand,
        code: String,
        message: String,
        expiresAt: Timestamp,
        commandStatus: String = "FAILED",
    ) {
        resultRef.set(
            mapOf(
                "userId" to uid,
                "commandId" to cmd.id,
                "tool" to cmd.tool,
                "ok" to false,
                "errorCode" to code,
                "errorMessage" to message.take(300),
                "expiresAt" to expiresAt,
                "createdAt" to FieldValue.serverTimestamp(),
            )
        ).await()
        cmdRef.update(
            mapOf(
                "status" to commandStatus,
                "errorCode" to code.take(64),
                "errorMessage" to message.take(300),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        ).await()
    }

    suspend fun sweepExpiredResults(userId: String) {
        try {
            val now = Timestamp.now()
            val snap = resultsCollection(userId)
                .whereLessThan("expiresAt", now)
                .limit(20)
                .get()
                .await()
            if (snap.isEmpty) return
            val batch = db.batch()
            snap.documents.forEach { batch.delete(it.reference) }
            batch.commit().await()
        } catch (_: Exception) {
            // Opportunistic sweep
        }
    }

    suspend fun stopEverything(
        deviceId: String,
        workerUrl: String,
        workerClient: WorkerApiClient,
    ): Result<StopEverythingSummary> {
        var path = "users/unauthenticated"
        return try {
            val uid = requireUserId()
            path = "users/$uid"

            deviceDoc(uid, deviceId).update(
                mapOf(
                    "accessEnabled" to false,
                    "lastSeenAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()

            var keysRevoked = 0
            val activeKeysSnap = keysCollection(uid)
                .whereEqualTo("revoked", false)
                .get()
                .await()
            if (!activeKeysSnap.isEmpty) {
                val batch = db.batch()
                activeKeysSnap.documents.forEach { doc ->
                    batch.update(
                        doc.reference,
                        mapOf("revoked" to true, "updatedAt" to FieldValue.serverTimestamp())
                    )
                    keysRevoked += 1
                }
                batch.commit().await()
            }

            var commandsCancelled = 0
            val pendingCmdsSnap = commandsCollection(uid)
                .whereIn("status", listOf("PENDING", "RUNNING", "AWAITING_APPROVAL"))
                .get()
                .await()
            if (!pendingCmdsSnap.isEmpty) {
                val batch = db.batch()
                pendingCmdsSnap.documents.forEach { doc ->
                    batch.update(
                        doc.reference,
                        mapOf(
                            "status" to "CANCELLED",
                            "errorCode" to "STOPPED",
                            "errorMessage" to "Cancelled by Stop all.",
                            "updatedAt" to FieldValue.serverTimestamp(),
                        )
                    )
                    commandsCancelled += 1
                }
                batch.commit().await()
            }

            if (workerUrl.startsWith("https://")) {
                workerClient.stopEverything(workerUrl)
            }

            recordActivity(
                keyName = "You",
                tool = "stop_all",
                outcome = "CANCELLED",
                detail = "Revoked $keysRevoked keys, cancelled $commandsCancelled requests",
            )

            Result.success(StopEverythingSummary(keysRevoked, commandsCancelled))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }
}
