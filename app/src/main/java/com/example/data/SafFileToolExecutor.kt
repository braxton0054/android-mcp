package com.example.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.math.ceil

data class SafFolderInfo(
    val folderId: String,
    val uriString: String,
    val uri: Uri,
    val displayName: String,
    val hasRead: Boolean,
    val hasWrite: Boolean,
)

data class WriteCommitPrep(
    val folder: SafFolderInfo,
    val relativePath: String,
    val segments: List<String>,
    val transferId: String,
    val mimeType: String,
    val existingDocUri: Uri?,
    val existingSizeBytes: Long?,
    val totalBytes: Long,
    val chunkCount: Int,
)

sealed interface WriteStageResult {
    data class StagedChunk(val result: ToolExecutionResult.Success) : WriteStageResult
    data class ReadyToCommit(val prep: WriteCommitPrep) : WriteStageResult
    data class NeedsOverwriteApproval(val prep: WriteCommitPrep) : WriteStageResult
    data class Failed(val result: ToolExecutionResult.Failure) : WriteStageResult
}

data class DeleteTargetInfo(
    val folder: SafFolderInfo,
    val relativePath: String,
    val name: String,
    val docUri: Uri,
    val sizeBytes: Long,
    val mimeType: String,
    val lastModifiedIso: String,
)

/**
 * Pure Android Storage Access Framework (DocumentsContract) file executor.
 * Strictly scoped to folders explicitly picked by the user via OpenDocumentTree
 * with zero broad storage permissions and Spark-free chunked cache staging.
 */
object SafFileToolExecutor {
    const val MAX_CHUNK_BYTES = 262_144 // 256 KB raw (~342 KB base64)
    private const val MIN_CHUNK_BYTES = 1_024
    private const val DEFAULT_CHUNK_BYTES = 131_072
    private const val MAX_SEARCH_SCANNED = 500
    private const val STAGING_TTL_MS = 600_000L // 10 minutes
    private const val STAGING_ROOT = "mcp_transfers"
    private val TRANSFER_ID_REGEX = Regex("^[a-zA-Z0-9_-]{4,64}$")

