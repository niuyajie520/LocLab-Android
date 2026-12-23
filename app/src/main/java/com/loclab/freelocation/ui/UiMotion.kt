package com.loclab.freelocation.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.AbsListView
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.RecyclerView
import com.loclab.freelocation.R
import java.lang.ref.WeakReference
import kotlin.math.hypot

/**
 * Global physics-based tactile press/bounce feedback for every clickable View icon, button,
 * chip, and card across the XML/View-based `:app` screens.
 *
 * - Skips any view hosted inside a `ComposeView` / `AndroidComposeView`.
 * - Preserves each view's original resting scale (e.g. `switchJoystick`'s `0.72f`) via a tag.
 * - Cancels gently on scroll/move so list dragging never feels sticky.
 */
object UiMotion {
    private val pressInterp = DecelerateInterpolator(1.6f)
    private val releaseIconInterp = OvershootInterpolator(2.4f)
    private val releaseButtonInterp = OvershootInterpolator(1.7f)
    private val releaseCardInterp = OvershootInterpolator(1.1f)
    private val settleInterp = DecelerateInterpolator(1.4f)

    @Volatile
    private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val window = activity.window ?: return
                val existing = window.callback ?: return
                if (existing is MotionWindowCallback) return
                window.callback = MotionWindowCallback(activity, window, existing)
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private class MotionWindowCallback(
        activity: Activity,
        private val window: Window,
        private val delegate: Window.Callback,
    ) : Window.Callback by delegate {
        private val density = activity.resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        private var targetRef: WeakReference<View>? = null
        private var downRawX = 0f
        private var downRawY = 0f
        private var movedPastSlop = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (ValueAnimator.areAnimatorsEnabled()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        clearPressed(animateBounce = false)
                        downRawX = event.rawX
                        downRawY = event.rawY
                        movedPastSlop = false
                        val decor = window.decorView
                        val hit = findClickableTarget(decor, event.rawX, event.rawY)
                        // 设置页的条目拼在同一张卡片里，单独缩放会露出缝隙
                        if (hit != null && hit.getTag(R.id.tag_pref_card) == null) {
                            targetRef = WeakReference(hit)
                            animatePress(hit)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!movedPastSlop && targetRef?.get() != null) {
                            val dist = hypot(event.rawX - downRawX, event.rawY - downRawY)
                            if (dist > touchSlop) {
                                movedPastSlop = true
                                clearPressed(animateBounce = false)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        clearPressed(animateBounce = !movedPastSlop)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        clearPressed(animateBounce = false)
                    }
                }
            }
            return delegate.dispatchTouchEvent(event)
        }

        private fun animatePress(view: View) {
            val (baseX, baseY) = getOrSaveBaseScale(view)
            val widthDp = view.width / density
            val factor = when {
                widthDp <= 72f -> 0.84f
                widthDp <= 220f -> 0.93f
                else -> 0.97f
            }
            val duration = when {
                widthDp <= 72f -> 75L
                widthDp <= 220f -> 80L
                else -> 85L
            }
            view.animate().cancel()
            view.animate()
                .scaleX(baseX * factor)
                .scaleY(baseY * factor)
                .setDuration(duration)
                .setInterpolator(pressInterp)
                .start()
        }

        private fun clearPressed(animateBounce: Boolean) {
            val view = targetRef?.get()
            targetRef = null
            if (view == null) return
            val (baseX, baseY) = getOrSaveBaseScale(view)
            val widthDp = view.width / density
            view.animate().cancel()
            if (animateBounce) {
                if (widthDp <= 72f && view.isHapticFeedbackEnabled) {
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                val interp = when {
                    widthDp <= 72f -> releaseIconInterp
                    widthDp <= 220f -> releaseButtonInterp
                    else -> releaseCardInterp
                }
                val duration = when {
                    widthDp <= 72f -> 240L
                    widthDp <= 220f -> 250L
                    else -> 230L
                }
                view.animate()
                    .scaleX(baseX)
                    .scaleY(baseY)
                    .setDuration(duration)
                    .setInterpolator(interp)
                    .start()
            } else {
                view.animate()
                    .scaleX(baseX)
                    .scaleY(baseY)
                    .setDuration(140L)
                    .setInterpolator(settleInterp)
                    .start()
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun getOrSaveBaseScale(view: View): Pair<Float, Float> {
            val saved = view.getTag(R.id.tag_motion_base_scale) as? Pair<Float, Float>
            if (saved != null) return saved
            val pair = view.scaleX to view.scaleY
            view.setTag(R.id.tag_motion_base_scale, pair)
            return pair
        }

        private fun findClickableTarget(root: View, rawX: Float, rawY: Float): View? {
            if (!root.isVisible || root.alpha <= 0.01f) return null
            if (isComposeView(root)) return null
            if (!containsRawPoint(root, rawX, rawY)) return null
            if (isSkippedClass(root)) return null

            if (root is ViewGroup) {
                for (i in root.childCount - 1 downTo 0) {
                    val child = root.getChildAt(i)
                    val hit = findClickableTarget(child, rawX, rawY)
                    if (hit != null) return hit
                }
            }

            if (root.isEnabled && root.isClickable && !isScrollOrContainer(root)) {
                return root
            }
            return null
        }

        private fun containsRawPoint(view: View, rawX: Float, rawY: Float): Boolean {
            if (view.width <= 0 || view.height <= 0) return false
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val x = rawX - loc[0]
            val y = rawY - loc[1]
            return x >= 0f && y >= 0f && x <= view.width && y <= view.height
        }

        private fun isComposeView(view: View): Boolean {
            val name = view.javaClass.name
            return name.startsWith("androidx.compose.")
        }

        private fun isSkippedClass(view: View): Boolean {
            if (view is EditText || view is AbsSeekBar) return true
            val name = view.javaClass.name
            return name.contains("MapView") ||
                name.contains("Slider") ||
                name.contains("ComposeView")
        }

        private fun isScrollOrContainer(view: View): Boolean =
            view is DrawerLayout ||
                view is RecyclerView ||
                view is ScrollView ||
                view is NestedScrollView ||
                view is HorizontalScrollView ||
                view is AbsListView
    }
}
