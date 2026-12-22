package com.loclab.freelocation.engine

import android.content.Context
import com.loclab.freelocation.data.model.EngineSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.data.store.LocLabDatabase
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.run.CampusRunEngine
import com.loclab.freelocation.run.CampusRunSession
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.DiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MockEngineController(
    private val context: Context,
    private val prefs: LocLabPrefs,
    private val db: LocLabDatabase
) {
    private val noRootEngine = NoRootMockEngine(prefs)
    private val rootEngine = RootMockEngine(context.applicationContext, prefs, db)

    private val _snapshot = MutableStateFlow(
        EngineSnapshot(
            activeMode = prefs.runMode ?: RunMode.NOROOT,
            cellsMockEnabled = prefs.cellsEnabled,
            simulatedSteps = prefs.dailyStepsCount
        )
    )
    val snapshot: StateFlow<EngineSnapshot> = _snapshot.asStateFlow()

    @Volatile
    var liveLocation: MockLocationItem? = null
        private set

    @Volatile
    var liveRoute: MockRouteItem? = null
        private set

    private val pendingLock = Any()
    @Volatile
    private var pendingStart: CompletableDeferred<EngineResult>? = null

    internal fun completePendingStart(result: EngineResult) {
        val d = synchronized(pendingLock) {
            val cur = pendingStart
            pendingStart = null
            cur
        }
        d?.complete(result)
    }

    fun deliveryModeSummary(): String = when (prefs.runMode ?: RunMode.NOROOT) {
        RunMode.ROOT -> rootEngine.lastDeliveryMode
        RunMode.NOROOT -> "noroot_provider"
    }

    fun pureLspHookedApps(): Set<String> =
        if (deliveryModeSummary() == "pure_lsp") rootEngine.lastHookedApps else emptySet()

    suspend fun startSingleAndAwait(item: MockLocationItem, timeoutMs: Long = 10_000L): EngineResult {
        val deferred = CompletableDeferred<EngineResult>()
        synchronized(pendingLock) {
            pendingStart?.complete(EngineResult.Error("SUPERSEDED", "Replaced by a newer start request"))
            pendingStart = deferred
        }
        startSingleLocation(item)
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: run {
                synchronized(pendingLock) { if (pendingStart === deferred) pendingStart = null }
                EngineResult.Error("START_TIMEOUT", "Mock service did not confirm start in time")
            }
    }

    suspend fun startRouteAndAwait(route: MockRouteItem, timeoutMs: Long = 10_000L): EngineResult {
        val deferred = CompletableDeferred<EngineResult>()
        synchronized(pendingLock) {
            pendingStart?.complete(EngineResult.Error("SUPERSEDED", "Replaced by a newer start request"))
            pendingStart = deferred
        }
        startRoute(route)
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: run {
                synchronized(pendingLock) { if (pendingStart === deferred) pendingStart = null }
                EngineResult.Error("START_TIMEOUT", "Mock service did not confirm start in time")
            }
    }

    init {
        // Hydrate targeted count off the main thread
        AppDispatchers.appScope.launch {
            val count = db.getTargetApps().size
            _snapshot.update { it.copy(targetedPackagesCount = count) }
        }
    }

    fun activeEngine(): MockEngine = when (prefs.runMode ?: RunMode.NOROOT) {
        RunMode.ROOT -> rootEngine
        RunMode.NOROOT -> noRootEngine
    }

    fun setRunMode(mode: RunMode) {
        prefs.runMode = mode
        _snapshot.update { it.copy(activeMode = mode) }
    }

    fun setCellsEnabled(enabled: Boolean) {
        prefs.cellsEnabled = enabled
        _snapshot.update { it.copy(cellsMockEnabled = enabled) }
        if ((prefs.runMode ?: RunMode.NOROOT) == RunMode.ROOT) {
            AppDispatchers.appScope.launch { rootEngine.syncFlagsOnly() }
        }
    }

    fun onCellConfigChanged() {
        if ((prefs.runMode ?: RunMode.NOROOT) == RunMode.ROOT) {
            AppDispatchers.appScope.launch { rootEngine.syncFlagsOnly() }
        }
    }

    fun refreshTargetedCount() {
        AppDispatchers.appScope.launch {
            val list = db.getTargetApps()
            _snapshot.update { it.copy(targetedPackagesCount = list.size) }
            if ((prefs.runMode ?: RunMode.NOROOT) == RunMode.ROOT) {
                rootEngine.updateTargetedPackages(context, list.map { it.packageName })
            }
        }
    }

    fun startSingleLocation(item: MockLocationItem) {
        liveLocation = item
        liveRoute = null
        prefs.lastActiveKind = "single"
        prefs.lastActiveLat = item.latitude.toString()
        prefs.lastActiveLng = item.longitude.toString()
        prefs.lastActiveAlt = item.altitude.toString()
        prefs.lastActiveName = item.name
        runCatching { MockLocationService.startSingle(context, item) }
            .onFailure { e ->
                val msg = e.message ?: e.javaClass.simpleName
                DiagnosticLogger.log("Controller", "startSingleLocation failed: $msg")
                _snapshot.update { it.copy(isMockingLocation = false, isMockingRoute = false, lastError = msg) }
                completePendingStart(EngineResult.Error("SERVICE_START_FAILED", msg))
            }
    }

    fun startRoute(route: MockRouteItem) {
        liveRoute = route
        prefs.lastActiveKind = "route"
        prefs.lastActiveRouteId = route.id
        runCatching { MockLocationService.startRoute(context, route) }
            .onFailure { e ->
                val msg = e.message ?: e.javaClass.simpleName
                DiagnosticLogger.log("Controller", "startRoute failed: $msg")
                _snapshot.update { it.copy(isMockingLocation = false, isMockingRoute = false, lastError = msg) }
                completePendingStart(EngineResult.Error("SERVICE_START_FAILED", msg))
            }
    }

    /** 校园跑：请求已由 CampusRunSession 放好，这里只记状态并启动服务 */
    fun startCampusRun(route: MockRouteItem) {
        liveRoute = route
        // 校园跑不在进程重启后自动恢复（中途恢复会让里程和步数对不上），停掉即可
        prefs.lastActiveKind = null
        runCatching { MockLocationService.startCampusRun(context) }
            .onFailure { e ->
                val msg = e.message ?: e.javaClass.simpleName
                DiagnosticLogger.log("Controller", "startCampusRun failed: $msg")
                _snapshot.update { it.copy(isMockingLocation = false, isMockingRoute = false, lastError = msg) }
                completePendingStart(EngineResult.Error("SERVICE_START_FAILED", msg))
            }
    }

    fun toggleRoutePause() {
        MockLocationService.togglePause(context)
    }

    fun stopMock() {
        prefs.lastActiveKind = null
        MockLocationService.stop(context)
        JoystickOverlayService.stop(context)
        prefs.joystickEnabled = false
        _snapshot.update {
            it.copy(
                isMockingLocation = false,
                isMockingRoute = false,
                isRoutePaused = false,
                joystickActive = false,
                routeProgress = 0f,
                routeDistanceMeters = 0.0
            )
        }
    }

    fun updateLiveLocationFromJoystick(newLat: Double, newLng: Double, speedMps: Float, bearingDeg: Float) {
        // 校园跑只在暂停时让摇杆接管，跑步中位置由跑步引擎决定
        if (CampusRunSession.isActive && CampusRunSession.live.value?.frame?.phase != CampusRunEngine.Phase.PAUSED) return
        val base = liveLocation ?: _snapshot.value.currentLocation ?: return
        val updated = base.copy(latitude = newLat, longitude = newLng)
        liveLocation = updated
        val stepDelta = ((speedMps * 0.25) / 0.72).toLong()
        val totalSteps = prefs.addSimulatedSteps(stepDelta)
        activeEngine().updateLocation(updated, speedMps, bearingDeg)
        _snapshot.update { it.copy(currentLocation = updated, simulatedSteps = totalSteps) }
    }

    fun startWifiMock(wifi: MockWifiItem): EngineResult {
        val res = activeEngine().startWifiMock(context, wifi)
        if (res is EngineResult.Ok) {
            _snapshot.update { it.copy(isMockingWifi = true, lastError = null) }
        } else if (res is EngineResult.Error) {
            _snapshot.update { it.copy(lastError = res.message) }
        }
        return res
    }

    fun stopWifiMock() {
        activeEngine().stopWifiMock(context)
        _snapshot.update { it.copy(isMockingWifi = false) }
    }

    fun setJoystickActive(active: Boolean) {
        prefs.joystickEnabled = active
        _snapshot.update { it.copy(joystickActive = active) }
        if (active) JoystickOverlayService.start(context) else JoystickOverlayService.stop(context)
    }

    internal fun onServiceStateChanged(
        isMockingLocation: Boolean,
        isMockingRoute: Boolean,
        isRoutePaused: Boolean = false,
        currentLocation: MockLocationItem?,
        activeRouteName: String? = null,
        routeDist: Double = 0.0,
        routeTotal: Double = 0.0,
        routeSpeed: Float = 0f,
        simulatedSteps: Long = prefs.dailyStepsCount,
        error: String? = null
    ) {
        if (currentLocation != null) liveLocation = currentLocation
        val progress = if (routeTotal > 0.0) (routeDist / routeTotal).toFloat().coerceIn(0f, 1f) else 0f
        _snapshot.update {
            it.copy(
                isMockingLocation = isMockingLocation,
                isMockingRoute = isMockingRoute,
                isRoutePaused = isRoutePaused,
                activeMode = prefs.runMode ?: RunMode.NOROOT,
                currentLocation = currentLocation ?: it.currentLocation,
                activeRouteName = activeRouteName,
                routeDistanceMeters = routeDist,
                routeTotalMeters = routeTotal,
                routeProgress = progress,
                routeSpeedMps = routeSpeed,
                simulatedSteps = simulatedSteps,
                lastError = error
            )
        }
    }

    fun updateRootStatus(summary: String) {
        _snapshot.update { it.copy(rootStatusSummary = summary) }
    }

    @Suppress("DEPRECATION")
    fun clearUsageTraces(context: Context) {
        stopMock()
        liveLocation = null
        liveRoute = null
        db.clearTargetApps()
        prefs.clearUsageTraces()
        RootHookBridge.resetHash()
        runCatching {
            val sp = try {
                context.applicationContext.getSharedPreferences(
                    com.loclab.freelocation.xposed.LocLabXposedStatus.BRIDGE_PREFS_NAME,
                    Context.MODE_WORLD_READABLE
                )
            } catch (_: SecurityException) {
                context.applicationContext.getSharedPreferences(
                    com.loclab.freelocation.xposed.LocLabXposedStatus.BRIDGE_PREFS_NAME,
                    Context.MODE_PRIVATE
                )
            }
            sp.edit().clear().commit()
        }
        AppDispatchers.appScope.launch {
            if (RootShell.detectEnvironment().hasRootAccess) {
                RootShell.clearRootConfig()
            }
        }
        _snapshot.update {
            it.copy(
                currentLocation = null,
                activeRouteName = null,
                simulatedSteps = 0L,
                targetedPackagesCount = 0,
                lastError = null
            )
        }
    }

    fun cleanupEnvironment() {
        stopMock()
        noRootEngine.stopLocationMock()
        rootEngine.stopLocationMock()
        RootHookBridge.resetHash()
        DiagnosticLogger.clear(context)
        AppDispatchers.appScope.launch {
            if (RootShell.detectEnvironment().hasRootAccess) {
                RootShell.clearRootConfig()
            }
        }
    }
}
