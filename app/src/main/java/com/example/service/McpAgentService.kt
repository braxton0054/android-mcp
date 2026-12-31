package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.LocationToolExecutor
import com.example.data.McpRepository
import com.example.data.PreferencesStore
import com.example.data.ToolCatalog
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * Visible foreground service (type specialUse) running whenever the user turns agent access ON.
 * Displays a persistent notification with an explicit Stop action — never hidden or stealth.
 */
class McpAgentService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var commandListenerJob: Job? = null
    private lateinit var repository: McpRepository
    private lateinit var prefs: PreferencesStore

    override fun onCreate() {
        super.onCreate()
        repository = McpRepository(applicationContext)
        prefs = PreferencesStore(applicationContext)
        ensureNotificationChannel()
    }

    private var locationActive: Boolean = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                handleStopFromNotification()
                return START_NOT_STICKY
            }

            ACTION_PROCESS_COMMAND -> {
                val cmdId = intent.getStringExtra(EXTRA_COMMAND_ID)
                if (intent.hasExtra(EXTRA_LOCATION_ACTIVE)) {
                    locationActive = intent.getBooleanExtra(EXTRA_LOCATION_ACTIVE, false)
                }
                promoteToForeground(includeLocation = locationActive)
                if (!cmdId.isNullOrBlank()) {
                    serviceScope.launch {
                        val deviceId = prefs.getOrCreateDeviceId()
                        val locEnabled = prefs.isLocationToolEnabled()
                        if (locEnabled != locationActive) {
                            locationActive = locEnabled
                            promoteToForeground(includeLocation = locEnabled)
                        }
                        repository.claimAndProcessCommand(applicationContext, deviceId, cmdId)
                    }
                }
                ensureCommandListener()
                return START_STICKY
            }

            else -> {
                if (intent?.hasExtra(EXTRA_LOCATION_ACTIVE) == true) {
                    locationActive = intent.getBooleanExtra(EXTRA_LOCATION_ACTIVE, false)
                }
                promoteToForeground(includeLocation = locationActive)
                serviceScope.launch {
                    val locEnabled = prefs.isLocationToolEnabled()
                    if (locEnabled != locationActive) {
                        locationActive = locEnabled
                        promoteToForeground(includeLocation = locEnabled)
                    }
                }
                ensureCommandListener()
                return START_STICKY
            }
        }
    }

    private fun promoteToForeground(includeLocation: Boolean) {
        val useLocationType = includeLocation && LocationToolExecutor.hasAnyLocationPermission(this)
        val notification = buildActiveNotification(useLocationType)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (useLocationType) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureCommandListener() {
        if (commandListenerJob?.isActive == true) return
        val uid = Firebase.auth.currentUser?.uid ?: run {
            stopSelf()
            return
        }
        commandListenerJob = serviceScope.launch {
            val deviceId = prefs.getOrCreateDeviceId()
            repository.sweepExpiredResults(uid)
            repository.observePendingCommands(uid)
                .catch { e ->
                    Log.w(TAG, "Command listener interrupted: ${e.message}")
                }
                .collect { pendingList ->
                    pendingList.forEach { cmd ->
                        if (cmd.id.isNotBlank()) {
                            repository.claimAndProcessCommand(applicationContext, deviceId, cmd.id)
                        }
                    }
                }
        }
    }

    private fun handleStopFromNotification() {
        serviceScope.launch {
            try {
                if (Firebase.auth.currentUser != null) {
                    val deviceId = prefs.getOrCreateDeviceId()
                    repository.updateAccessEnabled(deviceId, false)
                    repository.recordActivity("User", "agent_access", "CANCELLED", "Stopped from notification")
                }
            } finally {
                commandListenerJob?.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun buildActiveNotification(locationEnabled: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, McpAgentService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                getString(if (locationEnabled) R.string.notif_text_location else R.string.notif_text)
            )
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        commandListenerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "McpAgentService"
        private const val CHANNEL_ID = "phone_mcp_agent_active"
        private const val NOTIFICATION_ID = 4101
        const val ACTION_START = "com.example.action.MCP_START"
        const val ACTION_STOP = "com.example.action.MCP_STOP"
        const val ACTION_PROCESS_COMMAND = "com.example.action.MCP_PROCESS_COMMAND"
        const val EXTRA_COMMAND_ID = "extra_command_id"
        const val EXTRA_LOCATION_ACTIVE = "extra_location_active"

        fun start(context: Context, includeLocation: Boolean = false) {
            val intent = Intent(context, McpAgentService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LOCATION_ACTIVE, includeLocation)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, McpAgentService::class.java))
        }

        fun processCommand(context: Context, commandId: String) {
            val intent = Intent(context, McpAgentService::class.java).apply {
                action = ACTION_PROCESS_COMMAND
                putExtra(EXTRA_COMMAND_ID, commandId)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
