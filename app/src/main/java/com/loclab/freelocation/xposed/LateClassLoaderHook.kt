package com.loclab.freelocation.xposed

import android.app.Application
import android.app.Instrumentation
import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * 加固过的 App 在 handleLoadPackage 时只有壳的代码，真正的类（含地图 SDK）要等 Application 启动过程中
 * 才由壳加载，此时按类名查找会找不到。这里在 Application.attach 之后和 onCreate 之后各回调一次
 * 当时的 ClassLoader，供按类名安装的 Hook 补装。回调可能多次触发，调用方要自己去重。
 */
internal object LateClassLoaderHook {

    fun install(onReady: (ClassLoader) -> Unit) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "attach",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) = notify(param.thisObject, onReady)
                }
            )
        }.onFailure { XposedBridge.log("LocLab late attach: ${it.message}") }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Instrumentation::class.java,
                "callApplicationOnCreate",
                Application::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) =
                        notify(param.args.getOrNull(0), onReady)
                }
            )
        }.onFailure { XposedBridge.log("LocLab late onCreate: ${it.message}") }
    }

    private fun notify(app: Any?, onReady: (ClassLoader) -> Unit) {
        val cl = (app as? Context)?.classLoader ?: return
        runCatching { onReady(cl) }
            .onFailure { XposedBridge.log("LocLab late install: ${it.message}") }
    }
}
