package com.loclab.freelocation.engine

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.ui.MainActivity
import com.loclab.freelocation.util.LocaleContext
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.RouteThinner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录制真实轨迹：前台服务持续读取设备真实定位，按距离抽稀，停止时存成一条普通路线（之后可以回放或导出 GPX）。
 * 模拟进行中不能录（录到的会是模拟坐标），由调用方检查。
 */
class RouteRecordingService : Service() {

    /** 通知文字跟随应用内语言（Android 12 及以下需要手动套一层）。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleContext.wrap(newBase))
    }


    data class State(val recording: Boolean = false, val points: Int = 0, val distanceM: Double = 0.0)

    private var thinner = RouteThinner()
    private var lm: LocationManager? = null
    private var lastNotifyMs = 0L
    private var lastDraftMs = 0L

    private val listener = LocationListener { loc -> onLocation(loc) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                finishAndSave()
                return START_NOT_STICKY
            }
            else -> if (!_state.value.recording) begin()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return
        }
        createChannel()
        val started = runCatching {
            val n = notification(getString(R.string.record_notif_starting))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID, n)
            }
        }.isSuccess
        if (!started) {
            stopSelf()
            return
        }
        thinner = RouteThinner()
        val manager = getSystemService(LocationManager::class.java)
        lm = manager
        val provider = when {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.isProviderEnabled(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            else -> LocationManager.NETWORK_PROVIDER
        }
        runCatching { manager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper()) }
            .onFailure { DiagnosticLogger.log(TAG, "requestLocationUpdates failed: ${it.message}") }
        _state.value = State(recording = true)
        DiagnosticLogger.log(TAG, "recording started via $provider")
    }

    private fun onLocation(loc: Location) {
        val mock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) loc.isMock else @Suppress("DEPRECATION") loc.isFromMockProvider
        if (mock) return
        val alt = if (loc.hasAltitude()) loc.altitude else 0.0
        val acc = if (loc.hasAccuracy()) loc.accuracy else 0f
        if (!thinner.offer(loc.latitude, loc.longitude, alt, acc, loc.time)) return
        _state.value = State(true, thinner.points.size, thinner.distanceM)
        val now = System.currentTimeMillis()
        if (now - lastDraftMs >= DRAFT_INTERVAL_MS) {
            lastDraftMs = now
            RecordingDraft.write(this, thinner.points.toList())
        }
        if (now - lastNotifyMs >= 3000L) {
            lastNotifyMs = now
            val text = getString(R.string.record_notif_progress, thinner.points.size, formatDistance(thinner.distanceM))
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification(text))
        }
    }

    private fun finishAndSave() {
        runCatching { lm?.removeUpdates(listener) }
        val pts = thinner.finish()
        RecordingDraft.clear(this)
        val speed = thinner.averageSpeedMps()
        val distance = thinner.distanceM
        _state.value = State()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        // 文字用本服务（已套应用语言）的资源取，Toast 用 applicationContext 显示，服务销毁后也安全
        val loc: Context = this
        val app = applicationContext
        if (pts.size < 2) {
            Toast.makeText(app, loc.getString(R.string.record_too_short), Toast.LENGTH_LONG).show()
            return
        }
        val name = getString(R.string.record_route_name, SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date()))
        val route = MockRouteItem(
            name = name,
            startName = getString(R.string.record_start),
            startLat = pts.first().latitude,
            startLng = pts.first().longitude,
            endName = getString(R.string.record_end),
            endLat = pts.last().latitude,
            endLng = pts.last().longitude,
            waypoints = pts,
            speedMps = speed.takeIf { it > 0f }?.coerceIn(0.5f, 100f) ?: 1.4f
        )
        val savedMsg = loc.getString(R.string.record_saved, name, pts.size, formatDistance(distance))
        AppDispatchers.appScope.launch {
            LocLabApp.from(app).repo.addRoute(route)
            withContext(AppDispatchers.main) {
                Toast.makeText(app, savedMsg, Toast.LENGTH_LONG).show()
                _saved.value = _saved.value + 1
            }
        }
    }

    override fun onDestroy() {
        runCatching { lm?.removeUpdates(listener) }
        if (_state.value.recording) _state.value = State()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, getString(R.string.record_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(
            this, 20,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            flags
        )
        val stop = PendingIntent.getService(this, 21, Intent(this, RouteRecordingService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_route)
            .setContentTitle(getString(R.string.record_notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.record_stop), stop)
            .build()
    }

    companion object {
        private const val TAG = "RouteRecord"
        private const val CHANNEL_ID = "loclab_record_channel"
        private const val NOTIF_ID = 4202
        private const val DRAFT_INTERVAL_MS = 10_000L
        private const val ACTION_STOP = "com.loclab.freelocation.action.STOP_RECORDING"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        /** 每存好一条录制的路线加一，路线页据此刷新列表。 */
        private val _saved = MutableStateFlow(0)
        val saved: StateFlow<Int> = _saved

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RouteRecordingService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RouteRecordingService::class.java).setAction(ACTION_STOP))
        }

        fun formatDistance(m: Double): String =
            if (m >= 1000) String.format(Locale.US, "%.2f km", m / 1000) else String.format(Locale.US, "%.0f m", m)
    }
}
