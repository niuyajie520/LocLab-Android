package com.loclab.freelocation.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.run.CampusRunEngine
import com.loclab.freelocation.run.CampusRunSession
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.util.AltitudeJitter
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.HumanMotionModel
import com.loclab.freelocation.util.LocaleContext
import java.util.Locale

class MockLocationService : Service() {

    /** 通知文字跟随应用内语言（Android 12 及以下需要手动套一层）。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleContext.wrap(newBase))
    }


    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var activeEngine: MockEngine? = null
    @Volatile private var isRunning = false
    @Volatile private var isRouteMode = false
    @Volatile private var isPaused = false

    private var currentTarget: MockLocationItem? = null
    private var routePoints: List<RoutePoint> = emptyList()
    private var routeTotalMeters: Double = 0.0
    private var routeDistanceMeters: Double = 0.0
    private var routeSpeedMps: Float = 5.0f
    private var routeRepeat: Boolean = false
    private var routeName: String = ""
    private var lastTickMs: Long = 0L
    private var lastNotifUpdateMs: Long = 0L
    private val motionModel = HumanMotionModel()
    /** 校园跑引擎；不为 null 时 tick 走校园跑分支 */
    private var runEngine: CampusRunEngine? = null
    private val altJitter = AltitudeJitter()

    /** 有海拔时加几米缓慢漂移，像真实 GPS 的垂直误差；海拔为 0（未知）时不动。 */
    private fun jitterAlt(alt: Double, dtSec: Double): Double = if (alt == 0.0) 0.0 else alt + altJitter.next(dtSec)

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val app = LocLabApp.from(this@MockLocationService)
            val engine = activeEngine ?: return
            val now = System.currentTimeMillis()
            val dtSec = ((now - lastTickMs).coerceAtLeast(100L)) / 1000.0
            lastTickMs = now

            val run = runEngine
            if (run != null) {
                tickCampusRun(app, engine, run, now, dtSec)
                workerHandler?.postDelayed(this, app.prefs.mockIntervalMs.coerceIn(100L, 1000L))
                return
            }

            if (isRouteMode && routePoints.size >= 2) {
                if (isPaused) {
                    currentTarget?.let { engine.updateLocation(it, speedMps = 0f, bearingDeg = 0f) }
                    workerHandler?.postDelayed(this, app.prefs.mockIntervalMs.coerceIn(100L, 5000L))
                    return
                }

                val peek = GeoMath.interpolateAlongRoute(routePoints, routeDistanceMeters)
                val step = motionModel.nextStep(
                    dtSec = dtSec,
                    distanceAlongMeters = routeDistanceMeters,
                    totalMeters = routeTotalMeters,
                    baseSpeedMps = routeSpeedMps * peek.point.speedFactor,
                    turnAngleDeg = peek.turnAngleDeg,
                    targetBearingDeg = peek.bearingDeg
                )

                routeDistanceMeters += step.advanceMeters
                if (step.stepCountDelta > 0) {
                    app.prefs.addSimulatedSteps(step.stepCountDelta)
                }

                var interp = GeoMath.interpolateAlongRoute(routePoints, routeDistanceMeters)
                if (interp.finished) {
                    if (routeRepeat) {
                        routeDistanceMeters = 0.0
                        interp = GeoMath.interpolateAlongRoute(routePoints, 0.0)
                        motionModel.reset(interp.bearingDeg)
                    } else {
                        routeDistanceMeters = routeTotalMeters
                        val endItem = MockLocationItem(
                            name = routeName,
                            latitude = interp.point.latitude,
                            longitude = interp.point.longitude,
                            altitude = interp.point.altitude
                        )
                        engine.updateLocation(endItem, speedMps = 0f, bearingDeg = step.smoothedBearingDeg)
                        stopInternal(app)
                        stopSelf()
                        return
                    }
                }
                val item = MockLocationItem(
                    name = routeName,
                    latitude = interp.point.latitude,
                    longitude = interp.point.longitude,
                    altitude = jitterAlt(interp.point.altitude, dtSec)
                )
                currentTarget = item
                engine.updateLocation(item, speedMps = step.displaySpeedMps, bearingDeg = step.smoothedBearingDeg)
                app.controller.onServiceStateChanged(
                    isMockingLocation = false,
                    isMockingRoute = true,
                    isRoutePaused = false,
                    currentLocation = item,
                    activeRouteName = routeName,
                    routeDist = routeDistanceMeters,
                    routeTotal = routeTotalMeters,
                    routeSpeed = step.displaySpeedMps,
                    simulatedSteps = app.prefs.dailyStepsCount
                )
                if (now - lastNotifUpdateMs >= 1000L) {
                    lastNotifUpdateMs = now
                    updateNotification(
                        getString(
                            R.string.notif_route_fmt,
                            routeDistanceMeters / 1000.0,
                            routeTotalMeters / 1000.0
                        ),
                        showPause = true
                    )
                }
            } else {
                val target = app.controller.liveLocation ?: currentTarget ?: return
                currentTarget = target
                val sent = if (target.altitude == 0.0) target else target.copy(altitude = jitterAlt(target.altitude, dtSec))
                engine.updateLocation(sent, speedMps = 0f, bearingDeg = 0f)
                app.controller.onServiceStateChanged(
                    isMockingLocation = true,
                    isMockingRoute = false,
                    currentLocation = target
                )
            }

