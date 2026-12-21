package com.loclab.freelocation.engine

import android.content.Context
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.store.LocLabDatabase
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.util.CellTowerSynthesizer
import com.loclab.freelocation.xposed.LocLabXposedStatus
import org.json.JSONArray
import org.json.JSONObject

object RootHookBridge {

    @Volatile
    private var lastPayloadHash: Int = 0

    fun buildConfigJson(
        prefs: LocLabPrefs,
        db: LocLabDatabase,
        locationMocking: Boolean,
        currentLocation: MockLocationItem?,
        speedMps: Float,
        bearingDeg: Float,
        wifiMocking: Boolean,
        mockWifi: MockWifiItem?,
        stepsActive: Boolean
    ): String {
        val root = JSONObject()
        root.put("schema", "loclab-root-bridge-v1")
        root.put("mode", "root")
        root.put("xposedCompat", prefs.xposedCompat)
        root.put("x86AbiRoot", prefs.x86AbiRoot)
        root.put("mockGpsSignal", prefs.mockGpsSignalRoot)
        root.put("mockSim", prefs.mockSimRoot)
        root.put("stepsDailyReset", prefs.stepsDailyReset)
        root.put("stepsActive", stepsActive)
        root.put("mockSteps", prefs.dailyStepsCount)
        root.put("cellsMockEnabled", prefs.cellsEnabled)
        root.put("chinaCellCarrier", prefs.chinaCellCarrier)
        root.put("intervalMs", prefs.mockIntervalMs)
        root.put("accuracy", prefs.mockGpsAccuracy.toDouble())
        root.put("drift", prefs.mockGpsDrift)

        val cellCluster = if (currentLocation != null && prefs.cellsEnabled) {
            CellTowerSynthesizer.synthesizeCluster(
                currentLocation.latitude,
                currentLocation.longitude,
                prefs.chinaCellCarrier
            )
        } else {
            emptyList()
        }
        if (cellCluster.isNotEmpty()) {
            val s = cellCluster.first()
            val cellObj = JSONObject().apply {
                put("mcc", s.mcc)
                put("mnc", s.mnc)
                put("mncStr", s.mncString)
                put("iso", s.countryIso)
                put("op", s.operatorName)
                put("tac", s.tac)
                put("ci", s.ci)
                put("pci", s.pci)
                put("earfcn", s.earfcn)
                put("band", s.band)
                put("rsrp", s.rsrpDbm)
                put("rsrq", s.rsrqDb)
                put("ta", s.timingAdvance)
                put("neighbors", CellTowerSynthesizer.encodeNeighbors(cellCluster))
            }
            root.put("cell", cellObj)
        }

        val locObj = JSONObject()
        locObj.put("active", locationMocking)
        if (currentLocation != null) {
            locObj.put("lat", currentLocation.latitude)
            locObj.put("lng", currentLocation.longitude)
            locObj.put("alt", currentLocation.altitude)
            locObj.put("speed", speedMps.toDouble())
            locObj.put("bearing", bearingDeg.toDouble())
            locObj.put("name", currentLocation.name)
        }
        root.put("location", locObj)

        val wifiObj = JSONObject()
        wifiObj.put("active", wifiMocking)
        if (mockWifi != null) {
            wifiObj.put("ssid", mockWifi.ssid)
            wifiObj.put("bssid", mockWifi.bssid)
            wifiObj.put("frequency", mockWifi.frequency)
            wifiObj.put("level", mockWifi.level)
            wifiObj.put("capabilities", mockWifi.capabilities)
        }
        root.put("wifi", wifiObj)

        val pkgs = JSONArray()
        db.getTargetApps().forEach { pkgs.put(it.packageName) }
        root.put("targetedPackages", pkgs)

        return root.toString(2)
    }

