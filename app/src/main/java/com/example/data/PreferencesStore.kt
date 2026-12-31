package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.phoneMcpDataStore: DataStore<Preferences> by preferencesDataStore(name = "phone_mcp_prefs")

class PreferencesStore(private val context: Context) {
    private val keyDeviceId = stringPreferencesKey("device_id")
    private val keyWorkerUrl = stringPreferencesKey("worker_url")
    private val keyLocationEnabled = booleanPreferencesKey("location_tool_enabled")
    private val keyAccessEnabled = booleanPreferencesKey("access_enabled")
    private val keyAllowedNotifPackages = stringSetPreferencesKey("allowed_notification_packages")
    private val keySafFolderUris = stringSetPreferencesKey("saf_folder_uris")

    suspend fun getOrCreateDeviceId(): String {
        val existing = context.phoneMcpDataStore.data.map { it[keyDeviceId] }.first()
        if (!existing.isNullOrBlank()) return existing
        val generated = "dev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        context.phoneMcpDataStore.edit { prefs -> prefs[keyDeviceId] = generated }
        return generated
    }

    suspend fun saveWorkerUrl(url: String) {
        context.phoneMcpDataStore.edit { prefs -> prefs[keyWorkerUrl] = url.trim().trimEnd('/') }
    }

    suspend fun getWorkerUrl(): String {
        val saved = context.phoneMcpDataStore.data.map { it[keyWorkerUrl].orEmpty() }.first()
        return saved.ifBlank { DEFAULT_WORKER_URL }
    }

    suspend fun saveLocationToolEnabled(enabled: Boolean) {
        context.phoneMcpDataStore.edit { prefs -> prefs[keyLocationEnabled] = enabled }
    }

    suspend fun isLocationToolEnabled(): Boolean {
        return context.phoneMcpDataStore.data.map { it[keyLocationEnabled] ?: false }.first()
    }

    suspend fun saveAccessEnabled(enabled: Boolean) {
        context.phoneMcpDataStore.edit { prefs -> prefs[keyAccessEnabled] = enabled }
    }

    suspend fun isAccessEnabled(): Boolean {
        return context.phoneMcpDataStore.data.map { it[keyAccessEnabled] ?: true }.first()
    }

    val allowedNotificationPackagesFlow: Flow<Set<String>> =
        context.phoneMcpDataStore.data.map { prefs -> prefs[keyAllowedNotifPackages] ?: emptySet() }

    suspend fun getAllowedNotificationPackages(): Set<String> {
        return allowedNotificationPackagesFlow.first()
    }

    suspend fun addAllowedNotificationPackage(packageName: String) {
        val cleaned = packageName.trim()
        if (cleaned.isEmpty()) return
        context.phoneMcpDataStore.edit { prefs ->
            val current = prefs[keyAllowedNotifPackages] ?: emptySet()
            prefs[keyAllowedNotifPackages] = current + cleaned
        }
    }

    suspend fun removeAllowedNotificationPackage(packageName: String) {
        context.phoneMcpDataStore.edit { prefs ->
            val current = prefs[keyAllowedNotifPackages] ?: emptySet()
            prefs[keyAllowedNotifPackages] = current - packageName
        }
    }

    val safFolderUrisFlow: Flow<Set<String>> =
        context.phoneMcpDataStore.data.map { prefs -> prefs[keySafFolderUris] ?: emptySet() }

    suspend fun getSafFolderUris(): Set<String> {
        return safFolderUrisFlow.first()
    }

    suspend fun addSafFolderUri(uriString: String) {
        val cleaned = uriString.trim()
        if (cleaned.isEmpty()) return
        context.phoneMcpDataStore.edit { prefs ->
            val current = prefs[keySafFolderUris] ?: emptySet()
            prefs[keySafFolderUris] = current + cleaned
        }
    }

    suspend fun removeSafFolderUri(uriString: String) {
        context.phoneMcpDataStore.edit { prefs ->
            val current = prefs[keySafFolderUris] ?: emptySet()
            prefs[keySafFolderUris] = current - uriString
        }
    }

    companion object {
        const val DEFAULT_WORKER_URL = "https://phone-mcp-worker.phonemcp-0fb4b9.workers.dev"
    }
}