            val interval = app.prefs.mockIntervalMs.coerceIn(100L, 5000L)
            workerHandler?.postDelayed(this, interval)
        }
    }

    /**
     * 校园跑一帧：位置、速度、步数都来自 [CampusRunEngine]；暂停时位置跟摇杆走。
     * 当前段的运动参数放进 [CampusRunSession.spec]，随桥接配置下发给 Hook。
     */
    private fun tickCampusRun(app: LocLabApp, engine: MockEngine, run: CampusRunEngine, now: Long, dtSec: Double) {
        val paused = run.phase == CampusRunEngine.Phase.PAUSED
        val manual = if (paused) app.controller.liveLocation else null
        if (paused) run.syncPausedSteps(app.prefs.dailyStepsCount)
        val f = run.frame(now, manual?.latitude, manual?.longitude)
        CampusRunSession.spec = run.motionSpec(run.plan.syncSensors)
        if (f.totalSteps > app.prefs.dailyStepsCount) app.prefs.dailyStepsCount = f.totalSteps
        isPaused = paused
        val item = MockLocationItem(
            name = routeName,
            latitude = f.lat,
            longitude = f.lng,
            altitude = jitterAlt(f.alt, dtSec)
        )
        currentTarget = item
        engine.updateLocation(item, speedMps = f.speedMps.toFloat(), bearingDeg = f.bearing)
        app.controller.onServiceStateChanged(
            isMockingLocation = false,
            isMockingRoute = true,
            isRoutePaused = paused,
            currentLocation = item,
            activeRouteName = routeName,
            routeDist = f.courseMeters,
            routeTotal = f.targetMeters,
            routeSpeed = f.speedMps.toFloat(),
            simulatedSteps = app.prefs.dailyStepsCount
        )
        CampusRunSession.publish(f)
        if (now - lastNotifUpdateMs >= 1000L) {
            lastNotifUpdateMs = now
            val text = when (f.phase) {
                CampusRunEngine.Phase.FINISHED -> getString(R.string.run_notif_done_fmt, f.courseMeters / 1000.0, f.runSteps)
                CampusRunEngine.Phase.PAUSED -> getString(R.string.notif_route_paused_fmt, f.courseMeters / 1000.0, f.targetMeters / 1000.0)
                else -> getString(R.string.run_notif_fmt, f.courseMeters / 1000.0, f.targetMeters / 1000.0, f.runSteps)
            }
            updateNotification(text, showPause = f.phase != CampusRunEngine.Phase.FINISHED)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val ht = HandlerThread("LocLabMockLoop", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        workerThread = ht
        workerHandler = Handler(ht.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = LocLabApp.from(this)
        if (intent == null) {
            if (!isRunning) {
                when (app.prefs.lastActiveKind) {
                    "route" -> {
                        val r = app.db.getRouteById(app.prefs.lastActiveRouteId)
                        if (r != null) {
                            DiagnosticLogger.log("MockService", "Restoring route after restart: id=${r.id}")
                            startRouteMock(app, r)
                            return START_STICKY
                        }
                    }
                    "single" -> {
                        val lat = app.prefs.lastActiveLat?.toDoubleOrNull()
                        val lng = app.prefs.lastActiveLng?.toDoubleOrNull()
                        val alt = app.prefs.lastActiveAlt?.toDoubleOrNull() ?: 0.0
                        if (lat != null && lng != null && lat.isFinite() && lng.isFinite()) {
                            DiagnosticLogger.log("MockService", "Restoring single location after restart")
                            startSingleMock(
                                app,
                                MockLocationItem(
                                    name = app.prefs.lastActiveName.orEmpty(),
                                    latitude = lat,
                                    longitude = lng,
                                    altitude = alt
                                )
                            )
                            return START_STICKY
                        }
                    }
                }
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                stopInternal(app)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                val run = runEngine
                if (isRunning && run != null) {
                    workerHandler?.post { toggleCampusRunPause(app, run) }
                } else if (isRunning && isRouteMode) {
                    isPaused = !isPaused
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = true,
                        isRoutePaused = isPaused,
                        currentLocation = currentTarget,
                        activeRouteName = routeName,
                        routeDist = routeDistanceMeters,
                        routeTotal = routeTotalMeters,
                        routeSpeed = if (isPaused) 0f else routeSpeedMps
                    )
                    val text = if (isPaused) {
                        getString(R.string.notif_route_paused_fmt, routeDistanceMeters / 1000.0, routeTotalMeters / 1000.0)
                    } else {
                        getString(R.string.notif_route_fmt, routeDistanceMeters / 1000.0, routeTotalMeters / 1000.0)
                    }
                    lastNotifUpdateMs = System.currentTimeMillis()
                    updateNotification(text, showPause = true)
                }
            }
            ACTION_START_CAMPUS_RUN -> {
                val pending = CampusRunSession.takePending()
                if (pending == null) {
                    app.controller.completePendingStart(EngineResult.Error("NO_RUN", "Campus run request missing"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRouteMock(app, pending.route, pending)
            }
            ACTION_START_ROUTE -> {
                val routeId = intent.getLongExtra(EXTRA_ROUTE_ID, -1L)
                val route = app.controller.liveRoute?.takeIf { routeId <= 0L || it.id == routeId }
                    ?: app.db.getRouteById(routeId)
                    ?: app.controller.liveRoute
                if (route == null) {
                    DiagnosticLogger.log("MockService", "Route not found for id=$routeId")
                    app.controller.completePendingStart(EngineResult.Error("ROUTE_NOT_FOUND", "Route not found"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRouteMock(app, route)
            }
            ACTION_START_SINGLE -> {
                val lat = intent.getDoubleExtra(EXTRA_LAT, Double.NaN)
                val lng = intent.getDoubleExtra(EXTRA_LNG, Double.NaN)
                val alt = intent.getDoubleExtra(EXTRA_ALT, 0.0)
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                val item = if (lat.isFinite() && lng.isFinite()) {
                    MockLocationItem(name = name, latitude = lat, longitude = lng, altitude = alt)
                } else {
                    app.controller.liveLocation
                }
                if (item == null) {
                    DiagnosticLogger.log("MockService", "Single location payload missing")
                    app.controller.completePendingStart(EngineResult.Error("NO_LOCATION", "Target location missing"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startSingleMock(app, item)
            }
        }
        return START_STICKY
    }

    /** 跑步中 → 暂停（摇杆接管）；暂停 → 继续（先走回暂停点），继续时收起摇杆 */
    private fun toggleCampusRunPause(app: LocLabApp, run: CampusRunEngine) {
        val now = System.currentTimeMillis()
        when (run.phase) {
            CampusRunEngine.Phase.RUNNING -> run.pause(now)
            CampusRunEngine.Phase.PAUSED -> {
                val here = app.controller.liveLocation ?: currentTarget
                if (here != null) run.resume(now, here.latitude, here.longitude, app.prefs.dailyStepsCount)
                if (app.prefs.joystickEnabled) {
                    Handler(Looper.getMainLooper()).post { app.controller.setJoystickActive(false) }
                }
            }
            else -> return
        }
        lastNotifUpdateMs = 0L
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "loclab:mock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun startForegroundSafely(contentText: String, showPause: Boolean): Boolean {
        val notification = buildNotification(contentText, showPause)
        lastNotifUpdateMs = System.currentTimeMillis()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure { t ->
            val msg = t.message ?: "Foreground service denied"
            DiagnosticLogger.log("MockService", "startForeground failed: $msg")
            LocLabApp.from(this).controller.completePendingStart(EngineResult.Error("FGS_ERROR", msg))
            stopSelf()
        }.isSuccess
    }

    private fun startSingleMock(app: LocLabApp, item: MockLocationItem) {
        val handler = workerHandler ?: return
        handler.removeCallbacks(tickRunnable)
        if (!startForegroundSafely(String.format(Locale.US, getString(R.string.notif_location_fmt), item.latitude, item.longitude), false)) {
            return
        }
        acquireWakeLock()

        handler.post {
            handler.removeCallbacks(tickRunnable)
            if (runEngine != null) {
                runEngine = null
                CampusRunSession.end()
            }
            val engine = app.controller.activeEngine()
            if (isRunning && activeEngine === engine) {
                isRouteMode = false
                isPaused = false
                motionModel.reset()
                currentTarget = item
                lastTickMs = System.currentTimeMillis()
                val hotRes = engine.updateLocationImmediate(item, speedMps = 0f, bearingDeg = 0f)
                if (hotRes is EngineResult.Ok) {
                    DiagnosticLogger.log("MockService", "Single mock hot-swapped (${app.controller.deliveryModeSummary()})")
                    updateNotification(
                        String.format(Locale.US, getString(R.string.notif_location_fmt), item.latitude, item.longitude),
                        showPause = false
                    )
                    app.controller.onServiceStateChanged(
                        isMockingLocation = true,
                        isMockingRoute = false,
                        isRoutePaused = false,
                        currentLocation = item,
                        activeRouteName = null,
                        routeDist = 0.0,
                        routeTotal = 0.0,
                        routeSpeed = 0f,
                        error = null
                    )
                    app.controller.completePendingStart(EngineResult.Ok)
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                    return@post
                }
            }
            activeEngine?.stopLocationMock()
            activeEngine = engine
            isRouteMode = false
            isPaused = false
            motionModel.reset()
            currentTarget = item

            when (val res = engine.startLocationMock(this, item)) {
                is EngineResult.Ok -> {
                    isRunning = true
                    lastTickMs = System.currentTimeMillis()
                    DiagnosticLogger.log("MockService", "Single mock started (${app.controller.deliveryModeSummary()})")
                    app.controller.onServiceStateChanged(
                        isMockingLocation = true,
                        isMockingRoute = false,
                        currentLocation = item,
                        error = null
                    )
                    app.controller.completePendingStart(EngineResult.Ok)
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                }
                is EngineResult.Error -> {
                    isRunning = false
                    releaseWakeLock()
                    DiagnosticLogger.log("MockService", "Single mock failed: ${res.code} ${res.message}")
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = false,
                        currentLocation = item,
                        error = res.message
                    )
                    app.controller.completePendingStart(res)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun startRouteMock(app: LocLabApp, route: MockRouteItem, campus: CampusRunSession.Pending? = null) {
        val handler = workerHandler ?: return
        handler.removeCallbacks(tickRunnable)
        val pts = route.allPoints()
        val total = GeoMath.totalDistanceMeters(pts)
        if (pts.size < 2 || total < 1.0) {
            val err = EngineResult.Error("ROUTE_TOO_SHORT", "Route points are too close (< 1m)")
            DiagnosticLogger.log("MockService", "Route rejected: pts=${pts.size} total=${total}m")
            app.controller.onServiceStateChanged(
                isMockingLocation = false,
                isMockingRoute = false,
                currentLocation = null,
                error = err.message
            )
            app.controller.completePendingStart(err)
            stopSelf()
            return
        }
        if (!startForegroundSafely(getString(R.string.notif_route_fmt, 0.0, total / 1000.0), true)) {
            return
        }
        acquireWakeLock()

        handler.post {
            handler.removeCallbacks(tickRunnable)
            val first = MockLocationItem(
                name = route.name,
                latitude = pts.first().latitude,
                longitude = pts.first().longitude,
                altitude = pts.first().altitude
            )
            val initBearing = GeoMath.bearingDegrees(
                pts[0].latitude, pts[0].longitude,
                pts[1].latitude, pts[1].longitude
            )

            val engine = app.controller.activeEngine()
            if (isRunning && activeEngine === engine) {
                isRouteMode = true
                isPaused = false
                motionModel.reset(initBearing)
                routePoints = pts
                routeTotalMeters = total
                routeDistanceMeters = 0.0
                routeSpeedMps = route.speedMps.coerceAtLeast(0.3f)
                routeRepeat = app.prefs.routeRepeat || route.repeat
                routeName = route.name
                currentTarget = first
                lastTickMs = System.currentTimeMillis()
                attachCampusRun(app, campus, lastTickMs)
                val hotRes = engine.updateLocationImmediate(first, speedMps = 0f, bearingDeg = initBearing)
                if (hotRes is EngineResult.Ok) {
                    DiagnosticLogger.log(
                        "MockService",
                        "Route mock hot-swapped (${app.controller.deliveryModeSummary()}): pts=${pts.size}, total=${total.toInt()}m, speed=${routeSpeedMps}m/s"
                    )
                    updateNotification(getString(R.string.notif_route_fmt, 0.0, total / 1000.0), showPause = true)
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = true,
                        isRoutePaused = false,
                        currentLocation = first,
                        activeRouteName = route.name,
                        routeDist = 0.0,
                        routeTotal = total,
                        routeSpeed = routeSpeedMps,
                        error = null
                    )
                    app.controller.completePendingStart(EngineResult.Ok)
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                    return@post
                }
            }
            activeEngine?.stopLocationMock()
            activeEngine = engine
            isRouteMode = true
            isPaused = false
            motionModel.reset(initBearing)
            routePoints = pts
            routeTotalMeters = total
            routeDistanceMeters = 0.0
            routeSpeedMps = route.speedMps.coerceAtLeast(0.3f)
            routeRepeat = app.prefs.routeRepeat || route.repeat
            routeName = route.name
            currentTarget = first
            attachCampusRun(app, campus, System.currentTimeMillis())

            when (val res = engine.startLocationMock(this, first)) {
                is EngineResult.Ok -> {
                    engine.updateLocation(first, speedMps = 0f, bearingDeg = initBearing)
                    isRunning = true
                    lastTickMs = System.currentTimeMillis()
                    DiagnosticLogger.log(
                        "MockService",
                        "Route mock started (${app.controller.deliveryModeSummary()}): pts=${pts.size}, total=${total.toInt()}m, speed=${routeSpeedMps}m/s"
                    )
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = true,
                        isRoutePaused = false,
                        currentLocation = first,
                        activeRouteName = route.name,
                        routeDist = 0.0,
                        routeTotal = total,
                        routeSpeed = routeSpeedMps,
                        error = null
                    )
                    app.controller.completePendingStart(EngineResult.Ok)
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                }
                is EngineResult.Error -> {
                    isRunning = false
                    releaseWakeLock()
                    DiagnosticLogger.log("MockService", "Route mock failed: ${res.code} ${res.message}")
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = false,
                        currentLocation = first,
                        error = res.message
                    )
                    app.controller.completePendingStart(res)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    /** 普通路线清掉校园跑；校园跑按此刻建引擎，计步从今日已有步数接着数 */
    private fun attachCampusRun(app: LocLabApp, campus: CampusRunSession.Pending?, startMs: Long) {
        if (campus == null) {
            if (runEngine != null) CampusRunSession.end()
            runEngine = null
            return
        }
        val run = campus.create(startMs, app.prefs.dailyStepsCount)
        runEngine = run
        CampusRunSession.spec = run.motionSpec(run.plan.syncSensors)
        DiagnosticLogger.log(
            "MockService",
            "Campus run: mode=${run.track.mode}, lap=${run.track.lapLength.toInt()}m, target=${run.targetMeters.toInt()}m, pace=${run.plan.paceSecPerKm}s/km"
        )
    }

    private fun stopInternal(app: LocLabApp) {
        if (runEngine != null || CampusRunSession.isActive) {
            runEngine = null
            CampusRunSession.end()
        }
        isRunning = false
        isPaused = false
        workerHandler?.removeCallbacks(tickRunnable)
        activeEngine?.stopLocationMock()
        activeEngine = null
        releaseWakeLock()
        app.controller.onServiceStateChanged(
            isMockingLocation = false,
            isMockingRoute = false,
            isRoutePaused = false,
            currentLocation = currentTarget,
            activeRouteName = null,
            routeDist = 0.0,
            routeTotal = 0.0,
            routeSpeed = 0f
        )
        LocLabTileService.requestSync(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        val app = LocLabApp.from(this)
        if (isRunning) stopInternal(app)
        releaseWakeLock()
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(contentText: String, showPause: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPending = PendingIntent.getActivity(this, 10, openIntent, piFlags)

        val stopIntent = Intent(this, MockLocationService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 11, stopIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pin)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)

        if (showPause) {
            val pauseIntent = Intent(this, MockLocationService::class.java).apply { action = ACTION_TOGGLE_PAUSE }
            val pausePending = PendingIntent.getService(this, 12, pauseIntent, piFlags)
            builder.addAction(0, getString(if (isPaused) R.string.action_resume else R.string.action_pause), pausePending)
        }
        builder.addAction(0, getString(R.string.action_stop_mock), stopPending)
        return builder.build()
    }

    private fun updateNotification(contentText: String, showPause: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(contentText, showPause))
    }

    companion object {
        const val CHANNEL_ID = "loclab_mock_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START_SINGLE = "com.loclab.freelocation.service.START_SINGLE"
        const val ACTION_START_ROUTE = "com.loclab.freelocation.service.START_ROUTE"
        const val ACTION_START_CAMPUS_RUN = "com.loclab.freelocation.service.START_CAMPUS_RUN"
        const val ACTION_TOGGLE_PAUSE = "com.loclab.freelocation.service.TOGGLE_PAUSE"
        const val ACTION_STOP = "com.loclab.freelocation.service.STOP"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
        const val EXTRA_ALT = "alt"
        const val EXTRA_NAME = "name"
        const val EXTRA_ROUTE_ID = "route_id"

        fun startSingle(context: Context, item: MockLocationItem) {
            val intent = Intent(context, MockLocationService::class.java).apply {
                action = ACTION_START_SINGLE
                putExtra(EXTRA_LAT, item.latitude)
                putExtra(EXTRA_LNG, item.longitude)
                putExtra(EXTRA_ALT, item.altitude)
                putExtra(EXTRA_NAME, item.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startRoute(context: Context, route: MockRouteItem) {
            val intent = Intent(context, MockLocationService::class.java).apply {
                action = ACTION_START_ROUTE
                putExtra(EXTRA_ROUTE_ID, route.id)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startCampusRun(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MockLocationService::class.java).apply { action = ACTION_START_CAMPUS_RUN }
            )
        }

        fun togglePause(context: Context) {
            context.startService(Intent(context, MockLocationService::class.java).apply { action = ACTION_TOGGLE_PAUSE })
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MockLocationService::class.java).apply { action = ACTION_STOP })
        }
    }
}
