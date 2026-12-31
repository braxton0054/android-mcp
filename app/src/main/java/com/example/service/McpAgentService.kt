package com.example.service

import android.app.AlarmManager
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
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.LocationToolExecutor
import com.example.data.McpRepository
import com.example.data.PreferencesStore
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Always-running visible foreground service (type specialUse) active whenever agent access is ON.
 * Displays a persistent notification with an explicit Stop action — restarts across reboots,
 * app updates, and task removal while access remains enabled.
 */
class McpAgentService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var commandListenerJob: Job? = null
    private var heartbeatJob: Job? = null
    private lateinit var repository: McpRepository
    private lateinit var prefs: PreferencesStore
    private var locationActive: Boolean = false
    @Volatile private var stoppedByUser: Boolean = false

    override fun onCreate() {
        super.onCreate()
        repository = McpRepository(applicationContext)
        prefs = PreferencesStore(applicationContext)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stoppedByUser = true
                cancelScheduledRestart(applicationContext)
                handleStopFromNotification()
                return START_NOT_STICKY
            }

            ACTION_PROCESS_COMMAND -> {
                stoppedByUser = false
                val cmdId = intent.getStringExtra(EXTRA_COMMAND_ID)
                if (intent.hasExtra(EXTRA_LOCATION_ACTIVE)) {
                    locationActive = intent.getBooleanExtra(EXTRA_LOCATION_ACTIVE, false)
                }
                if (!promoteToForegroundSafe(includeLocation = locationActive)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!cmdId.isNullOrBlank()) {
                    serviceScope.launch {
                        val deviceId = prefs.getOrCreateDeviceId()
                        val locEnabled = prefs.isLocationToolEnabled()
                        if (locEnabled != locationActive) {
                            locationActive = locEnabled
                            promoteToForegroundSafe(includeLocation = locEnabled)
                        }
                        repository.claimAndProcessCommand(applicationContext, deviceId, cmdId)
                    }
                }
                ensureCommandListener()
                ensureHeartbeat()
                return START_STICKY
            }

            else -> {
                stoppedByUser = false
                if (intent?.hasExtra(EXTRA_LOCATION_ACTIVE) == true) {
                    locationActive = intent.getBooleanExtra(EXTRA_LOCATION_ACTIVE, false)
                }
                if (!promoteToForegroundSafe(includeLocation = locationActive)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    val locEnabled = prefs.isLocationToolEnabled()
                    if (locEnabled != locationActive) {
                        locationActive = locEnabled
                        promoteToForegroundSafe(includeLocation = locEnabled)
                    }
                }
                ensureCommandListener()
                ensureHeartbeat()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (stoppedByUser) return
        // Schedule a quick restart so swiping the app out of Recents does not kill the bridge.
        serviceScope.launch {
            if (prefs.isAccessEnabled() && Firebase.auth.currentUser != null) {
                scheduleRestart(applicationContext, prefs.isLocationToolEnabled(), delayMs = 2_000L)
            }
        }
    }

    private fun promoteToForegroundSafe(includeLocation: Boolean): Boolean {
        return try {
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
            true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to promote McpAgentService to foreground: ${e.message}")
            false
        }
    }

    private fun ensureCommandListener() {
        if (commandListenerJob?.isActive == true) return
        commandListenerJob = serviceScope.launch {
            var uid = Firebase.auth.currentUser?.uid
            var attempts = 0
            while (uid == null && attempts < 10 && isActive) {
                delay(1_000L)
                uid = Firebase.auth.currentUser?.uid
                attempts++
            }
            if (uid == null) {
                Log.w(TAG, "No authenticated user after waiting; stopping listener")
                stopSelf()
                return@launch
            }
            val deviceId = prefs.getOrCreateDeviceId()
            repository.sweepExpiredResults(uid)
            while (isActive && !stoppedByUser) {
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
                if (!stoppedByUser && isActive) {
                    delay(5_000L)
                }
            }
        }
    }

    private fun ensureHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            val deviceId = prefs.getOrCreateDeviceId()
            while (isActive && !stoppedByUser) {
                delay(HEARTBEAT_INTERVAL_MS)
                if (Firebase.auth.currentUser != null && prefs.isAccessEnabled()) {
                    repository.touchLastSeen(deviceId)
                }
            }
        }
    }

    private fun handleStopFromNotification() {
        serviceScope.launch {
            try {
                prefs.saveAccessEnabled(false)
                if (Firebase.auth.currentUser != null) {
                    val deviceId = prefs.getOrCreateDeviceId()
                    repository.updateAccessEnabled(deviceId, false)
                    repository.recordActivity("You", "access", "CANCELLED", "Stopped from notification")
                }
            } finally {
                heartbeatJob?.cancel()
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
        heartbeatJob?.cancel()
        commandListenerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "McpAgentService"
        private const val CHANNEL_ID = "phone_mcp_agent_active"
        private const val NOTIFICATION_ID = 4101
        private const val RESTART_REQUEST_CODE = 4102
        private const val HEARTBEAT_INTERVAL_MS = 5 * 60 * 1000L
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
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Deferred start (OS background restriction): ${e.message}")
            }
        }

        fun stop(context: Context) {
            cancelScheduledRestart(context)
            context.stopService(Intent(context, McpAgentService::class.java))
        }

        fun processCommand(context: Context, commandId: String) {
            val intent = Intent(context, McpAgentService::class.java).apply {
                action = ACTION_PROCESS_COMMAND
                putExtra(EXTRA_COMMAND_ID, commandId)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start command foreground service: ${e.message}")
            }
        }

        fun scheduleRestart(context: Context, includeLocation: Boolean, delayMs: Long = 2_000L) {
            val intent = Intent(context, McpAgentService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_LOCATION_ACTIVE, includeLocation)
            }
            val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    RESTART_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                PendingIntent.getService(
                    context,
                    RESTART_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pending,
            )
        }

        fun cancelScheduledRestart(context: Context) {
            val intent = Intent(context, McpAgentService::class.java).apply {
                action = ACTION_START
            }
            val flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, RESTART_REQUEST_CODE, intent, flags)
            } else {
                PendingIntent.getService(context, RESTART_REQUEST_CODE, intent, flags)
            }
            if (pending != null) {
                context.getSystemService(AlarmManager::class.java)?.cancel(pending)
                pending.cancel()
            }
        }
    }
}
