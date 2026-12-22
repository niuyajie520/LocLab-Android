package com.loclab.freelocation.engine

import android.app.AppOpsManager
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.util.GeoMath

class NoRootMockEngine(
    private val prefs: LocLabPrefs
) : MockEngine {

    override val mode: RunMode = RunMode.NOROOT

    private var locationManager: LocationManager? = null
    private val activeProviders = mutableListOf<String>()
    // Pre-allocated Location objects reused per tick to avoid GC churn.
    private val reusableLocations = HashMap<String, Location>(3)
    private val drift = GeoMath.CorrelatedDrift()

    override fun isMockLocationAvailable(context: Context): Boolean = isMockLocationPermitted(context)

    override fun startLocationMock(context: Context, initial: MockLocationItem): EngineResult {
        val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return EngineResult.Error("NO_LM", "LocationManager unavailable")
        locationManager = lm

        if (!isMockLocationPermitted(context)) {
            return EngineResult.Error(
                "MOCK_PERMISSION_DENIED",
                "Select LocLab in Developer Options"
            )
        }

        val providers = if (prefs.allowGpsSearchNoRoot) {
            listOf(LocationManager.NETWORK_PROVIDER, FUSED_PROVIDER)
        } else {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, FUSED_PROVIDER)
        }

        stopLocationMock()
        var registeredCount = 0
        var lastError: String? = null
        for (provider in providers) {
            try {
                try {
                    lm.removeTestProvider(provider)
                } catch (_: Throwable) {
                }
                addProvider(lm, provider)
                lm.setTestProviderEnabled(provider, true)
                activeProviders += provider
                reusableLocations[provider] = Location(provider)
                registeredCount++
            } catch (t: SecurityException) {
                lastError = t.message ?: "Permission denied for $provider"
            } catch (t: Throwable) {
                lastError = t.message ?: "Failed registering $provider"
            }
        }

        if (registeredCount == 0) {
            return EngineResult.Error("REGISTER_FAILED", lastError ?: "Failed to register provider")
        }

        updateLocation(initial, speedMps = 0f, bearingDeg = 0f)
        return EngineResult.Ok
    }

    @Suppress("DEPRECATION")
    private fun addProvider(lm: LocationManager, provider: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val props = ProviderProperties.Builder()
                .setHasNetworkRequirement(false)
                .setHasSatelliteRequirement(false)
                .setHasCellRequirement(false)
                .setHasMonetaryCost(false)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build()
            lm.addTestProvider(provider, props)
        } else {
            lm.addTestProvider(
                provider,
                false, false, false, false,
                true, true, true,
                android.location.provider.ProviderProperties.POWER_USAGE_LOW,
                android.location.provider.ProviderProperties.ACCURACY_FINE
            )
        }
    }

    override fun updateLocationImmediate(item: MockLocationItem, speedMps: Float, bearingDeg: Float): EngineResult {
        drift.reset()
        return updateLocation(item, speedMps, bearingDeg)
    }

    override fun updateLocation(item: MockLocationItem, speedMps: Float, bearingDeg: Float): EngineResult {
        val lm = locationManager ?: return EngineResult.Error("NOT_STARTED", "Engine not started")
        if (activeProviders.isEmpty()) return EngineResult.Error("NO_PROVIDERS", "No active providers")

        val baseAcc = prefs.mockGpsAccuracy.coerceAtLeast(0.5f)
        var lat = item.latitude
        var lng = item.longitude
        if (prefs.mockGpsDrift) {
            val (dLat, dLng) = drift.nextOffsetLatLng(lat, baseAcc.toDouble().coerceAtMost(8.0))
            lat += dLat
            lng += dLng
        }

        val now = System.currentTimeMillis()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos()
        var pushed = 0
        for (provider in activeProviders) {
            val loc = reusableLocations.getOrPut(provider) { Location(provider) }
            loc.latitude = lat
            loc.longitude = lng
            loc.altitude = item.altitude
            loc.accuracy = baseAcc
            loc.speed = speedMps
            loc.bearing = bearingDeg
            loc.time = now
            loc.elapsedRealtimeNanos = elapsedNanos
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                loc.verticalAccuracyMeters = if (item.altitude != 0.0) (baseAcc * 1.5f).coerceAtLeast(2f) else baseAcc
                loc.speedAccuracyMetersPerSecond = 0.2f
                loc.bearingAccuracyDegrees = 1.0f
            }
            try {
                lm.setTestProviderLocation(provider, loc)
                pushed++
            } catch (_: Throwable) {
            }
        }
        return if (pushed > 0) EngineResult.Ok else EngineResult.Error("PUSH_FAILED", "Failed updating location")
    }

    override fun stopLocationMock(): EngineResult {
        val lm = locationManager
        if (lm != null) {
            for (provider in activeProviders.toList()) {
                try {
                    lm.setTestProviderEnabled(provider, false)
                } catch (_: Throwable) {
                }
                try {
                    lm.removeTestProvider(provider)
                } catch (_: Throwable) {
                }
            }
        }
        activeProviders.clear()
        reusableLocations.clear()
        drift.reset()
        return EngineResult.Ok
    }

    override fun startWifiMock(context: Context, wifi: MockWifiItem): EngineResult =
        EngineResult.Error("ROOT_REQUIRED", "Requires ROOT mode")

    override fun stopWifiMock(context: Context): EngineResult = EngineResult.Ok

    override fun updateTargetedPackages(context: Context, packages: List<String>): EngineResult =
        EngineResult.Error("ROOT_REQUIRED", "Requires ROOT mode")

    companion object {
        const val FUSED_PROVIDER = "fused"

        @Suppress("DEPRECATION")
        fun isMockLocationPermitted(context: Context): Boolean {
            return try {
                val appOps = context.applicationContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                val mode = if (appOps != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        appOps.unsafeCheckOpNoThrow(
                            AppOpsManager.OPSTR_MOCK_LOCATION,
                            Process.myUid(),
                            context.packageName
                        )
                    } else {
                        appOps.checkOpNoThrow(
                            AppOpsManager.OPSTR_MOCK_LOCATION,
                            Process.myUid(),
                            context.packageName
                        )
                    }
                } else {
                    AppOpsManager.MODE_ERRORED
                }
                if (mode == AppOpsManager.MODE_ALLOWED) return true

                val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                    ?: return false
                val probe = "loclab_probe"
                try {
                    lm.removeTestProvider(probe)
                } catch (_: Throwable) {
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    lm.addTestProvider(probe, ProviderProperties.Builder().build())
                } else {
                    lm.addTestProvider(
                        probe, false, false, false, false, false, false, false,
                        android.location.provider.ProviderProperties.POWER_USAGE_LOW, android.location.provider.ProviderProperties.ACCURACY_COARSE
                    )
                }
                lm.removeTestProvider(probe)
                true
            } catch (_: Throwable) {
                false
            }
        }

        @Suppress("DEPRECATION")
        fun hasUsageAccess(context: Context): Boolean {
            return try {
                val appOps = context.applicationContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                    ?: return false
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    appOps.unsafeCheckOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        context.packageName
                    )
                } else {
                    appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS,
                        Process.myUid(),
                        context.packageName
                    )
                }
                mode == AppOpsManager.MODE_ALLOWED
            } catch (_: Throwable) {
                false
            }
        }
    }
}
