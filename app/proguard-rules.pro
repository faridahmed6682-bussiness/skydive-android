# DivePilot: no reflection-based libraries; keep app entry points explicit.
-keep class com.farid.divepilot.PilotAccessibilityService { *; }
-keep class com.farid.divepilot.CaptureService { *; }

# Shizuku UserService: instantiated by class name in the Shizuku process.
-keep class com.farid.divepilot.ShizukuShellService { *; }
-keep class com.farid.divepilot.IShizukuShellService { *; }
-keep class com.farid.divepilot.IShizukuShellService$Stub { *; }
-keep class com.farid.divepilot.IShizukuShellService$Stub$Proxy { *; }
-keep class rikka.shizuku.** { *; }
-keep class com.farid.divepilot.ScheduledAutomationReceiver { *; }
-keep class com.farid.divepilot.BootRescheduleReceiver { *; }
-keep class com.farid.divepilot.DivePilotWidgetProvider { *; }
-keep class com.farid.divepilot.DivePilotTileService { *; }
