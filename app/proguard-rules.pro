# DivePilot: keep manifest/AIDL/Shizuku entry points & ML Kit reflection intact under R8 fullMode.
-keep class com.farid.divepilot.PilotAccessibilityService { *; }
-keep class com.farid.divepilot.CaptureService { *; }
-keep class com.farid.divepilot.LiveVoiceService { *; }
-keep class com.farid.divepilot.AgentService { *; }
-keep class com.farid.divepilot.DivePilotImeService { *; }
-keep class com.farid.divepilot.DivePilotTileService { *; }
-keep class com.farid.divepilot.CompanionTrampolineActivity { *; }

# Widgets & Broadcast Receivers
-keep class com.farid.divepilot.ScheduledAutomationReceiver { *; }
-keep class com.farid.divepilot.BootRescheduleReceiver { *; }
-keep class com.farid.divepilot.WidgetActionReceiver { *; }
-keep class com.farid.divepilot.DivePilotWidgetProvider { *; }
-keep class com.farid.divepilot.LivingCatWidgetProvider { *; }
-keep class com.farid.divepilot.QuickSkillsWidgetProvider { *; }

# Shizuku UserService: instantiated by class name in the Shizuku process.
-keep class com.farid.divepilot.ShizukuShellService { *; }
-keep class com.farid.divepilot.IShizukuShellService { *; }
-keep class com.farid.divepilot.IShizukuShellService$Stub { *; }
-keep class com.farid.divepilot.IShizukuShellService$Stub$Proxy { *; }
-keep class rikka.shizuku.** { *; }

# ML Kit text recognition reflection bindings (safe under R8 fullMode).
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_* { *; }
-dontwarn com.google.mlkit.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Real WebRTC (io.getstream:stream-webrtc-android) JNI/reflection keep rules.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Strip verbose/debug logs only in release APKs (preserves warnings & errors).
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
