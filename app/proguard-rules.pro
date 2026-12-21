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
-keep class com.loclab.freelocation.engine.LocLabTileService { *; }
-keep class com.loclab.freelocation.ui.settings.SettingsFragment { *; }

# osmdroid reflection safety
-dontwarn org.osmdroid.**
-keep class org.osmdroid.tileprovider.** { *; }
-keep class org.osmdroid.views.** { *; }
