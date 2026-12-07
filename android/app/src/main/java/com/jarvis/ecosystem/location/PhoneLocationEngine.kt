package com.jarvis.ecosystem.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.jarvis.ecosystem.model.DeviceLocationReport
import com.jarvis.ecosystem.model.LocationStatus
import com.jarvis.ecosystem.security.SecureVault
import java.time.Instant

/**
 * Official root-free Android Location engine using LocationManager (GPS + Network).
 * Persists pause state across restarts and honestly reports PermissionDenied, Paused, Unavailable, or Available.
 */
class PhoneLocationEngine(
    private val context: Context,
    private val deviceId: String,
    private val deviceName: String,
    private val vault: SecureVault? = null
) {
    var isLocationSharingPaused: Boolean
        get() = vault?.isLocationSharingPaused() ?: _fallbackPaused
        set(value) {
            _fallbackPaused = value
            vault?.setLocationSharingPaused(value)
        }

    private var _fallbackPaused: Boolean = false
    var lastKnownReport: DeviceLocationReport? = null
        private set

    fun getBatteryInfo(): Pair<Int?, Boolean?> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Pair(null, null)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else null
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return Pair(pct, charging)
    }

    @SuppressLint("MissingPermission")
    fun captureCurrentLocation(): DeviceLocationReport {
        val (batteryPct, isCharging) = getBatteryInfo()

        if (isLocationSharingPaused) {
            return DeviceLocationReport(
                deviceId = deviceId,
                deviceName = deviceName,
                platform = "Android",
                status = LocationStatus.Paused,
                latitude = null,
                longitude = null,
                accuracyMeters = null,
                provider = "UserPaused",
                timestampUtc = Instant.now().toString(),
                batteryPercent = batteryPct,
                isCharging = isCharging,
                note = "Location sharing is paused by the owner."
            )
        }

        val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) {
            return DeviceLocationReport(
                deviceId = deviceId,
                deviceName = deviceName,
                platform = "Android",
                status = LocationStatus.PermissionDenied,
                latitude = null,
                longitude = null,
                accuracyMeters = null,
                provider = "AndroidLocationManager",
                timestampUtc = Instant.now().toString(),
                batteryPercent = batteryPct,
                isCharging = isCharging,
                note = "Grant Location permission in Android settings to share OnePlus 13 location."
            )
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        var best: Location? = null
        for (p in providers) {
            try {
                if (!lm.isProviderEnabled(p)) continue
                val loc = lm.getLastKnownLocation(p) ?: continue
                if (best == null || loc.accuracy < best.accuracy) {
                    best = loc
                }
            } catch (_: Exception) { }
        }

        if (best == null) {
            return DeviceLocationReport(
                deviceId = deviceId,
                deviceName = deviceName,
                platform = "Android",
                status = LocationStatus.Unavailable,
                latitude = null,
                longitude = null,
                accuracyMeters = null,
                provider = "AndroidLocationManager",
                timestampUtc = Instant.now().toString(),
                batteryPercent = batteryPct,
                isCharging = isCharging,
                note = "No GPS/Network fix available yet. Never fabricated."
            )
        }

        val report = DeviceLocationReport(
            deviceId = deviceId,
            deviceName = deviceName,
            platform = "Android",
            status = if (best.accuracy > 250f) LocationStatus.Approximate else LocationStatus.Available,
            latitude = best.latitude,
            longitude = best.longitude,
            accuracyMeters = best.accuracy.toDouble(),
            provider = "Android (${best.provider})",
            timestampUtc = Instant.ofEpochMilli(best.time).toString(),
            batteryPercent = batteryPct,
            isCharging = isCharging,
            note = "Verified Android OS location fix."
        )
        lastKnownReport = report
        return report
    }
}
