# Keep Xposed / LSPosed / Vector entry point and self-check method intact under R8
-keep class com.loclab.freelocation.xposed.** { *; }
-keepclassmembers class com.loclab.freelocation.xposed.LocLabXposedStatus {
    public static boolean isModuleActive();
}
-keep,allowobfuscation,allowshrinking interface de.robv.android.xposed.IXposedHookLoadPackage
-dontwarn de.robv.android.xposed.**
-dontwarn com.google.android.gms.**
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Keep components and models
-keep class com.loclab.freelocation.data.model.** { *; }
-keep class com.loclab.freelocation.engine.ExternalApiReceiver { *; }
-keep class com.loclab.freelocation.engine.BootCompletedReceiver { *; }
-keep class com.loclab.freelocation.engine.MockLocationService { *; }
-keep class com.loclab.freelocation.engine.JoystickOverlayService { *; }
-keep class com.loclab.freelocation.engine.RouteRecordingService { *; }
-keep class com.loclab.freelocation.engine.LocLabTileService { *; }
# Root 下经 app_process 按类名启动，写 LSPosed 作用域
-keep class com.loclab.freelocation.engine.ScopeDbWriter { public static void main(java.lang.String[]); }
-keep class com.loclab.freelocation.ui.settings.SettingsFragment { *; }

# osmdroid reflection safety
-dontwarn org.osmdroid.**
-keep class org.osmdroid.tileprovider.** { *; }
-keep class org.osmdroid.views.** { *; }

# ktor 只在桌面 JVM 上用它判断有没有接调试器，Android 没有这个类
-dontwarn java.lang.management.**

# 开源 App 不需要混淆；保留类名和行号，问题报告里的闪退堆栈才能对上源码
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
