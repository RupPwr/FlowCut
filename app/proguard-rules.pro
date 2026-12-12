# Add project specific ProGuard rules here.

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

-keepclassmembers @kotlinx.serialization.Serializable class * {
    <fields>;
}
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers class * {
    *** Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer $serializer;
}
-keepclassmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn kotlinx.serialization.**

# Keep enum constants for serialization and name-based lookups (e.g., LayerType in RenderModels)
-keepclassmembers enum * {
    *;
}

# Keep unified C++ JNI gateway, delegating bridges, and DTOs used by FlowCutJniBridge.cpp
-keep class com.flowcut.app.engine.nativeengine.NativeEngineBridge {
    *;
}
-keepclassmembers class com.flowcut.app.engine.nativeengine.NativeEngineBridge {
    native <methods>;
}
-keep class com.flowcut.app.engine.nativeengine.NativeEngineConfig { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeCapabilities { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeMediaMetadata { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotDiffSummary { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeAudioTrackSpec { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeVideoLayerSpec { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeLayerStats { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeDecodeMode { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSlotTransform { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeVideoPoolBridge { *; }
-keep class com.flowcut.app.engine.nativeengine.NativePreviewLayoutMath { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeTimelineSnapshotMapper { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeTimelineSnapshotData { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotVideoItem { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotAudioItem { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotTransitionItem { *; }
-keep class com.flowcut.app.engine.nativeengine.PlannedLayerAdmission { *; }
-keep class com.flowcut.app.engine.nativeengine.IncrementalVideoDiffEntry { *; }
-keep class com.flowcut.app.engine.nativeengine.IncrementalVideoDiffKind { *; }
-keep class com.flowcut.app.engine.nativeengine.NativePreviewController { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeQuirkTelemetrySync { *; }
-keep class com.flowcut.app.engine.nativeengine.PreviewAudioFocusCoordinator { *; }
-keep class com.flowcut.app.engine.nativeengine.AudioFocusGateway { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeEngineCoexistencePolicy { *; }
-keep class com.flowcut.app.engine.nativeengine.ActivePreviewBackend { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportSuspendGuard { *; }
-keep class com.flowcut.app.engine.nativeengine.NativePerformanceGovernorInfo { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotMask { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotMosaic { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotAnimation { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotKeyframe { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeSnapshotGraphicOverlayItem { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeOverlayTextureUploader { *; }
-keep class com.flowcut.app.engine.nativeengine.NativePerformanceGovernorPolicy { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportProgressState { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportEngine { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportPolicy { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportPassConfig { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportLifecycleMachine { *; }
-keep class com.flowcut.app.engine.nativeengine.NativePerfMetrics { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeRemuxResult { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeEngineCircuitBreaker { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeExportSurfaceTexture { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeBackgroundLifecycleState { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeBackgroundLifecycleState$RestoreDirective { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeTierBudgetPolicy { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeUriFdDeduplicator { *; }
-keep class com.flowcut.app.engine.AudioDspConfig { *; }
-keep class com.flowcut.app.engine.AudioEqPreset { *; }
-keep class com.flowcut.app.engine.VoiceEffect { *; }
-keep class com.flowcut.app.engine.AudioVolumeKeyframe { *; }
-keep class com.flowcut.app.engine.AudioVolumeKeyframeMath { *; }
-keep class com.flowcut.app.storage.AudioDspDraft { *; }
-keep class com.flowcut.app.storage.AudioVolumeKeyframeDraft { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeReverseVideoResult { *; }
-keep class com.flowcut.app.engine.nativeengine.NativeReverseProgressCallback { *; }
