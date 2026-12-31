package com.example.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.max

object LocationToolExecutor {

    private const val FRESH_FIX_TIMEOUT_MS = 12_000L

    fun hasAnyLocationPermission(context: Context): Boolean =
        hasFineLocation(context) || hasCoarseLocation(context)

    fun hasFineLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCoarseLocation(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun getLocation(context: Context, args: Map<String, Any?>): ToolExecutionResult {
        if (!hasAnyLocationPermission(context)) {
            return ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Location permission (ACCESS_COARSE_LOCATION or ACCESS_FINE_LOCATION) is not granted on this phone.",
                outcome = "DENIED",
                activityDetail = "Blocked: location permission missing",
            )
        }

        val maxAgeSeconds = ((args["maxAgeSeconds"] as? Number)?.toLong() ?: 120L).coerceIn(0L, 3600L)
        val highAccuracyRequested = (args["highAccuracy"] as? Boolean) ?: false
        val fineGranted = hasFineLocation(context)

        val manager = context.getSystemService(LocationManager::class.java)
            ?: return ToolExecutionResult.Failure(
                errorCode = "LOCATION_UNAVAILABLE",
                errorMessage = "Android LocationManager service is unavailable on this device.",
                activityDetail = "Location service missing",
            )

        val gpsEnabled = runCatching { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        val netEnabled = runCatching { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)

        val preferredProvider = when {
            highAccuracyRequested && fineGranted && gpsEnabled -> LocationManager.GPS_PROVIDER
            netEnabled -> LocationManager.NETWORK_PROVIDER
            fineGranted && gpsEnabled -> LocationManager.GPS_PROVIDER
            else -> null
        }

        if (preferredProvider == null) {
            return ToolExecutionResult.Failure(
                errorCode = "LOCATION_DISABLED",
                errorMessage = "Location services are turned off on the phone. Enable GPS or Network location and retry.",
                activityDetail = "Location providers disabled",
            )
        }

        return try {
            val freshFix = withTimeoutOrNull(FRESH_FIX_TIMEOUT_MS) {
                requestSingleLocation(context, manager, preferredProvider)
            }

            val finalLocation: Location?
            val source: String
            if (freshFix != null) {
                finalLocation = freshFix
                source = "fresh_fix"
            } else {
                finalLocation = getBestLastKnownLocation(manager, fineGranted)
                source = "last_known"
            }

            if (finalLocation == null) {
                return ToolExecutionResult.Failure(
                    errorCode = "LOCATION_UNAVAILABLE",
                    errorMessage = "Unable to acquire a location fix within 12 seconds and no cached fix is available.",
                    activityDetail = "No location fix available",
                )
            }

            val nowMs = System.currentTimeMillis()
            val fixMs = finalLocation.time.takeIf { it > 0L } ?: nowMs
            val ageSeconds = max(0L, (nowMs - fixMs) / 1000L)
            val isStale = ageSeconds > maxAgeSeconds
            val accuracyMeters = if (finalLocation.hasAccuracy()) finalLocation.accuracy.toDouble() else null
            val stalenessNote = when {
                source == "last_known" && isStale ->
                    "STALE: Could not acquire a fresh fix; returning last known fix (${ageSeconds}s old, exceeds maxAgeSeconds=${maxAgeSeconds}s)."
                isStale ->
                    "STALE: Fix is ${ageSeconds}s old (exceeds maxAgeSeconds=${maxAgeSeconds}s)."
                source == "last_known" ->
                    "Fresh request timed out; returning recent cached fix (${ageSeconds}s old)."
                else ->
                    "Fresh fix acquired (${ageSeconds}s old)."
            }

            val data = linkedMapOf<String, Any?>(
                "latitude" to finalLocation.latitude,
                "longitude" to finalLocation.longitude,
                "accuracyMeters" to accuracyMeters,
                "altitudeMeters" to if (finalLocation.hasAltitude()) finalLocation.altitude else null,
                "provider" to (finalLocation.provider ?: preferredProvider),
                "source" to source,
                "precisionMode" to if (fineGranted) "fine" else "coarse",
                "fixTimestampIso" to IsoTime.formatMillisUtc(fixMs),
                "queriedAtIso" to IsoTime.nowUtc(),
                "ageSeconds" to ageSeconds,
                "maxAgeSeconds" to maxAgeSeconds,
                "isStale" to isStale,
                "stalenessNote" to stalenessNote,
            )

            ToolExecutionResult.Success(
                data = data,
                activityDetail = if (isStale) {
                    "Returned stale ${finalLocation.provider ?: preferredProvider} fix (${ageSeconds}s old)"
                } else {
                    "Returned ${finalLocation.provider ?: preferredProvider} fix (±${accuracyMeters?.toInt() ?: "?"}m)"
                },
            )
        } catch (e: SecurityException) {
            ToolExecutionResult.Failure(
                errorCode = "PERMISSION_MISSING",
                errorMessage = "Location permission was denied by the OS: ${e.message}",
                outcome = "DENIED",
                activityDetail = "OS denied location access",
            )
        } catch (e: Exception) {
            ToolExecutionResult.Failure(
                errorCode = "LOCATION_ERROR",
                errorMessage = "Failed to get location: ${e.message}",
                activityDetail = "Location request failed",
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestSingleLocation(
        context: Context,
        manager: LocationManager,
        provider: String,
    ): Location? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    manager.getCurrentLocation(
                        provider,
                        signal,
                        ContextCompat.getMainExecutor(context),
                    ) { location ->
                        if (cont.isActive) cont.resume(location)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        runCatching { manager.removeUpdates(this) }
                        if (cont.isActive) cont.resume(location)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                cont.invokeOnCancellation {
                    runCatching { manager.removeUpdates(listener) }
                }
                try {
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(manager: LocationManager, fineGranted: Boolean): Location? {
        val providers = buildList {
            if (fineGranted) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        return providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }
    }
}
