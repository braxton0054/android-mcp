package com.example.service

import android.util.Log
import com.example.data.McpRepository
import com.example.data.PreferencesStore
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Receives high-priority FCM data messages dispatched by the Cloudflare Worker
 * and keeps the registered device's FCM token updated in Firestore.
 */
class McpMessagingService : FirebaseMessagingService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(TAG, "FCM token refreshed")
        if (Firebase.auth.currentUser == null) return
        scope.launch {
            val prefs = PreferencesStore(applicationContext)
            val repo = McpRepository(applicationContext)
            val deviceId = prefs.getOrCreateDeviceId()
            repo.updateFcmToken(deviceId, token)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        if (data["type"] != "mcp_command") return
        val commandId = data["commandId"] ?: return
        if (Firebase.auth.currentUser == null) return
        // Always execute visibly via foreground service — never silently in background.
        McpAgentService.processCommand(applicationContext, commandId)
    }

    companion object {
        private const val TAG = "McpMessagingService"
    }
}