    @Suppress("DEPRECATION")
    fun syncStateToRootConfig(
        context: Context? = null,
        prefs: LocLabPrefs,
        db: LocLabDatabase,
        locationMocking: Boolean,
        currentLocation: MockLocationItem?,
        speedMps: Float = 0f,
        bearingDeg: Float = 0f,
        wifiMocking: Boolean = false,
        mockWifi: MockWifiItem? = null,
        stepsActive: Boolean = false,
        forceWrite: Boolean = false,
        writeRootJson: Boolean = true
    ): ShellResult {
        val json = buildConfigJson(
            prefs = prefs,
            db = db,
            locationMocking = locationMocking,
            currentLocation = currentLocation,
            speedMps = speedMps,
            bearingDeg = bearingDeg,
            wifiMocking = wifiMocking,
            mockWifi = mockWifi,
            stepsActive = stepsActive
        )
        val hash = json.hashCode()
        if (!forceWrite && hash == lastPayloadHash) {
            return ShellResult(0, "", "")
        }
        lastPayloadHash = hash

        var wrotePrefs = false
        if (context != null) {
            runCatching {
                val sp = try {
                    context.applicationContext.getSharedPreferences(
                        LocLabXposedStatus.BRIDGE_PREFS_NAME,
                        Context.MODE_WORLD_READABLE
                    )
                } catch (_: SecurityException) {
                    context.applicationContext.getSharedPreferences(
                        LocLabXposedStatus.BRIDGE_PREFS_NAME,
                        Context.MODE_PRIVATE
                    )
                }
                val pkgsCsv = db.getTargetApps().joinToString(",") { it.packageName }
                val cellCluster = if (currentLocation != null && prefs.cellsEnabled) {
                    CellTowerSynthesizer.synthesizeCluster(
                        currentLocation.latitude,
                        currentLocation.longitude,
                        prefs.chinaCellCarrier
                    )
                } else {
                    emptyList()
                }
                val serving = cellCluster.firstOrNull()
                val editor = sp.edit()
                    .putBoolean("loc_active", locationMocking)
                    .putString("lat", (currentLocation?.latitude ?: 0.0).toString())
                    .putString("lng", (currentLocation?.longitude ?: 0.0).toString())
                    .putString("alt", (currentLocation?.altitude ?: 0.0).toString())
                    .putFloat("accuracy", prefs.mockGpsAccuracy)
                    .putFloat("speed", speedMps)
                    .putFloat("bearing", bearingDeg)
                    .putBoolean("wifi_active", wifiMocking)
                    .putString("wifi_ssid", mockWifi?.ssid.orEmpty())
                    .putString("wifi_bssid", mockWifi?.bssid.orEmpty())
                    .putInt("wifi_freq", mockWifi?.frequency ?: 2437)
                    .putInt("wifi_level", mockWifi?.level ?: -55)
                    .putBoolean("mock_gps_signal", prefs.mockGpsSignalRoot)
                    .putBoolean("mock_sim", prefs.mockSimRoot)
                    .putBoolean("cells_enabled", prefs.cellsEnabled)
                    .putBoolean("steps_active", stepsActive)
                    .putLong("mock_steps", prefs.dailyStepsCount)
                    .putString("targeted_packages", pkgsCsv)
                if (serving != null) {
                    editor.putInt("cell_mcc", serving.mcc)
                        .putInt("cell_mnc", serving.mnc)
                        .putString("cell_mnc_str", serving.mncString)
                        .putString("cell_iso", serving.countryIso)
                        .putString("cell_op", serving.operatorName)
                        .putInt("cell_tac", serving.tac)
                        .putInt("cell_ci", serving.ci)
                        .putInt("cell_pci", serving.pci)
                        .putInt("cell_earfcn", serving.earfcn)
                        .putInt("cell_band", serving.band)
                        .putInt("cell_rsrp", serving.rsrpDbm)
                        .putInt("cell_rsrq", serving.rsrqDb)
                        .putInt("cell_ta", serving.timingAdvance)
                        .putString("cell_neighbors", CellTowerSynthesizer.encodeNeighbors(cellCluster))
                } else {
                    editor.putInt("cell_mcc", 0)
                        .putString("cell_neighbors", "")
                }
                wrotePrefs = editor.commit()
            }
        }

        if (!writeRootJson) {
            return if (wrotePrefs) ShellResult(0, "", "") else ShellResult(-1, "", "XSharedPreferences write failed")
        }
        return RootShell.writeRootConfig(json)
    }

    fun resetHash() {
        lastPayloadHash = 0
    }
}

