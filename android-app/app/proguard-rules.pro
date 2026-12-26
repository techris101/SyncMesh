# ProGuard / R8 rules for SyncMesh
-keep class com.syncmesh.app.MainActivity { *; }
-keep class com.syncmesh.app.calibration.** { *; }
-keep class com.syncmesh.app.protocol.** { *; }
-keep class com.syncmesh.app.service.** { *; }
-keep class com.syncmesh.app.ui.SyncMeshViewModel { public <init>(...); }
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
