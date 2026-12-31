package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.data.PreferencesStore
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Restarts McpAgentService after device reboot or app update if the user left access ON.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = PreferencesStore(appContext)
                if (!prefs.isAccessEnabled()) return@launch
                if (Firebase.auth.currentUser == null) return@launch
                val locEnabled = prefs.isLocationToolEnabled()
                McpAgentService.start(appContext, includeLocation = locEnabled)
                Log.d(TAG, "Restarted McpAgentService after $action")
            } catch (e: Exception) {
                Log.w(TAG, "Could not restart McpAgentService after $action: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