    private val DOC_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )

    fun folderIdFor(uriString: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uriString.toByteArray(Charsets.UTF_8))
        return digest.take(5).joinToString("") { "%02x".format(it) }
    }

    fun inspectPickedFolders(context: Context, uriStrings: Set<String>): List<SafFolderInfo> {
        val resolver = context.contentResolver
        val persisted = resolver.persistedUriPermissions.associateBy { it.uri.toString() }
        return uriStrings
            .sorted()
            .map { raw ->
                val uri = Uri.parse(raw)
                val perm = persisted[raw]
                val hasRead = perm?.isReadPermission == true
                val hasWrite = perm?.isWritePermission == true
                val name = if (hasRead) resolveTreeDisplayName(context, uri) else fallbackNameFromUri(uri)
                SafFolderInfo(
                    folderId = folderIdFor(raw),
                    uriString = raw,
                    uri = uri,
                    displayName = name,
                    hasRead = hasRead,
                    hasWrite = hasWrite,
                )
            }
    }

    suspend fun resolvePickedFolders(context: Context): List<SafFolderInfo> = withContext(Dispatchers.IO) {
        val stored = PreferencesStore(context).getSafFolderUris()
        inspectPickedFolders(context, stored)
    }

    suspend fun listFiles(context: Context, args: Map<String, Any?>): ToolExecutionResult = withContext(Dispatchers.IO) {
        val folders = resolvePickedFolders(context)
        val requestedFolderId = (args["folderId"] as? String)?.trim().orEmpty()
        val limit = toInt(args["limit"], 25).coerceIn(1, 50)
        val offset = toInt(args["offset"], 0).coerceIn(0, 1000)

        if (requestedFolderId.isEmpty()) {
            val mapped = folders.map { f ->
                mapOf(
                    "folderId" to f.folderId,
                    "name" to f.displayName,
                    "canRead" to f.hasRead,
                    "canWrite" to f.hasWrite,
                )
            }
            return@withContext ToolExecutionResult.Success(
                data = mapOf(
                    "folders" to mapped,
                    "count" to mapped.size,
                    "note" to if (mapped.isEmpty()) "No folders picked yet. Add a folder in Phone MCP first." else "Pass folderId to list contents.",
                ),
                activityDetail = "Listed ${mapped.size} SAF root folder(s)",
            )
        }

        val folder = folders.firstOrNull { it.folderId == requestedFolderId }
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "FOLDER_NOT_FOUND",
                errorMessage = "No picked SAF folder matches folderId '$requestedFolderId'.",
                activityDetail = "Unknown SAF folderId",
            )
        if (!folder.hasRead) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Read permission for '${folder.displayName}' was revoked. Re-pick the folder in Phone MCP.",
                activityDetail = "SAF read permission revoked",
            )
        }

        val rawRelPath = (args["relativePath"] as? String).orEmpty()
        val segments = parseRelativePath(rawRelPath, allowEmpty = true)
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "INVALID_PATH",
                errorMessage = "Path must be relative with no '..', leading '/', or backslashes.",
                activityDetail = "Rejected invalid SAF path",
            )

        val target = resolveDocument(context, folder.uri, segments)
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "NOT_FOUND",
                errorMessage = "Folder '${segments.joinToString("/")}' was not found in '${folder.displayName}'.",
                activityDetail = "SAF directory not found",
            )
        if (!target.isDirectory) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "NOT_A_DIRECTORY",
                errorMessage = "Path '${segments.joinToString("/")}' is a file, not a directory.",
                activityDetail = "SAF path is not a folder",
            )
        }

        val prefix = segments.joinToString("/")
        val children = queryChildren(context, folder.uri, target.docId)
            .sortedWith(compareByDescending<DocMeta> { it.isDirectory }.thenBy { it.name.lowercase() })

        val paged = children.drop(offset).take(limit).map { meta ->
            val rel = if (prefix.isEmpty()) meta.name else "$prefix/${meta.name}"
            mapOf(
                "folderId" to folder.folderId,
                "name" to meta.name,
                "relativePath" to rel,
                "isDirectory" to meta.isDirectory,
                "sizeBytes" to if (meta.isDirectory) 0L else meta.sizeBytes,
                "mimeType" to meta.mimeType,
                "lastModifiedIso" to IsoTime.formatMillisUtc(meta.lastModifiedMs),
            )
        }

        ToolExecutionResult.Success(
            data = mapOf(
                "folderId" to folder.folderId,
                "folderName" to folder.displayName,
                "relativePath" to prefix,
                "items" to paged,
                "totalCount" to children.size,
                "offset" to offset,
                "limit" to limit,
                "hasMore" to (offset + paged.size < children.size),
            ),
            activityDetail = "Listed ${paged.size} item(s) in ${folder.displayName}",
        )
    }

    suspend fun searchFiles(context: Context, args: Map<String, Any?>): ToolExecutionResult = withContext(Dispatchers.IO) {
        val query = (args["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > 100) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "INVALID_INPUT",
                errorMessage = "query must be between 1 and 100 characters.",
                activityDetail = "Invalid search_files query",
            )
        }
        val queryLower = query.lowercase()
        val requestedFolderId = (args["folderId"] as? String)?.trim().orEmpty()
        val maxDepth = toInt(args["maxDepth"], 3).coerceIn(1, 5)
        val limit = toInt(args["limit"], 25).coerceIn(1, 50)
        val offset = toInt(args["offset"], 0).coerceIn(0, 1000)

        val allFolders = resolvePickedFolders(context).filter { it.hasRead }
        val targetFolders = if (requestedFolderId.isEmpty()) {
            allFolders
        } else {
            val match = allFolders.firstOrNull { it.folderId == requestedFolderId }
                ?: return@withContext ToolExecutionResult.Failure(
                    errorCode = "FOLDER_NOT_FOUND",
                    errorMessage = "No readable picked SAF folder matches folderId '$requestedFolderId'.",
                    activityDetail = "Unknown SAF folderId",
                )
            listOf(match)
        }

        val matches = mutableListOf<Map<String, Any?>>()
        var scanned = 0
        var truncated = false

        fun walk(folder: SafFolderInfo, dirDocId: String, prefix: String, depth: Int) {
            if (depth > maxDepth || truncated) return
            val children = queryChildren(context, folder.uri, dirDocId)
            for (meta in children) {
                if (scanned >= MAX_SEARCH_SCANNED) {
                    truncated = true
                    return
                }
                scanned++
                val rel = if (prefix.isEmpty()) meta.name else "$prefix/${meta.name}"
                if (meta.name.lowercase().contains(queryLower)) {
                    matches.add(
                        mapOf(
                            "folderId" to folder.folderId,
                            "folderName" to folder.displayName,
                            "name" to meta.name,
                            "relativePath" to rel,
                            "isDirectory" to meta.isDirectory,
                            "sizeBytes" to if (meta.isDirectory) 0L else meta.sizeBytes,
                            "mimeType" to meta.mimeType,
                            "lastModifiedIso" to IsoTime.formatMillisUtc(meta.lastModifiedMs),
                        )
                    )
                }
                if (meta.isDirectory && depth < maxDepth) {
                    walk(folder, meta.docId, rel, depth + 1)
                }
            }
        }

        for (folder in targetFolders) {
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(folder.uri) }.getOrNull() ?: continue
            walk(folder, rootId, "", 1)
            if (truncated) break
        }

        val paged = matches.drop(offset).take(limit)
        ToolExecutionResult.Success(
            data = mapOf(
                "query" to query,
                "items" to paged,
                "totalMatches" to matches.size,
                "scannedCount" to scanned,
                "truncated" to truncated,
                "offset" to offset,
                "limit" to limit,
                "hasMore" to (offset + paged.size < matches.size),
            ),
            activityDetail = "Searched SAF files ('$query'): ${paged.size} result(s)",
        )
    }

    suspend fun readFileChunk(context: Context, args: Map<String, Any?>): ToolExecutionResult = withContext(Dispatchers.IO) {
        val folderId = (args["folderId"] as? String)?.trim().orEmpty()
        val rawRelPath = (args["relativePath"] as? String).orEmpty()
        val chunkIndex = toInt(args["chunkIndex"], 0).coerceIn(0, 2000)
        val chunkBytes = toInt(args["chunkBytes"], DEFAULT_CHUNK_BYTES).coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
        val asText = args["asText"] as? Boolean ?: false

        val folder = resolvePickedFolders(context).firstOrNull { it.folderId == folderId }
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "FOLDER_NOT_FOUND",
                errorMessage = "No picked SAF folder matches folderId '$folderId'.",
                activityDetail = "Unknown SAF folderId",
            )
        if (!folder.hasRead) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Read permission for '${folder.displayName}' was revoked.",
                activityDetail = "SAF read permission revoked",
            )
        }

        val segments = parseRelativePath(rawRelPath, allowEmpty = false)
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "INVALID_PATH",
                errorMessage = "relativePath must be a non-empty relative path with no '..' or backslashes.",
                activityDetail = "Invalid SAF read path",
            )

        val meta = resolveDocument(context, folder.uri, segments)
            ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "FILE_NOT_FOUND",
                errorMessage = "File '${segments.joinToString("/")}' not found in '${folder.displayName}'.",
                activityDetail = "SAF file not found",
            )
        if (meta.isDirectory) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "IS_DIRECTORY",
                errorMessage = "'${segments.joinToString("/")}' is a folder, not a file.",
                activityDetail = "Attempted chunk read on folder",
            )
        }

        val docUri = DocumentsContract.buildDocumentUriUsingTree(folder.uri, meta.docId)
        val startOffset = chunkIndex.toLong() * chunkBytes.toLong()
        val buffer = ByteArray(chunkBytes)
        var bytesRead = 0
        var hasMoreByte = false

        try {
            val stream = context.contentResolver.openInputStream(docUri)
                ?: return@withContext ToolExecutionResult.Failure(
                    errorCode = "OPEN_FAILED",
                    errorMessage = "Could not open file stream for '${meta.name}'.",
                    activityDetail = "SAF stream open failed",
                )
            stream.use { input ->
                var remainingToSkip = startOffset
                val skipBuf = ByteArray(8192)
                while (remainingToSkip > 0L) {
                    val skipped = input.skip(remainingToSkip)
                    if (skipped > 0L) {
                        remainingToSkip -= skipped
                    } else {
                        val r = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remainingToSkip).toInt())
                        if (r < 0) break
                        remainingToSkip -= r
                    }
                }
                if (remainingToSkip == 0L) {
                    while (bytesRead < chunkBytes) {
                        val r = input.read(buffer, bytesRead, chunkBytes - bytesRead)
                        if (r < 0) break
                        bytesRead += r
                    }
                    if (bytesRead == chunkBytes) {
                        hasMoreByte = input.read() != -1
                    }
                }
            }
        } catch (e: Exception) {
            return@withContext ToolExecutionResult.Failure(
                errorCode = "READ_ERROR",
                errorMessage = e.message ?: "Failed to read file chunk.",
                activityDetail = "SAF chunk read error",
            )
        }

        val chunkData = buffer.copyOf(bytesRead)
        val sha256 = sha256Hex(chunkData)
        val totalBytes = meta.sizeBytes
        val totalChunks = if (totalBytes > 0L) ceil(totalBytes.toDouble() / chunkBytes.toDouble()).toInt() else if (bytesRead > 0) 1 else 0
        val eof = if (totalBytes >= 0L) (startOffset + bytesRead) >= totalBytes else !hasMoreByte

        val payload = linkedMapOf<String, Any?>(
            "folderId" to folder.folderId,
            "relativePath" to segments.joinToString("/"),
            "name" to meta.name,
            "mimeType" to meta.mimeType,
            "lastModifiedIso" to IsoTime.formatMillisUtc(meta.lastModifiedMs),
            "chunkIndex" to chunkIndex,
            "chunkBytes" to chunkBytes,
            "bytesRead" to bytesRead,
            "totalBytes" to totalBytes,
            "totalChunks" to totalChunks,
            "eof" to eof,
            "sha256" to sha256,
        )
        if (asText) {
            payload["text"] = String(chunkData, Charsets.UTF_8)
            payload["encoding"] = "utf-8"
        } else {
            payload["base64"] = Base64.encodeToString(chunkData, Base64.NO_WRAP)
            payload["encoding"] = "base64"
        }

        ToolExecutionResult.Success(
            data = payload,
            activityDetail = "Read chunk #$chunkIndex ($bytesRead B) of ${meta.name}",
        )
    }

    suspend fun stageWriteChunk(context: Context, args: Map<String, Any?>): WriteStageResult = withContext(Dispatchers.IO) {
        sweepStaleTransfers(context)

        val folderId = (args["folderId"] as? String)?.trim().orEmpty()
        val rawRelPath = (args["relativePath"] as? String).orEmpty()
        val transferId = (args["transferId"] as? String)?.trim().orEmpty()
        val chunkIndex = toInt(args["chunkIndex"], 0)
        val dataBase64 = (args["dataBase64"] as? String).orEmpty()
        val mimeType = (args["mimeType"] as? String)?.trim().orEmpty().ifBlank { "application/octet-stream" }
        val finalize = args["finalize"] as? Boolean ?: true
        val overwrite = args["overwrite"] as? Boolean ?: false

        if (!TRANSFER_ID_REGEX.matches(transferId)) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("INVALID_INPUT", "transferId must be 4-64 alphanumeric, '_' or '-' chars.")
            )
        }
        if (chunkIndex !in 0..2000) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("INVALID_INPUT", "chunkIndex must be between 0 and 2000.")
            )
        }

        val folder = resolvePickedFolders(context).firstOrNull { it.folderId == folderId }
            ?: return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("FOLDER_NOT_FOUND", "No picked SAF folder matches folderId '$folderId'.")
            )
        if (!folder.hasWrite) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("PERMISSION_MISSING", "Write permission for '${folder.displayName}' is missing or revoked. Re-pick the folder.")
            )
        }

        val segments = parseRelativePath(rawRelPath, allowEmpty = false)
            ?: return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("INVALID_PATH", "relativePath must be a non-empty relative path with no '..' or backslashes.")
            )

        val decodedBytes = try {
            if (dataBase64.isEmpty()) ByteArray(0) else Base64.decode(dataBase64, Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("INVALID_BASE64", "dataBase64 is not valid base64 data.")
            )
        }
        if (decodedBytes.size > MAX_CHUNK_BYTES) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("CHUNK_TOO_LARGE", "Decoded chunk exceeds 256 KB limit (${decodedBytes.size} bytes).")
            )
        }

        val transferDir = transferDirFor(context, transferId)
        if (!transferDir.exists() && !transferDir.mkdirs()) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("CACHE_ERROR", "Unable to create temporary staging directory.")
            )
        }

        val partFile = File(transferDir, "%06d.part".format(chunkIndex))
        try {
            FileOutputStream(partFile).use { it.write(decodedBytes) }
            transferDir.setLastModified(System.currentTimeMillis())
        } catch (e: Exception) {
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("CACHE_ERROR", e.message ?: "Failed to stage chunk.")
            )
        }

        if (!finalize) {
            return@withContext WriteStageResult.StagedChunk(
                ToolExecutionResult.Success(
                    data = mapOf(
                        "status" to "staged",
                        "transferId" to transferId,
                        "chunkIndex" to chunkIndex,
                        "bytesWritten" to decodedBytes.size,
                        "finalize" to false,
                    ),
                    activityDetail = "Staged chunk #$chunkIndex (${decodedBytes.size} B) for ${segments.last()}",
                )
            )
        }

        val parts = listSortedParts(transferDir)
        if (parts.isEmpty()) {
            cleanupStaging(context, transferId)
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("INCOMPLETE_TRANSFER", "No staged chunks found for transfer '$transferId'.")
            )
        }
        for ((expectedIdx, file) in parts.withIndex()) {
            val actualIdx = file.nameWithoutExtension.toIntOrNull()
            if (actualIdx != expectedIdx) {
                cleanupStaging(context, transferId)
                return@withContext WriteStageResult.Failed(
                    ToolExecutionResult.Failure(
                        "INCOMPLETE_TRANSFER",
                        "Missing chunk #$expectedIdx in transfer '$transferId'. Restart upload.",
                    )
                )
            }
        }

        val totalBytes = parts.sumOf { it.length() }
        val existingMeta = resolveDocument(context, folder.uri, segments)
        if (existingMeta != null && existingMeta.isDirectory) {
            cleanupStaging(context, transferId)
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure("IS_DIRECTORY", "Cannot overwrite directory '${segments.joinToString("/")}'.")
            )
        }
        if (existingMeta != null && !overwrite) {
            cleanupStaging(context, transferId)
            return@withContext WriteStageResult.Failed(
                ToolExecutionResult.Failure(
                    "FILE_EXISTS",
                    "File '${segments.joinToString("/")}' already exists (${existingMeta.sizeBytes} B). Pass overwrite=true to replace it.",
                )
            )
        }

        val prep = WriteCommitPrep(
            folder = folder,
            relativePath = segments.joinToString("/"),
            segments = segments,
            transferId = transferId,
            mimeType = mimeType,
            existingDocUri = existingMeta?.let { DocumentsContract.buildDocumentUriUsingTree(folder.uri, it.docId) },
            existingSizeBytes = existingMeta?.sizeBytes,
            totalBytes = totalBytes,
            chunkCount = parts.size,
        )

        if (existingMeta != null && overwrite) {
            WriteStageResult.NeedsOverwriteApproval(prep)
        } else {
            WriteStageResult.ReadyToCommit(prep)
        }
    }

    suspend fun commitStagedFile(context: Context, prep: WriteCommitPrep): ToolExecutionResult = withContext(Dispatchers.IO) {
        val transferDir = transferDirFor(context, prep.transferId)
        try {
            val parts = listSortedParts(transferDir)
            if (parts.isEmpty()) {
                return@withContext ToolExecutionResult.Failure(
                    errorCode = "STAGING_EXPIRED",
                    errorMessage = "Staged upload chunks expired or were removed before commit.",
                    activityDetail = "SAF upload staging missing",
                )
            }

            val targetUri = prep.existingDocUri ?: run {
                val parentSegments = prep.segments.dropLast(1)
                val parentDocId = ensureDirectoryChain(context, prep.folder.uri, parentSegments)
                    ?: return@withContext ToolExecutionResult.Failure(
                        errorCode = "MKDIR_FAILED",
                        errorMessage = "Could not create parent folder(s) for '${prep.relativePath}'.",
                        activityDetail = "SAF parent folder creation failed",
                    )
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(prep.folder.uri, parentDocId)
                DocumentsContract.createDocument(
                    context.contentResolver,
                    parentUri,
                    prep.mimeType,
                    prep.segments.last(),
                ) ?: return@withContext ToolExecutionResult.Failure(
                    errorCode = "CREATE_FAILED",
                    errorMessage = "Could not create '${prep.relativePath}' in '${prep.folder.displayName}'.",
                    activityDetail = "SAF createDocument failed",
                )
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            val out = try {
                context.contentResolver.openOutputStream(targetUri, "wt")
            } catch (_: Exception) {
                context.contentResolver.openOutputStream(targetUri, "w")
            } ?: return@withContext ToolExecutionResult.Failure(
                errorCode = "OPEN_FAILED",
                errorMessage = "Could not open output stream for '${prep.relativePath}'.",
                activityDetail = "SAF output stream open failed",
            )

            out.use { output ->
                val buf = ByteArray(16_384)
                for (part in parts) {
                    FileInputStream(part).use { input ->
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            output.write(buf, 0, r)
                            digest.update(buf, 0, r)
                            written += r
                        }
                    }
                }
                output.flush()
            }

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            val overwritten = prep.existingDocUri != null
            ToolExecutionResult.Success(
                data = mapOf(
                    "status" to "committed",
                    "folderId" to prep.folder.folderId,
                    "relativePath" to prep.relativePath,
                    "name" to prep.segments.last(),
                    "mimeType" to prep.mimeType,
                    "bytesWritten" to written,
                    "chunkCount" to parts.size,
                    "sha256" to shaHex,
                    "overwritten" to overwritten,
                    "committedAtIso" to IsoTime.nowUtc(),
                ),
                activityDetail = (if (overwritten) "Overwrote " else "Wrote ") + "${prep.segments.last()} ($written B)",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "WRITE_ERROR",
                errorMessage = e.message ?: "Failed to write file into SAF folder.",
                activityDetail = "SAF write error",
            )
        } finally {
            cleanupStaging(context, prep.transferId)
        }
    }

    fun cleanupStaging(context: Context, transferId: String) {
        if (!TRANSFER_ID_REGEX.matches(transferId)) return
        runCatching { transferDirFor(context, transferId).deleteRecursively() }
    }

    suspend fun inspectForDelete(context: Context, args: Map<String, Any?>): Result<DeleteTargetInfo> = withContext(Dispatchers.IO) {
        val folderId = (args["folderId"] as? String)?.trim().orEmpty()
        val rawRelPath = (args["relativePath"] as? String).orEmpty()

        val folder = resolvePickedFolders(context).firstOrNull { it.folderId == folderId }
            ?: return@withContext Result.failure(IllegalArgumentException("FOLDER_NOT_FOUND: No picked SAF folder matches '$folderId'."))
        if (!folder.hasWrite) {
            return@withContext Result.failure(IllegalStateException("PERMISSION_MISSING: Write permission for '${folder.displayName}' is revoked."))
        }
        val segments = parseRelativePath(rawRelPath, allowEmpty = false)
            ?: return@withContext Result.failure(IllegalArgumentException("INVALID_PATH: relativePath must be a non-empty relative path with no '..'."))

        val meta = resolveDocument(context, folder.uri, segments)
            ?: return@withContext Result.failure(NoSuchElementException("FILE_NOT_FOUND: '${segments.joinToString("/")}' not found in '${folder.displayName}'."))
        if (meta.isDirectory) {
            return@withContext Result.failure(IllegalArgumentException("IS_DIRECTORY: Deleting folders is not supported; pass a file path."))
        }

        val docUri = DocumentsContract.buildDocumentUriUsingTree(folder.uri, meta.docId)
        Result.success(
            DeleteTargetInfo(
                folder = folder,
                relativePath = segments.joinToString("/"),
                name = meta.name,
                docUri = docUri,
                sizeBytes = meta.sizeBytes,
                mimeType = meta.mimeType,
                lastModifiedIso = IsoTime.formatMillisUtc(meta.lastModifiedMs),
            )
        )
    }

    suspend fun deleteFile(context: Context, target: DeleteTargetInfo): ToolExecutionResult = withContext(Dispatchers.IO) {
        try {
            val deleted = DocumentsContract.deleteDocument(context.contentResolver, target.docUri)
            if (deleted) {
                ToolExecutionResult.Success(
                    data = mapOf(
                        "deleted" to true,
                        "folderId" to target.folder.folderId,
                        "relativePath" to target.relativePath,
                        "name" to target.name,
                        "deletedAtIso" to IsoTime.nowUtc(),
                    ),
                    activityDetail = "Deleted ${target.name} from ${target.folder.displayName}",
                )
            } else {
                ToolExecutionResult.Failure(
                    errorCode = "DELETE_FAILED",
                    errorMessage = "Android document provider refused to delete '${target.relativePath}'.",
                    activityDetail = "SAF delete refused",
                )
            }
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "DELETE_ERROR",
                errorMessage = e.message ?: "Failed to delete file.",
                activityDetail = "SAF delete error",
            )
        }
    }

    private data class DocMeta(
        val docId: String,
        val name: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    ) {
        val isDirectory: Boolean get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private fun resolveTreeDisplayName(context: Context, treeUri: Uri): String {
        return runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            context.contentResolver.query(
                rootDocUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackNameFromUri(treeUri)
    }

    private fun fallbackNameFromUri(uri: Uri): String {
        val decoded = Uri.decode(uri.lastPathSegment.orEmpty())
        val afterColon = decoded.substringAfterLast(':', decoded)
        return afterColon.substringAfterLast('/', afterColon).ifBlank { "Picked folder" }
    }

    private fun queryChildren(context: Context, treeUri: Uri, parentDocId: String): List<DocMeta> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val items = mutableListOf<DocMeta>()
        runCatching {
            context.contentResolver.query(childrenUri, DOC_PROJECTION, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext()) {
                    val docId = if (idIdx >= 0) c.getString(idIdx).orEmpty() else continue
                    val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                    if (name.isEmpty()) continue
                    val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else "application/octet-stream"
                    val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                    val mod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) else 0L
                    items.add(DocMeta(docId, name, mime, size, mod))
                }
            }
        }
        return items
    }

    private fun resolveDocument(context: Context, treeUri: Uri, segments: List<String>): DocMeta? {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        if (segments.isEmpty()) {
            return DocMeta(
                docId = rootDocId,
                name = resolveTreeDisplayName(context, treeUri),
                mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                sizeBytes = 0L,
                lastModifiedMs = 0L,
            )
        }
        var currentId = rootDocId
        var currentMeta: DocMeta? = null
        for ((idx, seg) in segments.withIndex()) {
            val child = queryChildren(context, treeUri, currentId).firstOrNull { it.name == seg }
                ?: return null
            if (idx < segments.lastIndex && !child.isDirectory) return null
            currentId = child.docId
            currentMeta = child
        }
        return currentMeta
    }

    private fun ensureDirectoryChain(context: Context, treeUri: Uri, parentSegments: List<String>): String? {
        var currentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        for (seg in parentSegments) {
            val existing = queryChildren(context, treeUri, currentId).firstOrNull { it.name == seg }
            currentId = if (existing != null) {
                if (!existing.isDirectory) return null
                existing.docId
            } else {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentId)
                val created = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    seg,
                ) ?: return null
                DocumentsContract.getDocumentId(created)
            }
        }
        return currentId
    }

    private fun parseRelativePath(raw: String, allowEmpty: Boolean): List<String>? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return if (allowEmpty) emptyList() else null
        if (trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) return null
        val parts = trimmed.split("/")
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return parts
    }

    private fun transferDirFor(context: Context, transferId: String): File {
        return File(File(context.cacheDir, STAGING_ROOT), transferId)
    }

    private fun listSortedParts(transferDir: File): List<File> {
        return transferDir.listFiles { f -> f.isFile && f.name.endsWith(".part") }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun sweepStaleTransfers(context: Context) {
        val root = File(context.cacheDir, STAGING_ROOT)
        if (!root.exists()) return
        val cutoff = System.currentTimeMillis() - STAGING_TTL_MS
        root.listFiles()?.forEach { entry ->
            if (entry.lastModified() < cutoff) {
                runCatching { entry.deleteRecursively() }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun toInt(raw: Any?, defaultValue: Int): Int {
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull() ?: defaultValue
            else -> defaultValue
        }
    }
}
