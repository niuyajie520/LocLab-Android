package com.loclab.freelocation.run

import android.content.Context
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.engine.MockLocationService
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.env.ActiveEnvironment
import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.DiagnosticLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 校园跑在 App 进程里的全局状态：模拟服务每个 tick 发布最新一帧给仪表盘，
 * 并把当前段的 [RunMotionSpec] 放在 [spec] 里，写桥接配置时带给 Hook。
 */
object CampusRunSession {

    /** 写进桥接配置的当前段参数；不在跑时为 INACTIVE */
    @Volatile
    var spec: RunMotionSpec = RunMotionSpec.INACTIVE

    data class Live(
        val routeName: String,
        val plan: CampusRunPlan,
        val trackMode: RunTrack.Mode,
        val lapLength: Double,
        val usingTemplate: Boolean,
        val frame: CampusRunEngine.Frame?
    )

    private val _live = MutableStateFlow<Live?>(null)
    val live: StateFlow<Live?> = _live.asStateFlow()

    /** 交给服务的待启动请求：在服务里按真正开始的时刻建引擎 */
    class Pending(val route: MockRouteItem, val create: (startMs: Long, stepsNow: Long) -> CampusRunEngine)

    @Volatile
    var pending: Pending? = null
        private set

    val isActive: Boolean get() = _live.value != null

    fun publish(frame: CampusRunEngine.Frame) {
        _live.value = _live.value?.copy(frame = frame)
    }

    /** 服务停止或切到别的模拟时调用 */
    fun end() {
        spec = RunMotionSpec.INACTIVE
        pending = null
        _live.value = null
        ActiveEnvironment.bind(emptyList())
    }

    sealed class StartResult {
        object Ok : StartResult()
        object RouteTooShort : StartResult()
    }

    /**
     * 准备并启动一次校园跑：建轨迹、取步态模板、绑定沿途快照（数据库读在 IO 线程），
     * 需要时用 root 先结束目标跑步 App，模拟开始后再把它拉起来。
     */
    suspend fun start(context: Context, plan: CampusRunPlan, route: MockRouteItem): StartResult {
        val app = LocLabApp.from(context)
        val p = plan.sanitized()
        val track = runCatching { RunTrack(route.allPoints(), p.forcedTrackMode()) }.getOrNull()
            ?: return StartResult.RouteTooShort
        val template = if (p.useGaitTemplate) GaitTemplate.decode(app.prefs.gaitTemplate) else null
        val templateEncoded = template?.encode().orEmpty()
        val pose = DeviceCarryPose.fromId(p.pose).ordinal
        val snapshots = withContext(AppDispatchers.io) {
            p.envSnapshotIds.mapNotNull { app.db.getSnapshotById(it) }
        }
        ActiveEnvironment.bind(snapshots)
        val restart = p.restartPackage.takeIf { it.isNotBlank() && app.prefs.runMode == RunMode.ROOT }
        if (restart != null && PACKAGE_RE.matches(restart)) {
            withContext(AppDispatchers.io) { RootShell.execRoot("am force-stop $restart") }
            DiagnosticLogger.log("CampusRun", "force-stopped target app before run")
        }
        _live.value = Live(route.name, p, track.mode, track.lapLength, template != null, null)
        pending = Pending(route) { startMs, stepsNow -> CampusRunEngine(p, track, startMs, stepsNow, pose, templateEncoded) }
        app.prefs.campusRunPlan = p
        app.controller.startCampusRun(route)
        if (restart != null && PACKAGE_RE.matches(restart)) {
            AppDispatchers.appScope.launch {
                delay(RESTART_DELAY_MS)
                val launch = context.packageManager.getLaunchIntentForPackage(restart)
                if (launch != null) {
                    launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.applicationContext.startActivity(launch) }
                }
            }
        }
        return StartResult.Ok
    }

    /** 服务开始时取走请求 */
    internal fun takePending(): Pending? = pending.also { pending = null }

    fun togglePause(context: Context) = MockLocationService.togglePause(context)

    private const val RESTART_DELAY_MS = 1500L
    private val PACKAGE_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
}
