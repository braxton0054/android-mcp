package com.example.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.example.data.PreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedNotification(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val isOngoing: Boolean,
)

/**
 * NotificationListenerService that captures ONLY notifications from user allow-listed packages.
 * Disallowed apps are ignored immediately on arrival and never stored in memory.
 */
class McpNotificationListenerService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var allowedPackages: Set<String> = emptySet()

    override fun onCreate() {
        super.onCreate()
        val prefs = PreferencesStore(applicationContext)
        scope.launch {
            prefs.allowedNotificationPackagesFlow.collect { set ->
                allowedPackages = set
                // Purge any buffered entries from packages removed from the allow list
                recentBuffer.removeAll { it.packageName !in set }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        scope.launch {
            val allowed = PreferencesStore(applicationContext).getAllowedNotificationPackages()
            allowedPackages = allowed
            if (allowed.isNotEmpty()) {
                runCatching { activeNotifications }.getOrNull()?.forEach { sbn ->
                    captureIfAllowed(sbn, allowed)
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        captureIfAllowed(sbn, allowedPackages)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    private fun captureIfAllowed(sbn: StatusBarNotification, allowSet: Set<String>) {
        if (sbn.packageName !in allowSet) return
        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val body = if (bigText.length > text.length) bigText else text
        if (title.isBlank() && body.isBlank()) return

        val appLabel = runCatching {
            val appInfo = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        }.getOrDefault(sbn.packageName)

        val item = CapturedNotification(
            key = "${sbn.key}_${sbn.postTime}",
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = body,
            postedAtMs = sbn.postTime,
            isOngoing = sbn.isOngoing,
        )
        recentBuffer.add(0, item)
        while (recentBuffer.size > MAX_BUFFER_SIZE) {
            recentBuffer.removeAt(recentBuffer.lastIndex)
        }
    }

    companion object {
        private const val MAX_BUFFER_SIZE = 250
        @Volatile
        private var instance: McpNotificationListenerService? = null
        private val recentBuffer = CopyOnWriteArrayList<CapturedNotification>()

        fun isEnabled(context: Context): Boolean {
            return NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }

        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun snapshotForAllowed(context: Context, allowedPackages: Set<String>): List<CapturedNotification> {
            if (allowedPackages.isEmpty()) return emptyList()
            val merged = linkedMapOf<String, CapturedNotification>()

            // Include live active notifications from the connected listener first
            val svc = instance
            if (svc != null) {
                runCatching { svc.activeNotifications }.getOrNull()?.forEach { sbn ->
                    if (sbn.packageName !in allowedPackages) return@forEach
                    val extras = sbn.notification.extras
                    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
                    val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
                    val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
                    val body = if (bigText.length > text.length) bigText else text
                    if (title.isBlank() && body.isBlank()) return@forEach
                    val appLabel = runCatching {
                        val info = context.packageManager.getApplicationInfo(sbn.packageName, 0)
                        context.packageManager.getApplicationLabel(info).toString()
                    }.getOrDefault(sbn.packageName)
                    val key = "${sbn.key}_${sbn.postTime}"
                    merged[key] = CapturedNotification(
                        key = key,
                        packageName = sbn.packageName,
                        appLabel = appLabel,
                        title = title,
                        text = body,
                        postedAtMs = sbn.postTime,
                        isOngoing = sbn.isOngoing,
                    )
                }
            }

            // Include recent buffer entries from allow-listed packages only
            recentBuffer.forEach { item ->
                if (item.packageName in allowedPackages && item.key !in merged) {
                    merged[item.key] = item
                }
            }

            return merged.values.sortedByDescending { it.postedAtMs }
        }
    }
}