class RootMockEngine(
    private val appContext: Context,
    private val prefs: LocLabPrefs,
    private val db: LocLabDatabase
) : MockEngine {

    override val mode: RunMode = RunMode.ROOT

    private val providerFallback = NoRootMockEngine(prefs)
    private var switchedSelinuxToPermissive = false
    private var activePureLspMode = false
    @Volatile private var isLocationActive = false
    private var lastLocation: MockLocationItem? = null
    private var wifiActive = false
    private var activeWifi: MockWifiItem? = null
    private var lastConfigSyncMs = 0L

    private fun isPureLspActive(): Boolean =
        prefs.pureLspStealth && LocLabXposedStatus.isModuleActive()

    override fun isMockLocationAvailable(context: Context): Boolean =
        isPureLspActive() || RootShell.detectEnvironment().hasRootAccess

    override fun startLocationMock(context: Context, initial: MockLocationItem): EngineResult {
        val pureLsp = isPureLspActive()
        if (!pureLsp) {
            val env = RootShell.detectEnvironment()
            if (!env.hasRootAccess) {
                return EngineResult.Error("ROOT_UNAVAILABLE", "No su access detected")
            }
            RootShell.grantAllAppOpsViaRoot(context.packageName)
            if (env.selinuxMode.equals("Enforcing", ignoreCase = true)) {
                if (RootShell.setSelinuxPermissive().isSuccess) {
                    switchedSelinuxToPermissive = true
                }
            }
        }

        activePureLspMode = pureLsp
        isLocationActive = true
        lastLocation = initial
        RootHookBridge.syncStateToRootConfig(
            context = context,
            prefs = prefs,
            db = db,
            locationMocking = true,
            currentLocation = initial,
            wifiMocking = wifiActive,
            mockWifi = activeWifi,
            forceWrite = true,
            writeRootJson = !pureLsp
        )
        lastConfigSyncMs = System.currentTimeMillis()

        if (!pureLsp) {
            providerFallback.startLocationMock(context, initial)
        }
        return EngineResult.Ok
    }

    override fun updateLocation(item: MockLocationItem, speedMps: Float, bearingDeg: Float): EngineResult {
        lastLocation = item
        val now = System.currentTimeMillis()
        val syncInterval = if (activePureLspMode) 250L else 450L
        if (now - lastConfigSyncMs >= syncInterval) {
            RootHookBridge.syncStateToRootConfig(
                context = appContext,
                prefs = prefs,
                db = db,
                locationMocking = true,
                currentLocation = item,
                speedMps = speedMps,
                bearingDeg = bearingDeg,
                wifiMocking = wifiActive,
                mockWifi = activeWifi,
                stepsActive = speedMps > 0.1f,
                writeRootJson = !activePureLspMode
            )
            lastConfigSyncMs = now
        }
        if (!activePureLspMode) {
            providerFallback.updateLocation(item, speedMps, bearingDeg)
        }
        return EngineResult.Ok
    }

    override fun stopLocationMock(): EngineResult {
        providerFallback.stopLocationMock()
        val writeJson = !activePureLspMode
        activePureLspMode = false
        isLocationActive = false
        RootHookBridge.syncStateToRootConfig(
            context = appContext,
            prefs = prefs,
            db = db,
            locationMocking = false,
            currentLocation = lastLocation,
            wifiMocking = wifiActive,
            mockWifi = activeWifi,
            stepsActive = false,
            forceWrite = true,
            writeRootJson = writeJson
        )
        if (switchedSelinuxToPermissive && prefs.selinuxAutoEnforcing) {
            RootShell.restoreSelinuxEnforcing()
            switchedSelinuxToPermissive = false
        }
        return EngineResult.Ok
    }

    override fun startWifiMock(context: Context, wifi: MockWifiItem): EngineResult {
        val pureLsp = isPureLspActive()
        if (!pureLsp && !RootShell.detectEnvironment().hasRootAccess) {
            return EngineResult.Error("ROOT_UNAVAILABLE", "Requires ROOT mode")
        }
        wifiActive = true
        activeWifi = wifi
        val res = RootHookBridge.syncStateToRootConfig(
            context = context,
            prefs = prefs,
            db = db,
            locationMocking = isLocationActive,
            currentLocation = lastLocation,
            wifiMocking = true,
            mockWifi = wifi,
            forceWrite = true,
            writeRootJson = !pureLsp
        )
        return if (res.isSuccess) EngineResult.Ok else EngineResult.Error("ROOT_CFG_WRITE_FAIL", res.stderr)
    }

    override fun stopWifiMock(context: Context): EngineResult {
        wifiActive = false
        activeWifi = null
        val pureLsp = isPureLspActive()
        if (pureLsp || RootShell.detectEnvironment().hasRootAccess) {
            RootHookBridge.syncStateToRootConfig(
                context = context,
                prefs = prefs,
                db = db,
                locationMocking = isLocationActive,
                currentLocation = lastLocation,
                wifiMocking = false,
                mockWifi = null,
                forceWrite = true,
                writeRootJson = !pureLsp
            )
        }
        return EngineResult.Ok
    }

    override fun updateTargetedPackages(context: Context, packages: List<String>): EngineResult {
        val pureLsp = isPureLspActive()
        if (!pureLsp && !RootShell.detectEnvironment().hasRootAccess) {
            return EngineResult.Error("ROOT_UNAVAILABLE", "Requires ROOT mode")
        }
        val res = RootHookBridge.syncStateToRootConfig(
            context = context,
            prefs = prefs,
            db = db,
            locationMocking = isLocationActive,
            currentLocation = lastLocation,
            wifiMocking = wifiActive,
            mockWifi = activeWifi,
            forceWrite = true,
            writeRootJson = !pureLsp
        )
        return if (res.isSuccess) EngineResult.Ok else EngineResult.Error("ROOT_CFG_WRITE_FAIL", res.stderr)
    }

    fun syncFlagsOnly() {
        val pureLsp = isPureLspActive()
        if (!pureLsp && !RootShell.detectEnvironment().hasRootAccess) return
        RootHookBridge.syncStateToRootConfig(
            context = appContext,
            prefs = prefs,
            db = db,
            locationMocking = isLocationActive,
            currentLocation = lastLocation,
            wifiMocking = wifiActive,
            mockWifi = activeWifi,
            forceWrite = true,
            writeRootJson = !pureLsp
        )
    }
}
