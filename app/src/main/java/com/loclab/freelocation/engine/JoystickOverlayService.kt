package com.loclab.freelocation.engine

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.DynamicColors
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.GeoMath
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

class JoystickOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var joyBearingDeg = 0.0
    private var joyStrength = 0.0

    private val stepRunnable = object : Runnable {
        override fun run() {
            if (joyStrength > 0.1) {
                val app = LocLabApp.from(this@JoystickOverlayService)
                val cur = app.controller.liveLocation ?: app.controller.snapshot.value.currentLocation
                if (cur != null) {
                    val speed = app.prefs.joystickSpeedMps
                    val moved = GeoMath.movePoint(
                        cur.latitude,
                        cur.longitude,
                        joyBearingDeg,
                        speed * joyStrength * 0.25
                    )
                    app.controller.updateLiveLocationFromJoystick(
                        moved.latitude,
                        moved.longitude,
                        speed * joyStrength.toFloat(),
                        joyBearingDeg.toFloat()
                    )
                }
                handler.postDelayed(this, 250L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        val padSize = (132 * density).toInt()
        val knobSize = (46 * density).toInt()
        val maxRadius = (padSize - knobSize) / 2f

        val app = LocLabApp.from(this)
        val skin = app.prefs.appSkin
        val baseThemed = ContextThemeWrapper(this, SkinManager.themeResId(skin))
        val themedCtx = if (skin == LocLabPrefs.SKIN_PIXEL_DYNAMIC) {
            DynamicColors.wrapContextIfAvailable(baseThemed)
        } else {
            baseThemed
        }
        val surfaceColor = ColorUtils.setAlphaComponent(
            SkinManager.resolveColor(themedCtx, R.attr.loclabCardBg, R.color.cardBackground),
            0xE6
        )
        val accentColor = SkinManager.resolveColor(themedCtx, R.attr.loclabPrimary, R.color.colorPrimary)
        val accentFill = ColorUtils.setAlphaComponent(accentColor, 0x24)
        val accentStroke = ColorUtils.setAlphaComponent(accentColor, 0x66)
        val borderStroke = ColorUtils.setAlphaComponent(accentColor, 0x44)
        val closeTint = SkinManager.resolveColor(themedCtx, R.attr.loclabTextSecondary, R.color.textSecondary)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt(), (6 * density).toInt())
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = (if (SkinManager.isPixelSkin(skin)) 24 else 20) * density
                setStroke((1 * density).toInt(), borderStroke)
            }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(padSize, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val speedBtn = TextView(this).apply {
            text = speedLabel(app.prefs.joystickSpeedMps)
            setTextColor(accentColor)
            textSize = 11f
            setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
            setOnClickListener {
                val next = when {
                    app.prefs.joystickSpeedMps < 3f -> 5.0f
                    app.prefs.joystickSpeedMps < 10f -> 15.0f
                    else -> 1.5f
                }
                app.prefs.joystickSpeedMps = next
                text = speedLabel(next)
            }
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val closeBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(closeTint)
            background = null
            setOnClickListener {
                app.controller.setJoystickActive(false)
                stopSelf()
            }
        }
        topBar.addView(speedBtn)
        topBar.addView(spacer)
        topBar.addView(closeBtn)

        val pad = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(padSize, padSize)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentFill)
                setStroke((2 * density).toInt(), accentStroke)
            }
        }
        val knob = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(knobSize, knobSize, Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accentColor)
            }
        }
        pad.addView(knob)

        pad.setOnTouchListener { v, event ->
            val cx = v.width / 2f
            val cy = v.height / 2f
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - cx
                    val dy = event.y - cy
                    val dist = hypot(dx, dy)
                    val clamped = min(dist, maxRadius)
                    val ratio = if (dist > 0.001f) clamped / dist else 0f
                    knob.translationX = dx * ratio
                    knob.translationY = dy * ratio
                    // Screen -Y is North (0°), +X is East (90°)
                    val deg = Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble()))
                    joyBearingDeg = (deg + 360.0) % 360.0
                    joyStrength = (clamped / maxRadius).toDouble().coerceIn(0.0, 1.0)
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        handler.removeCallbacks(stepRunnable)
                        handler.post(stepRunnable)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    knob.animate().translationX(0f).translationY(0f).setDuration(120).start()
                    joyStrength = 0.0
                    handler.removeCallbacks(stepRunnable)
                    true
                }
                else -> false
            }
        }

        container.addView(topBar)
        container.addView(pad)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (24 * density).toInt()
            y = (120 * density).toInt()
        }

        var dragStartX = 0
        var dragStartY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        topBar.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = params.x
                    dragStartY = params.y
                    touchStartX = ev.rawX
                    touchStartY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = dragStartX + (ev.rawX - touchStartX).toInt()
                    params.y = dragStartY - (ev.rawY - touchStartY).toInt()
                    runCatching { windowManager?.updateViewLayout(container, params) }
                    true
                }
                else -> false
            }
        }

        rootView = container
        runCatching { windowManager?.addView(container, params) }
    }

    private fun speedLabel(speed: Float): String = when {
        speed < 3f -> "${getString(R.string.joystick_walk)} ${speed}m/s"
        speed < 10f -> "${getString(R.string.joystick_bike)} ${speed}m/s"
        else -> "${getString(R.string.joystick_drive)} ${speed}m/s"
    }

    override fun onDestroy() {
        handler.removeCallbacks(stepRunnable)
        rootView?.let { runCatching { windowManager?.removeView(it) } }
        rootView = null
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            context.startService(Intent(context, JoystickOverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, JoystickOverlayService::class.java))
        }
    }
}
