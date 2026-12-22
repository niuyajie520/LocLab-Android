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
        "com.ccb.longjiLife"  // 建行生活
    )

    /** 进程内能不能装 Hook。 */
    fun allowsInProcessHooks(pkg: String): Boolean = pkg !in SYSTEM_ONLY_PACKAGES

    /** 作用域里应该取消勾选的 App；作用域读不到（null）时为空。 */
    fun shouldUntick(scope: Set<String>?): List<String> =
        scope.orEmpty().filter { it in SYSTEM_ONLY_PACKAGES }.sorted()
}
