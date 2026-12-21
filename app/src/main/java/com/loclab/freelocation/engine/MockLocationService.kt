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
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.util.GeoMath
import java.util.Locale

class MockLocationService : Service() {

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
    private var speedPhaseRad: Double = 0.0
    private var pendingStepRemainder: Double = 0.0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val app = LocLabApp.from(this@MockLocationService)
            val engine = activeEngine ?: return
            val now = System.currentTimeMillis()
            val dtSec = ((now - lastTickMs).coerceAtLeast(100L)) / 1000.0
            lastTickMs = now

            if (isRouteMode && routePoints.size >= 2) {
                if (isPaused) {
                    currentTarget?.let { engine.updateLocation(it, speedMps = 0f, bearingDeg = 0f) }
                    workerHandler?.postDelayed(this, app.prefs.mockIntervalMs.coerceIn(100L, 5000L))
                    return
                }

                val peekTurnAngle = GeoMath.interpolateAlongRoute(routePoints, routeDistanceMeters).turnAngleDeg
                speedPhaseRad += dtSec * 0.45
                val actualSpeed = GeoMath.effectiveSpeedMps(routeSpeedMps, peekTurnAngle, speedPhaseRad)

                val stepDist = actualSpeed * dtSec
                routeDistanceMeters += stepDist
                pendingStepRemainder += stepDist / 0.72
                val wholeSteps = pendingStepRemainder.toLong()
                if (wholeSteps > 0) {
                    pendingStepRemainder -= wholeSteps
                    app.prefs.addSimulatedSteps(wholeSteps)
                }

                var interp = GeoMath.interpolateAlongRoute(routePoints, routeDistanceMeters)
                if (interp.finished) {
                    if (routeRepeat) {
                        routeDistanceMeters = 0.0
                        interp = GeoMath.interpolateAlongRoute(routePoints, 0.0)
                    } else {
                        routeDistanceMeters = routeTotalMeters
                        val endItem = MockLocationItem(
                            name = routeName,
                            latitude = interp.point.latitude,
                            longitude = interp.point.longitude,
                            altitude = interp.point.altitude
                        )
                        engine.updateLocation(endItem, speedMps = 0f, bearingDeg = interp.bearingDeg)
                        stopInternal(app)
                        stopSelf()
                        return
                    }
                }
                val item = MockLocationItem(
                    name = routeName,
                    latitude = interp.point.latitude,
                    longitude = interp.point.longitude,
                    altitude = interp.point.altitude
                )
                currentTarget = item
                engine.updateLocation(item, speedMps = actualSpeed, bearingDeg = interp.bearingDeg)
                app.controller.onServiceStateChanged(
                    isMockingLocation = false,
                    isMockingRoute = true,
                    isRoutePaused = false,
                    currentLocation = item,
                    activeRouteName = routeName,
                    routeDist = routeDistanceMeters,
                    routeTotal = routeTotalMeters,
                    routeSpeed = actualSpeed,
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
                engine.updateLocation(target, speedMps = 0f, bearingDeg = 0f)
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
        when (intent?.action) {
            ACTION_STOP -> {
                stopInternal(app)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                if (isRunning && isRouteMode) {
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
            ACTION_START_ROUTE -> {
                val routeId = intent.getLongExtra(EXTRA_ROUTE_ID, -1L)
                val route = app.controller.liveRoute ?: app.db.getRouteById(routeId)
                if (route == null) {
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
                    stopSelf()
                    return START_NOT_STICKY
                }
                startSingleMock(app, item)
            }
        }
        return START_STICKY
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

    private fun startForegroundSafely(contentText: String, showPause: Boolean) {
        val notification = buildNotification(contentText, showPause)
        lastNotifUpdateMs = System.currentTimeMillis()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startSingleMock(app: LocLabApp, item: MockLocationItem) {
        val handler = workerHandler ?: return
        handler.removeCallbacks(tickRunnable)
        startForegroundSafely(String.format(Locale.US, getString(R.string.notif_location_fmt), item.latitude, item.longitude), false)
        acquireWakeLock()

        handler.post {
            activeEngine?.stopLocationMock()
            val engine = app.controller.activeEngine()
            activeEngine = engine
            isRouteMode = false
            isPaused = false
            speedPhaseRad = 0.0
            currentTarget = item

            when (val res = engine.startLocationMock(this, item)) {
                is EngineResult.Ok -> {
                    isRunning = true
                    lastTickMs = System.currentTimeMillis()
                    app.controller.onServiceStateChanged(
                        isMockingLocation = true,
                        isMockingRoute = false,
                        currentLocation = item,
                        error = null
                    )
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                }
                is EngineResult.Error -> {
                    isRunning = false
                    releaseWakeLock()
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = false,
                        currentLocation = item,
                        error = res.message
                    )
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun startRouteMock(app: LocLabApp, route: MockRouteItem) {
        val handler = workerHandler ?: return
        handler.removeCallbacks(tickRunnable)
        val pts = route.allPoints()
        val total = GeoMath.totalDistanceMeters(pts)
        startForegroundSafely(getString(R.string.notif_route_fmt, 0.0, total / 1000.0), true)
        acquireWakeLock()

        handler.post {
            activeEngine?.stopLocationMock()
            val first = MockLocationItem(
                name = route.name,
                latitude = pts.first().latitude,
                longitude = pts.first().longitude,
                altitude = pts.first().altitude
            )

            val engine = app.controller.activeEngine()
            activeEngine = engine
            isRouteMode = true
            isPaused = false
            speedPhaseRad = 0.0
            routePoints = pts
            routeTotalMeters = total
            routeDistanceMeters = 0.0
            pendingStepRemainder = 0.0
            routeSpeedMps = route.speedMps.coerceAtLeast(0.5f)
            routeRepeat = app.prefs.routeRepeat || route.repeat
            routeName = route.name
            currentTarget = first

            when (val res = engine.startLocationMock(this, first)) {
                is EngineResult.Ok -> {
                    isRunning = true
                    lastTickMs = System.currentTimeMillis()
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
                    LocLabTileService.requestSync(this)
                    handler.postDelayed(tickRunnable, app.prefs.mockIntervalMs)
                }
                is EngineResult.Error -> {
                    isRunning = false
                    releaseWakeLock()
                    app.controller.onServiceStateChanged(
                        isMockingLocation = false,
                        isMockingRoute = false,
                        currentLocation = first,
                        error = res.message
                    )
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun stopInternal(app: LocLabApp) {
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

        fun togglePause(context: Context) {
            context.startService(Intent(context, MockLocationService::class.java).apply { action = ACTION_TOGGLE_PAUSE })
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MockLocationService::class.java).apply { action = ACTION_STOP })
        }
    }
}
