package com.loclab.freelocation.xposed

/**
 * 哪些 App 不能在进程内装 Hook。
 *
 * 这些 App 启动时会做完整性自检，进程里有 Hook 就直接退出（用户反馈：勾进作用域闪退，取消就好）。
 * 对它们不注入任何东西，位置只由系统框架那一层（[SystemServerHooks]）或系统模拟定位源提供。
 * 只收录有实际闪退反馈的包名。纯 Kotlin，App 界面和 Xposed 侧共用。
 */
object InjectionPolicy {

    val SYSTEM_ONLY_PACKAGES: Set<String> = setOf(
        "com.icbc.elife",     // 工银e生活
        "com.icbc",           // 中国工商银行（SecNeo 加固，勾选作用域 SIGSEGV）
        "com.ccb.longjiLife", // 建行生活（Bangcle + SecNeo，勾选作用域直接退出）
        "com.spdbccc.app"     // 浦大喜奔（爱加密 + 32 位 ARM，勾选作用域 libart SIGSEGV）
    )

    /**
     * 系统核心进程。里面除了 `android` / `com.android.phone` 还会加载别的包
     * （如 com.android.location.fused、com.android.providers.settings），这些包绝不能装普通 App 的 Hook：
     * GnssStatus 等框架类是整个进程共用的，改了卫星数会让 system_server 数组越界崩溃、手机软重启。
     */
    private val CORE_PROCESSES = setOf("android", "system", "system_server", "com.android.phone")

    fun isCoreProcess(processName: String?): Boolean = processName in CORE_PROCESSES

    /** 进程内能不能装 Hook。 */
    fun allowsInProcessHooks(pkg: String): Boolean = pkg !in SYSTEM_ONLY_PACKAGES

    /** 作用域里应该取消勾选的 App；作用域读不到（null）时为空。 */
    fun shouldUntick(scope: Set<String>?): List<String> =
        scope.orEmpty().filter { it in SYSTEM_ONLY_PACKAGES }.sorted()
}
