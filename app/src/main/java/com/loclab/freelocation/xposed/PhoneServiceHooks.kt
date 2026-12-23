package com.loclab.freelocation.xposed

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IInterface
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method

/**
 * com.android.phone（ITelephony / PhoneInterfaceManager）里的系统层基站隔离 Hook：
 * 不向加固银行 App 进程注入任何东西，直接从电话服务层剥离真实基站标识与 ServiceState 小区信息；
 * 当用户启用基站模拟或环境快照时，改返回模拟小区。
 */
internal object PhoneServiceHooks {

    private val PHONE_EXEMPT = setOf(
        LocLabXposedModule.SELF_PACKAGE,
        "com.android.phone",
        "com.android.shell",
        "com.android.networkstack",
        "com.google.android.networkstack",
        "com.android.captiveportallogin"
    )

    internal fun shouldBlockPhoneCaller(uid: Int, callingPkg: String?, cfg: BridgeConfig): Boolean {
        if (uid in 0..9999 || !cfg.locActive) return false
        val base = callingPkg?.substringBefore(':')?.takeIf { it.isNotBlank() }
        if (base == null) return uid >= 10000 && cfg.targetedPackages.isEmpty()
        if (base in PHONE_EXEMPT ||
            base.startsWith("com.android.settings") ||
            base.startsWith("com.android.systemui") ||
            base.endsWith(".wirelesssettings")
        ) {
            return false
        }
        if (cfg.targetedPackages.isNotEmpty() && base !in cfg.targetedPackages) return false
        return true
    }

    private fun extractCallingPkg(service: Any?, args: Array<Any?>?, uid: Int): String? {
        if (args != null) {
            for (arg in args) {
                val s = arg as? String ?: continue
                if (s.contains('.') && !s.startsWith("android.telephony.")) return s
            }
        }
        return runCatching {
            val ctx = (runCatching { XposedHelpers.getObjectField(service, "mContext") }.getOrNull()
                ?: runCatching { XposedHelpers.getObjectField(service, "mApp") }.getOrNull()) as? Context
            ctx?.packageManager?.getPackagesForUid(uid)?.firstOrNull()
        }.getOrNull()
    }

    /** 没有任何小区信息的 CellIdentityGsm，与系统「暂无基站」时的返回一致。 */
    private fun emptyCellIdentity(cl: ClassLoader?): Any? =
        XposedHelpers.findClassIfExists("android.telephony.CellIdentityGsm", cl)?.let { cls ->
            runCatching {
                cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.getOrNull()
        }

    private fun sanitizeServiceState(state: Any?): Any? {
        state ?: return null
        return runCatching {
            XposedHelpers.callMethod(state, "createLocationInfoSanitizedCopy", true) ?: state
        }.getOrDefault(state)
    }

    fun install(cl: ClassLoader) {
        val targets = ArrayList<Class<*>>(2)
        for (name in arrayOf(
            "com.android.phone.PhoneInterfaceManager",
            "com.android.phone.HwPhoneInterfaceManager"
        )) {
            XposedHelpers.findClassIfExists(name, cl)?.let { targets.add(it) }
        }
        if (targets.isEmpty()) return

        val hideCellHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val cfg = XposedConfigReader.read()
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.thisObject, param.args, uid)
                if (!shouldBlockPhoneCaller(uid, pkg, cfg)) return
                val method = runCatching { XposedHelpers.getObjectField(param, "method") as? Method }.getOrNull()
                val rt = method?.returnType ?: return
                if (method.name == "getNeighboringCellInfo") {
                    param.setResult(ArrayList<Any>())
                    return
                }
                if (cfg.hasMockCell) {
                    val mocked = CellAndSimHooks.buildCellInfoList(cfg, cl)
                    if (List::class.java.isAssignableFrom(rt) && mocked.isNotEmpty()) {
                        param.setResult(ArrayList(mocked))
                        return
                    }
                    if (rt.name.contains("GsmCellLocation") || rt.name.contains("CellLocation")) {
                        param.setResult(CellAndSimHooks.buildGsmCellLocation(cfg))
                        return
                    }
                }
                when {
                    rt == Bundle::class.java -> param.setResult(Bundle())
                    // Android 11+ 返回 CellIdentity，框架客户端会直接调用 asCellLocation()：
                    // 给 null 会让 App 空指针闪退，必须给一个空小区（客户端随后按「无基站」返回 null）
                    rt.name == "android.telephony.CellIdentity" -> {
                        val mockedId = if (cfg.hasMockCell) {
                            CellAndSimHooks.buildCellInfoList(cfg, cl).firstOrNull()
                                ?.let { runCatching { XposedHelpers.callMethod(it, "getCellIdentity") }.getOrNull() }
                        } else null
                        (mockedId ?: emptyCellIdentity(cl))?.let { param.setResult(it) }
                    }
                    List::class.java.isAssignableFrom(rt) -> param.setResult(ArrayList<Any>())
                    rt == Void.TYPE -> param.setResult(null)
                    else -> param.setResult(null)
                }
            }
        }

        val asyncCellHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.read()
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.thisObject, param.args, uid)
                if (!shouldBlockPhoneCaller(uid, pkg, cfg)) return
                val list: List<Any> = if (cfg.hasMockCell) {
                    CellAndSimHooks.buildCellInfoList(cfg, cl)
                } else {
                    emptyList()
                }
                val cb = param.args?.firstOrNull {
                    it is IInterface && it.javaClass.name.contains("CellInfoCallback")
                }
                if (cb != null) {
                    runCatching { XposedHelpers.callMethod(cb, "onCellInfo", ArrayList(list)) }
                }
                param.setResult(null)
            }
        }

        // 无 SIM 时系统仍按周边基站的 MCC 给出国家码（如 "ca"），同样会暴露真实位置
        val countryHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null || param.getResult() !is String) return
                val cfg = XposedConfigReader.read()
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.thisObject, null, uid)
                if (!shouldBlockPhoneCaller(uid, pkg, cfg)) return
                param.setResult(if (cfg.hasMockCell) cfg.countryIso else "")
            }
        }

        val sanitizeStateHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val orig = param.getResult() ?: return
                val cfg = XposedConfigReader.read()
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.thisObject, param.args, uid)
                if (!shouldBlockPhoneCaller(uid, pkg, cfg)) return
                param.setResult(sanitizeServiceState(orig))
            }
        }

        for (cls in targets) {
            for (m in arrayOf("getAllCellInfo", "getCellLocation", "getNeighboringCellInfo")) {
                runCatching { XposedBridge.hookAllMethods(cls, m, hideCellHook) }
            }
            for (m in arrayOf("requestCellInfoUpdate", "requestCellInfoUpdateWithWorkSource")) {
                runCatching { XposedBridge.hookAllMethods(cls, m, asyncCellHook) }
            }
            runCatching { XposedBridge.hookAllMethods(cls, "getNetworkCountryIsoForPhone", countryHook) }
            for (m in arrayOf("getServiceStateForSubscriber", "getServiceStateForSlot")) {
                runCatching { XposedBridge.hookAllMethods(cls, m, sanitizeStateHook) }
            }
            runCatching { XposedBridge.log("LocLab sysphone: hooked ${cls.name}") }
        }
    }
}
