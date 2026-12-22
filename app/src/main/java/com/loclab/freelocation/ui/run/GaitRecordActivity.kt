package com.loclab.freelocation.ui.run

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.databinding.ActivityGaitRecordBinding
import com.loclab.freelocation.run.GaitTemplate
import com.loclab.freelocation.run.RawAccelSample
import com.loclab.freelocation.ui.SkinManager
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 个人步态录制向导：3 秒倒计时 → 揣兜正常走 / 跑 20 秒 → 提取 ~1 KB 的步态模板。
 * 录制期间屏幕常亮；只用加速度计，不联网、不存原始数据。
 */
class GaitRecordActivity : AppCompatActivity(), SensorEventListener {

    private enum class Stage { READY, COUNTDOWN, RECORDING, DONE }

    private lateinit var b: ActivityGaitRecordBinding
    private var sensorManager: SensorManager? = null
    private val samples = ArrayList<RawAccelSample>(GaitTemplate.RECORDING_SEC * 60)
    private var stage = Stage.READY
    private var job: Job? = null
    private var result: GaitTemplate? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val skin = SkinManager.applyToActivity(this)
        super.onCreate(savedInstanceState)
        b = ActivityGaitRecordBinding.inflate(layoutInflater)
        setContentView(b.root)
        SkinManager.applySystemBarAppearance(this, skin)
        SkinManager.styleToolbar(b.toolbar)
        b.toolbar.setNavigationOnClickListener { finish() }
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager

        b.btnPrimary.setOnClickListener {
            when (stage) {
                Stage.READY -> begin()
                Stage.DONE -> if (result != null) save() else begin()
                else -> Unit
            }
        }
        b.btnSecondary.setOnClickListener {
            if (stage == Stage.DONE && result != null) begin() else finish()
        }
        render()
    }

    private fun accelerometer(): Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private fun begin() {
        val sensor = accelerometer()
        if (sensor == null) {
            Toast.makeText(this, R.string.gait_no_sensor, Toast.LENGTH_LONG).show()
            return
        }
        result = null
        samples.clear()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        job?.cancel()
        job = lifecycleScope.launch {
            stage = Stage.COUNTDOWN
            for (n in COUNTDOWN_SEC downTo 1) {
                b.tvBig.text = String.format(Locale.US, "%d", n)
                render()
                delay(1000)
            }
            stage = Stage.RECORDING
            sensorManager?.registerListener(this@GaitRecordActivity, sensor, SensorManager.SENSOR_DELAY_GAME)
            val start = SystemClock.elapsedRealtime()
            val total = GaitTemplate.RECORDING_SEC * 1000L
            while (true) {
                val left = total - (SystemClock.elapsedRealtime() - start)
                if (left <= 0) break
                b.tvBig.text = String.format(Locale.US, "%d", (left + 999) / 1000)
                b.progress.setProgressCompat(((total - left) * 1000 / total).toInt(), false)
                render()
                delay(100)
            }
            sensorManager?.unregisterListener(this@GaitRecordActivity)
            b.progress.setProgressCompat(1000, true)
            val captured = ArrayList(samples)
            val res = withContext(AppDispatchers.io) { GaitTemplate.extract(captured) }
            stage = Stage.DONE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            when (res) {
                is GaitTemplate.Extraction.Success -> {
                    result = res.template
                    b.tvResult.text = getString(R.string.gait_result_fmt, res.template.cadenceSpm, res.template.strideCount)
                }
                is GaitTemplate.Extraction.Failure -> {
                    result = null
                    b.tvResult.text = getString(
                        when (res.reason) {
                            GaitTemplate.Reason.TOO_SHORT -> R.string.gait_fail_short
                            GaitTemplate.Reason.NO_RHYTHM -> R.string.gait_fail_rhythm
                            GaitTemplate.Reason.TOO_FEW_STRIDES -> R.string.gait_fail_strides
                        }
                    )
                }
            }
            render()
        }
    }

    private fun save() {
        val tpl = result ?: return
        LocLabApp.from(this).prefs.gaitTemplate = tpl.encode()
        Toast.makeText(this, R.string.gait_saved, Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun render() {
        when (stage) {
            Stage.READY -> {
                b.tvBig.text = getString(R.string.gait_seconds_fmt, GaitTemplate.RECORDING_SEC)
                b.tvStatus.setText(R.string.gait_status_ready)
                b.btnPrimary.setText(R.string.gait_start)
                b.btnPrimary.isEnabled = true
                b.btnPrimary.visibility = View.VISIBLE
                b.btnSecondary.setText(R.string.action_cancel)
                b.tvResult.visibility = View.GONE
            }
            Stage.COUNTDOWN -> {
                b.tvStatus.setText(R.string.gait_status_countdown)
                b.btnPrimary.isEnabled = false
                b.btnPrimary.visibility = View.INVISIBLE
                b.progress.setProgressCompat(0, false)
            }
            Stage.RECORDING -> {
                b.tvStatus.setText(R.string.gait_status_recording)
                b.btnPrimary.isEnabled = false
                b.btnPrimary.visibility = View.INVISIBLE
            }
            Stage.DONE -> {
                b.tvBig.text = if (result != null) "✓" else "!"
                b.tvStatus.setText(if (result != null) R.string.gait_status_done else R.string.gait_status_failed)
                b.tvResult.visibility = View.VISIBLE
                b.btnPrimary.isEnabled = true
                b.btnPrimary.visibility = View.VISIBLE
                b.btnPrimary.setText(if (result != null) R.string.gait_save else R.string.gait_retry)
                b.btnSecondary.setText(if (result != null) R.string.gait_retry else R.string.action_cancel)
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (stage != Stage.RECORDING || event.values.size < 3) return
        samples += RawAccelSample(event.timestamp, event.values[0], event.values[1], event.values[2])
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onPause() {
        super.onPause()
        // 离开页面就放弃本次录制，避免后台继续占用传感器
        if (stage == Stage.COUNTDOWN || stage == Stage.RECORDING) {
            job?.cancel()
            sensorManager?.unregisterListener(this)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            stage = Stage.READY
            render()
        }
    }

    companion object {
        private const val COUNTDOWN_SEC = 3
    }
}
