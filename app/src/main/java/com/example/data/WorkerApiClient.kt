package com.example.data

import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class HealthCheckResult(
    val ok: Boolean,
    val message: String,
    val timestampIso: String?,
)

class WorkerApiClient(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private suspend fun getFirebaseIdToken(): String {
        val user = auth.currentUser ?: throw IllegalStateException("Sign in with Google first.")
        val tokenResult = user.getIdToken(false).await()
        return tokenResult.token ?: throw IllegalStateException("Unable to retrieve Firebase ID token.")
    }

    private fun normalizeBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        require(trimmed.startsWith("https://")) {
            "Server URL must start with https://"
        }
        return trimmed
    }

    suspend fun checkHealth(workerUrl: String): Result<HealthCheckResult> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeBaseUrl(workerUrl)
            val request = Request.Builder()
                .url("$base/health")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Health check returned HTTP ${response.code}")
                    )
                }
                val json = JSONObject(bodyStr)
                val ok = json.optBoolean("ok", false)
                val ts = json.optString("timestamp").takeIf { it.isNotBlank() }
                val version = json.optString("version", "unknown")
                Result.success(
                    HealthCheckResult(
                        ok = ok,
                        message = if (ok) "Online (v$version)" else "Unhealthy response",
                        timestampIso = ts,
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createApiKey(
        workerUrl: String,
        name: String,
        allowedTools: List<String>,
        expiresInDays: Int,
    ): Result<CreatedKeyResult> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeBaseUrl(workerUrl)
            val idToken = getFirebaseIdToken()
            val payload = JSONObject().apply {
                put("name", name.trim())
                put("allowedTools", JSONArray(allowedTools))
                put("expiresInDays", expiresInDays.coerceIn(1, 365))
            }
            val request = Request.Builder()
                .url("$base/api/keys")
                .header("Authorization", "Bearer $idToken")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errMsg = try {
                        JSONObject(bodyStr).optString("error").ifBlank { "HTTP ${response.code}" }
                    } catch (_: Exception) {
                        "HTTP ${response.code}"
                    }
                    return@withContext Result.failure(IllegalStateException(errMsg))
                }
                val json = JSONObject(bodyStr)
                val toolsArr = json.optJSONArray("allowedTools") ?: JSONArray()
                val toolsList = buildList {
                    for (i in 0 until toolsArr.length()) {
                        add(toolsArr.getString(i))
                    }
                }
                Result.success(
                    CreatedKeyResult(
                        keyId = json.getString("keyId"),
                        name = json.getString("name"),
                        keyPrefix = json.getString("keyPrefix"),
                        rawApiKey = json.getString("apiKey"),
                        allowedTools = toolsList,
                        expiresAtIso = json.getString("expiresAt"),
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun revokeApiKey(workerUrl: String, keyId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeBaseUrl(workerUrl)
            val idToken = getFirebaseIdToken()
            val request = Request.Builder()
                .url("$base/api/keys/$keyId/revoke")
                .header("Authorization", "Bearer $idToken")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Revoke failed (HTTP ${response.code})")
                    )
                }
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun stopEverything(workerUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeBaseUrl(workerUrl)
            val idToken = getFirebaseIdToken()
            val request = Request.Builder()
                .url("$base/api/stop-everything")
                .header("Authorization", "Bearer $idToken")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Stop everything failed (HTTP ${response.code})")
                    )
                }
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
