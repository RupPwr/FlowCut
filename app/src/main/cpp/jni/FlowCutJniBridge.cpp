#include <android/bitmap.h>
#include <android/native_window_jni.h>
#include <android/surface_texture_jni.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "audio/NativeWaveformExtractor.h"
#include "codec/NativeDeviceQuirkRegistry.h"
#include "core/NativeEngine.h"
#include "core/NativeFoundationDiagnostics.h"
#include "core/NativeHandleRegistry.h"
#include "export/NativeExportSession.h"
#include "jni/NativeJvmBridge.h"
#include "media/NativeFfmpegRemuxer.h"
#include "media/NativeMetadataProbe.h"
#include "media/NativeThumbnailExtractor.h"
#include "media/NativeVideoReverser.h"

namespace {

constexpr const char* kCapabilitiesClass =
    "com/flowcut/app/engine/nativeengine/NativeCapabilities";
constexpr const char* kMetadataClass =
    "com/flowcut/app/engine/nativeengine/NativeMediaMetadata";
constexpr const char* kExportSurfaceClass =
    "com/flowcut/app/engine/nativeengine/NativeExportSurfaceTexture";
constexpr const char* kReverseResultClass =
    "com/flowcut/app/engine/nativeengine/NativeReverseVideoResult";

JavaVM* gJavaVm = nullptr;
jclass gExportSurfaceClassRef = nullptr;
jmethodID gExportSurfaceCreateMethod = nullptr;
jmethodID gExportSurfaceGetStMethod = nullptr;
jmethodID gExportSurfaceResetLatchMethod = nullptr;
jmethodID gExportSurfaceAwaitFrameMethod = nullptr;
jmethodID gExportSurfaceReleaseMethod = nullptr;

struct ThreadJniAttachGuard {
    JavaVM* vm = nullptr;
    bool attached = false;

    ~ThreadJniAttachGuard() {
        if (attached && vm != nullptr) {
            vm->DetachCurrentThread();
        }
    }
};

JNIEnv* getOrAttachJniEnv() {
    if (gJavaVm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    const jint status = gJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_OK && env != nullptr) {
        return env;
    }
    if (status == JNI_EDETACHED) {
        if (gJavaVm->AttachCurrentThread(&env, nullptr) == JNI_OK && env != nullptr) {
            thread_local ThreadJniAttachGuard tlsDetachGuard;
            tlsDetachGuard.vm = gJavaVm;
            tlsDetachGuard.attached = true;
            return env;
        }
    }
    return nullptr;
}

jstring makeSafeJString(JNIEnv* env, const std::string& value) {
    jstring str = env->NewStringUTF(value.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    return str;
}

std::string fromJString(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

std::shared_ptr<flowcut::NativeEngine> lookupEngine(jlong handle) {
    return flowcut::NativeHandleRegistry::instance().find(static_cast<flowcut::NativeEngineHandle>(handle));
}

std::shared_ptr<flowcut::NativeExportSession> lookupExportSession(jlong handle) {
    return flowcut::NativeExportHandleRegistry::instance().find(static_cast<flowcut::NativeExportHandle>(handle));
}

jfloatArray vectorToJFloatArray(JNIEnv* env, const std::vector<float>& values) {
    if (values.empty()) return nullptr;
    const jsize count = static_cast<jsize>(values.size());
    jfloatArray out = env->NewFloatArray(count);
    if (out == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    env->SetFloatArrayRegion(out, 0, count, values.data());
    return out;
}

} // namespace

namespace flowcut {

bool createExportSurfaceTexture(GLuint oesTexId, NativeExportSurfaceHandle& outHandle) {
    destroyExportSurfaceTexture(outHandle);
    if (oesTexId == 0u || gExportSurfaceClassRef == nullptr ||
        gExportSurfaceCreateMethod == nullptr || gExportSurfaceGetStMethod == nullptr) {
        return false;
    }

    JNIEnv* env = getOrAttachJniEnv();
    if (env == nullptr) return false;

    jobject localHelper = env->CallStaticObjectMethod(
        gExportSurfaceClassRef,
        gExportSurfaceCreateMethod,
        static_cast<jint>(oesTexId)
    );
    if (env->ExceptionCheck() || localHelper == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }

    jobject localSt = env->CallObjectMethod(localHelper, gExportSurfaceGetStMethod);
    if (env->ExceptionCheck() || localSt == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (gExportSurfaceReleaseMethod != nullptr) {
            env->CallVoidMethod(localHelper, gExportSurfaceReleaseMethod);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        env->DeleteLocalRef(localHelper);
        return false;
    }

    ASurfaceTexture* nativeSt = ASurfaceTexture_fromSurfaceTexture(env, localSt);
    env->DeleteLocalRef(localSt);
    if (nativeSt == nullptr) {
        if (gExportSurfaceReleaseMethod != nullptr) {
            env->CallVoidMethod(localHelper, gExportSurfaceReleaseMethod);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        env->DeleteLocalRef(localHelper);
        return false;
    }

    ANativeWindow* window = ASurfaceTexture_acquireANativeWindow(nativeSt);
    if (window == nullptr) {
        ASurfaceTexture_release(nativeSt);
        if (gExportSurfaceReleaseMethod != nullptr) {
            env->CallVoidMethod(localHelper, gExportSurfaceReleaseMethod);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        env->DeleteLocalRef(localHelper);
        return false;
    }

    jobject globalHelper = env->NewGlobalRef(localHelper);
    env->DeleteLocalRef(localHelper);
    if (globalHelper == nullptr) {
        ANativeWindow_release(window);
        ASurfaceTexture_release(nativeSt);
        return false;
    }

    outHandle.helperGlobalRef = globalHelper;
    outHandle.surfaceTexture = nativeSt;
    outHandle.nativeWindow = window;
    return true;
}

void resetExportSurfaceLatch(const NativeExportSurfaceHandle& handle) {
    if (handle.helperGlobalRef == nullptr || gExportSurfaceResetLatchMethod == nullptr) return;
    JNIEnv* env = getOrAttachJniEnv();
    if (env == nullptr) return;
    env->CallVoidMethod(handle.helperGlobalRef, gExportSurfaceResetLatchMethod);
    if (env->ExceptionCheck()) env->ExceptionClear();
}

bool awaitExportSurfaceFrame(const NativeExportSurfaceHandle& handle, int64_t timeoutMs) {
    if (handle.helperGlobalRef == nullptr || gExportSurfaceAwaitFrameMethod == nullptr) return false;
    JNIEnv* env = getOrAttachJniEnv();
    if (env == nullptr) return false;
    const jboolean ok = env->CallBooleanMethod(
        handle.helperGlobalRef,
        gExportSurfaceAwaitFrameMethod,
        static_cast<jlong>(timeoutMs)
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return ok == JNI_TRUE;
}

void destroyExportSurfaceTexture(NativeExportSurfaceHandle& handle) {
    if (handle.nativeWindow != nullptr) {
        ANativeWindow_release(handle.nativeWindow);
        handle.nativeWindow = nullptr;
    }
    if (handle.surfaceTexture != nullptr) {
        ASurfaceTexture_release(handle.surfaceTexture);
        handle.surfaceTexture = nullptr;
    }
    if (handle.helperGlobalRef != nullptr) {
        if (JNIEnv* env = getOrAttachJniEnv()) {
            if (gExportSurfaceReleaseMethod != nullptr) {
                env->CallVoidMethod(handle.helperGlobalRef, gExportSurfaceReleaseMethod);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            env->DeleteGlobalRef(handle.helperGlobalRef);
        }
        handle.helperGlobalRef = nullptr;
    }
}

} // namespace flowcut

/**
 * Unified single JNI bridge for `com.flowcut.app.engine.nativeengine.NativeEngineBridge`.
 * All session handles are resolved via thread-safe `NativeHandleRegistry` (zero raw pointer casts).
 */
extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /* reserved */) {
    gJavaVm = vm;
    JNIEnv* env = nullptr;
    if (vm != nullptr && vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env != nullptr) {
        jclass localCls = env->FindClass(kExportSurfaceClass);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            localCls = nullptr;
        }
        if (localCls != nullptr) {
            gExportSurfaceClassRef = static_cast<jclass>(env->NewGlobalRef(localCls));
            gExportSurfaceCreateMethod = env->GetStaticMethodID(
                localCls,
                "create",
                "(I)Lcom/flowcut/app/engine/nativeengine/NativeExportSurfaceTexture;"
            );
            gExportSurfaceGetStMethod = env->GetMethodID(
                localCls,
                "getSurfaceTexture",
                "()Landroid/graphics/SurfaceTexture;"
            );
            gExportSurfaceResetLatchMethod = env->GetMethodID(localCls, "resetLatch", "()V");
            gExportSurfaceAwaitFrameMethod = env->GetMethodID(localCls, "awaitFrame", "(J)Z");
            gExportSurfaceReleaseMethod = env->GetMethodID(localCls, "release", "()V");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                if (gExportSurfaceClassRef != nullptr) {
                    env->DeleteGlobalRef(gExportSurfaceClassRef);
                    gExportSurfaceClassRef = nullptr;
                }
                gExportSurfaceCreateMethod = nullptr;
                gExportSurfaceGetStMethod = nullptr;
                gExportSurfaceResetLatchMethod = nullptr;
                gExportSurfaceAwaitFrameMethod = nullptr;
                gExportSurfaceReleaseMethod = nullptr;
            }
            env->DeleteLocalRef(localCls);
        }
    }
    return JNI_VERSION_1_6;
}

// =========================================================================
// Session Lifecycle & Capabilities
// =========================================================================

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeCreateSession(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return static_cast<jlong>(flowcut::NativeHandleRegistry::instance().createEngine());
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeDestroySession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    flowcut::NativeHandleRegistry::instance().destroyEngine(
        static_cast<flowcut::NativeEngineHandle>(handle)
    );
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSuspendForExport(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->suspendForExport();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeResumeAfterExport(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->resumeAfterExport();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSuspendForBackground(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->suspendForBackground();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeResumeFromBackground(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->resumeFromBackground();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeTrimMemory(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint level
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->trimMemory(static_cast<int32_t>(level));
}

JNIEXPORT jstring JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRunFoundationDiagnostics(
    JNIEnv* env,
    jobject /* thiz */
) {
    const std::string report = flowcut::NativeFoundationDiagnostics::runAllChecks();
    return makeSafeJString(env, report);
}

JNIEXPORT jobject JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetCapabilities(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    jclass cls = env->FindClass(kCapabilitiesClass);
    if (cls == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    jmethodID ctor = env->GetMethodID(cls, "<init>", "(ZZZLjava/lang/String;Ljava/lang/String;)V");
    if (ctor == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    flowcut::NativeEngineCapabilities caps;
    if (auto engine = lookupEngine(handle)) {
        caps = engine->queryCapabilities();
    } else {
        auto temp = flowcut::NativeEngine::createShared();
        caps = temp->queryCapabilities();
        temp->shutdown();
    }

    jstring jAbi = makeSafeJString(env, caps.activeAbi);
    jstring jOboeVer = makeSafeJString(env, caps.oboeVersion);
    jobject obj = env->NewObject(
        cls,
        ctor,
        JNI_TRUE,
        caps.hasFfmpeg ? JNI_TRUE : JNI_FALSE,
        caps.oboeAvailable ? JNI_TRUE : JNI_FALSE,
        jAbi,
        jOboeVer
    );

    if (jAbi != nullptr) env->DeleteLocalRef(jAbi);
    if (jOboeVer != nullptr) env->DeleteLocalRef(jOboeVer);
    env->DeleteLocalRef(cls);

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        if (obj != nullptr) env->DeleteLocalRef(obj);
        return nullptr;
    }
    return obj;
}

JNIEXPORT jobject JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeProbeMediaMetadata(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length
) {
    const flowcut::NativeMediaMetadataResult meta =
        flowcut::NativeMetadataProbe::probeFromFd(static_cast<int>(fd), static_cast<int64_t>(length));
    if (!meta.valid) return nullptr;

    jclass cls = env->FindClass(kMetadataClass);
    if (cls == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }

    jmethodID ctor = env->GetMethodID(cls, "<init>", "(IIJFILjava/lang/String;IIZZIZZJJ)V");
    if (ctor == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    jstring jCodec = makeSafeJString(env, meta.videoCodec);
    jobject obj = env->NewObject(
        cls,
        ctor,
        static_cast<jint>(meta.width),
        static_cast<jint>(meta.height),
        static_cast<jlong>(meta.durationUs),
        static_cast<jfloat>(meta.fps),
        static_cast<jint>(meta.rotation),
        jCodec,
        static_cast<jint>(meta.audioSampleRate),
        static_cast<jint>(meta.audioChannels),
        meta.hasAudio ? JNI_TRUE : JNI_FALSE,
        meta.usedFfmpeg ? JNI_TRUE : JNI_FALSE,
        static_cast<jint>(meta.bitDepth),
        meta.isHdr ? JNI_TRUE : JNI_FALSE,
        meta.hasVideo ? JNI_TRUE : JNI_FALSE,
        static_cast<jlong>(meta.videoDurationUs),
        static_cast<jlong>(meta.audioDurationUs)
    );

    if (jCodec != nullptr) env->DeleteLocalRef(jCodec);
    env->DeleteLocalRef(cls);

    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        if (obj != nullptr) env->DeleteLocalRef(obj);
        return nullptr;
    }
    return obj;
}

// =========================================================================
// Native FFmpeg Audio Waveform Extraction
// =========================================================================

JNIEXPORT jfloatArray JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractWaveformPeaks(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length,
    jint targetSamples
) {
    if (fd < 0 || targetSamples <= 0) return nullptr;
    const std::vector<float> peaks = flowcut::NativeWaveformExtractor::extractFromFd(
        static_cast<int>(fd),
        static_cast<int64_t>(length),
        static_cast<int32_t>(targetSamples)
    );
    return vectorToJFloatArray(env, peaks);
}

JNIEXPORT jfloatArray JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractWaveformPeaksFromPath(
    JNIEnv* env,
    jobject /* thiz */,
    jstring filePath,
    jint targetSamples
) {
    if (filePath == nullptr || targetSamples <= 0) return nullptr;
    const char* utfPath = env->GetStringUTFChars(filePath, nullptr);
    if (utfPath == nullptr) return nullptr;
    std::string path(utfPath);
    env->ReleaseStringUTFChars(filePath, utfPath);

    const std::vector<float> peaks = flowcut::NativeWaveformExtractor::extractFromPath(
        path,
        static_cast<int32_t>(targetSamples)
    );
    return vectorToJFloatArray(env, peaks);
}

// =========================================================================
// Versioned TimelineSnapshot & Incremental Diff
// =========================================================================

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeApplyTimelineSnapshot(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject directByteBuffer,
    jint byteLength,
    jintArray outDiffSummary
) {
    auto engine = lookupEngine(handle);
    if (!engine || directByteBuffer == nullptr || byteLength <= 0) {
        return JNI_FALSE;
    }

    void* addr = env->GetDirectBufferAddress(directByteBuffer);
    const jlong capacity = env->GetDirectBufferCapacity(directByteBuffer);
    if (addr == nullptr || capacity < static_cast<jlong>(byteLength)) {
        return JNI_FALSE;
    }

    const flowcut::NativeSnapshotDiff diff = engine->applyTimelineSnapshot(
        static_cast<const uint8_t*>(addr),
        static_cast<size_t>(byteLength)
    );

    if (outDiffSummary != nullptr && env->GetArrayLength(outDiffSummary) >= 5) {
        jint summary[5] = {
            diff.applied ? 1 : 0,
            static_cast<jint>(diff.addedCount),
            static_cast<jint>(diff.removedCount),
            static_cast<jint>(diff.mediaChangedCount),
            static_cast<jint>(diff.transformOrParamsOnlyCount)
        };
        env->SetIntArrayRegion(outDiffSummary, 0, 5, summary);
    }

    return diff.applied ? JNI_TRUE : JNI_FALSE;
}

// =========================================================================
// Dedicated C++ EGL 1.5 / GLES 3.0 Render Thread Display Surface Lifecycle
// =========================================================================

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeAttachDisplaySurface(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject surface,
    jint width,
    jint height,
    jint shortSideCapPx,
    jintArray outOesTexIds
) {
    auto engine = lookupEngine(handle);
    if (!engine || surface == nullptr) return JNI_FALSE;

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return JNI_FALSE;

    constexpr int32_t kMaxSurfaceSlots = flowcut::NativeSurfaceSlotManager::kTotalSurfaceSlots;
    int32_t texIds[kMaxSurfaceSlots] = {0, 0, 0, 0, 0, 0};
    const bool ok = engine->attachDisplaySurface(
        window,
        static_cast<int32_t>(width),
        static_cast<int32_t>(height),
        static_cast<int32_t>(shortSideCapPx),
        texIds,
        kMaxSurfaceSlots
    );
    ANativeWindow_release(window);

    if (ok && outOesTexIds != nullptr) {
        const jsize outLen = env->GetArrayLength(outOesTexIds);
        const jsize copyCount = std::min<jsize>(outLen, static_cast<jsize>(kMaxSurfaceSlots));
        if (copyCount > 0) {
            jint jIds[kMaxSurfaceSlots];
            for (jsize i = 0; i < copyCount; ++i) {
                jIds[i] = static_cast<jint>(texIds[i]);
            }
            env->SetIntArrayRegion(outOesTexIds, 0, copyCount, jIds);
        }
    }

    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeResizeDisplaySurface(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint width,
    jint height,
    jint shortSideCapPx
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->resizeDisplaySurface(
        static_cast<int32_t>(width),
        static_cast<int32_t>(height),
        static_cast<int32_t>(shortSideCapPx)
    );
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeDetachDisplaySurface(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->detachDisplaySurface();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRequestRender(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->requestRender();
}

// =========================================================================
// Unlimited Multi-Track FFmpeg Audio & Master Clock
// =========================================================================

namespace {

bool parseAudioTrackSpecsFromJni(
    JNIEnv* env,
    jintArray fds,
    jlongArray lengths,
    jlongArray timelineStartsUs,
    jlongArray timelineEndsUs,
    jlongArray sourceInsUs,
    jfloatArray volumes,
    jbooleanArray mutedFlags,
    jlongArray fadeInsUs,
    jlongArray fadeOutsUs,
    jfloatArray speeds,
    jintArray trackKinds,
    jfloatArray eqBandsFlat,
    jintArray voiceEffects,
    jfloatArray noiseReductions,
    jbooleanArray autoDuckFlags,
    jfloatArray duckAmounts,
    jintArray volKfOffsets,
    jintArray volKfCounts,
    jlongArray volKfTimesMs,
    jfloatArray volKfValues,
    jobjectArray itemIds,
    std::vector<flowcut::NativeAudioTrackSpec>& outSpecs
) {
    outSpecs.clear();
    if (fds == nullptr || lengths == nullptr || timelineStartsUs == nullptr ||
        timelineEndsUs == nullptr || sourceInsUs == nullptr || volumes == nullptr || mutedFlags == nullptr) {
        return false;
    }

    const jsize n = env->GetArrayLength(fds);
    if (n < 0 ||
        env->GetArrayLength(lengths) != n ||
        env->GetArrayLength(timelineStartsUs) != n ||
        env->GetArrayLength(timelineEndsUs) != n ||
        env->GetArrayLength(sourceInsUs) != n ||
        env->GetArrayLength(volumes) != n ||
        env->GetArrayLength(mutedFlags) != n) {
        return false;
    }

    // Strict parallel-array length validation for optional & DSP arrays:
    // If provided (non-null), every array MUST match the exact expected length.
    if (fadeInsUs != nullptr && env->GetArrayLength(fadeInsUs) != n) return false;
    if (fadeOutsUs != nullptr && env->GetArrayLength(fadeOutsUs) != n) return false;
    if (speeds != nullptr && env->GetArrayLength(speeds) != n) return false;
    if (trackKinds != nullptr && env->GetArrayLength(trackKinds) != n) return false;

    const int64_t expectedEqLen = static_cast<int64_t>(n) * flowcut::NativeAudioDspConfig::kEqBandCount;
    if (eqBandsFlat != nullptr && static_cast<int64_t>(env->GetArrayLength(eqBandsFlat)) != expectedEqLen) return false;
    if (voiceEffects != nullptr && env->GetArrayLength(voiceEffects) != n) return false;
    if (noiseReductions != nullptr && env->GetArrayLength(noiseReductions) != n) return false;
    if (autoDuckFlags != nullptr && env->GetArrayLength(autoDuckFlags) != n) return false;
    if (duckAmounts != nullptr && env->GetArrayLength(duckAmounts) != n) return false;

    const bool hasVolKfMeta = (volKfOffsets != nullptr || volKfCounts != nullptr);
    if (hasVolKfMeta) {
        if (volKfOffsets == nullptr || volKfCounts == nullptr ||
            env->GetArrayLength(volKfOffsets) != n ||
            env->GetArrayLength(volKfCounts) != n) {
            return false;
        }
    }
    jsize totalKfCount = 0;
    if (volKfTimesMs != nullptr || volKfValues != nullptr) {
        if (volKfTimesMs == nullptr || volKfValues == nullptr) return false;
        totalKfCount = env->GetArrayLength(volKfTimesMs);
        if (totalKfCount < 0 || env->GetArrayLength(volKfValues) != totalKfCount) return false;
    }
    if (itemIds != nullptr && env->GetArrayLength(itemIds) != n) return false;

    if (n == 0) {
        return true;
    }

    jint* fdElems = env->GetIntArrayElements(fds, nullptr);
    jlong* lenElems = env->GetLongArrayElements(lengths, nullptr);
    jlong* startElems = env->GetLongArrayElements(timelineStartsUs, nullptr);
    jlong* endElems = env->GetLongArrayElements(timelineEndsUs, nullptr);
    jlong* srcInElems = env->GetLongArrayElements(sourceInsUs, nullptr);
    jfloat* volElems = env->GetFloatArrayElements(volumes, nullptr);
    jboolean* muteElems = env->GetBooleanArrayElements(mutedFlags, nullptr);
    jlong* fadeInElems = fadeInsUs ? env->GetLongArrayElements(fadeInsUs, nullptr) : nullptr;
    jlong* fadeOutElems = fadeOutsUs ? env->GetLongArrayElements(fadeOutsUs, nullptr) : nullptr;
    jfloat* speedElems = speeds ? env->GetFloatArrayElements(speeds, nullptr) : nullptr;
    jint* kindElems = trackKinds ? env->GetIntArrayElements(trackKinds, nullptr) : nullptr;

    jfloat* eqElems = eqBandsFlat ? env->GetFloatArrayElements(eqBandsFlat, nullptr) : nullptr;
    jint* voiceElems = voiceEffects ? env->GetIntArrayElements(voiceEffects, nullptr) : nullptr;
    jfloat* nrElems = noiseReductions ? env->GetFloatArrayElements(noiseReductions, nullptr) : nullptr;
    jboolean* duckFlagElems = autoDuckFlags ? env->GetBooleanArrayElements(autoDuckFlags, nullptr) : nullptr;
    jfloat* duckAmtElems = duckAmounts ? env->GetFloatArrayElements(duckAmounts, nullptr) : nullptr;

    jint* kfOffElems = hasVolKfMeta ? env->GetIntArrayElements(volKfOffsets, nullptr) : nullptr;
    jint* kfCntElems = hasVolKfMeta ? env->GetIntArrayElements(volKfCounts, nullptr) : nullptr;
    jlong* kfTimeElems = (totalKfCount > 0 && volKfTimesMs) ? env->GetLongArrayElements(volKfTimesMs, nullptr) : nullptr;
    jfloat* kfValElems = (totalKfCount > 0 && volKfValues) ? env->GetFloatArrayElements(volKfValues, nullptr) : nullptr;

    bool valid = (fdElems && lenElems && startElems && endElems && srcInElems && volElems && muteElems);
    if (valid) {
        outSpecs.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            flowcut::NativeAudioTrackSpec s;
            s.fd = static_cast<int>(fdElems[i]);
            s.length = static_cast<int64_t>(lenElems[i]);
            s.timelineStartUs = static_cast<int64_t>(startElems[i]);
            s.timelineEndUs = static_cast<int64_t>(endElems[i]);
            s.sourceInUs = static_cast<int64_t>(srcInElems[i]);
            s.volume = static_cast<float>(volElems[i]);
            s.muted = (muteElems[i] == JNI_TRUE);
            s.fadeInUs = fadeInElems ? static_cast<int64_t>(fadeInElems[i]) : 0;
            s.fadeOutUs = fadeOutElems ? static_cast<int64_t>(fadeOutElems[i]) : 0;
            s.speed = speedElems ? static_cast<float>(speedElems[i]) : 1.0f;
            s.trackKind = kindElems ? static_cast<int32_t>(kindElems[i]) : 0;
            if (itemIds != nullptr) {
                auto* jItemId = static_cast<jstring>(env->GetObjectArrayElement(itemIds, i));
                if (jItemId != nullptr) {
                    s.itemId = fromJString(env, jItemId);
                    env->DeleteLocalRef(jItemId);
                }
            }

            if (eqElems) {
                const size_t base = static_cast<size_t>(i) * flowcut::NativeAudioDspConfig::kEqBandCount;
                for (size_t b = 0; b < static_cast<size_t>(flowcut::NativeAudioDspConfig::kEqBandCount); ++b) {
                    s.dsp.eqBandsDb[b] = static_cast<float>(eqElems[base + b]);
                }
            }
            if (voiceElems) s.dsp.voiceEffect = static_cast<int32_t>(voiceElems[i]);
            if (nrElems) s.dsp.noiseReduction = static_cast<float>(nrElems[i]);
            if (duckFlagElems) s.dsp.autoDuck = (duckFlagElems[i] == JNI_TRUE);
            if (duckAmtElems) s.dsp.duckAmount = static_cast<float>(duckAmtElems[i]);
            s.dsp.sanitize();

            if (kfOffElems && kfCntElems) {
                const jint off = kfOffElems[i];
                const jint cnt = kfCntElems[i];
                if (off < 0 || cnt < 0 || off > totalKfCount || cnt > (totalKfCount - off)) {
                    valid = false;
                    break;
                }
                if (cnt > 0 && kfTimeElems && kfValElems) {
                    s.volumeKeyframes.reserve(static_cast<size_t>(cnt));
                    for (jint k = 0; k < cnt; ++k) {
                        flowcut::NativeAudioVolumeKeyframe kf;
                        kf.localTimeMs = static_cast<int64_t>(kfTimeElems[off + k]);
                        kf.volume = static_cast<float>(kfValElems[off + k]);
                        s.volumeKeyframes.push_back(kf);
                    }
                }
            }

            outSpecs.push_back(std::move(s));
        }
    }

    if (fdElems) env->ReleaseIntArrayElements(fds, fdElems, JNI_ABORT);
    if (lenElems) env->ReleaseLongArrayElements(lengths, lenElems, JNI_ABORT);
    if (startElems) env->ReleaseLongArrayElements(timelineStartsUs, startElems, JNI_ABORT);
    if (endElems) env->ReleaseLongArrayElements(timelineEndsUs, endElems, JNI_ABORT);
    if (srcInElems) env->ReleaseLongArrayElements(sourceInsUs, srcInElems, JNI_ABORT);
    if (volElems) env->ReleaseFloatArrayElements(volumes, volElems, JNI_ABORT);
    if (muteElems) env->ReleaseBooleanArrayElements(mutedFlags, muteElems, JNI_ABORT);
    if (fadeInElems) env->ReleaseLongArrayElements(fadeInsUs, fadeInElems, JNI_ABORT);
    if (fadeOutElems) env->ReleaseLongArrayElements(fadeOutsUs, fadeOutElems, JNI_ABORT);
    if (speedElems) env->ReleaseFloatArrayElements(speeds, speedElems, JNI_ABORT);
    if (kindElems) env->ReleaseIntArrayElements(trackKinds, kindElems, JNI_ABORT);
    if (eqElems) env->ReleaseFloatArrayElements(eqBandsFlat, eqElems, JNI_ABORT);
    if (voiceElems) env->ReleaseIntArrayElements(voiceEffects, voiceElems, JNI_ABORT);
    if (nrElems) env->ReleaseFloatArrayElements(noiseReductions, nrElems, JNI_ABORT);
    if (duckFlagElems) env->ReleaseBooleanArrayElements(autoDuckFlags, duckFlagElems, JNI_ABORT);
    if (duckAmtElems) env->ReleaseFloatArrayElements(duckAmounts, duckAmtElems, JNI_ABORT);
    if (kfOffElems) env->ReleaseIntArrayElements(volKfOffsets, kfOffElems, JNI_ABORT);
    if (kfCntElems) env->ReleaseIntArrayElements(volKfCounts, kfCntElems, JNI_ABORT);
    if (kfTimeElems) env->ReleaseLongArrayElements(volKfTimesMs, kfTimeElems, JNI_ABORT);
    if (kfValElems) env->ReleaseFloatArrayElements(volKfValues, kfValElems, JNI_ABORT);

    if (!valid) {
        outSpecs.clear();
    }
    return valid;
}

} // namespace

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeConfigureAudioTracks(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jintArray fds,
    jlongArray lengths,
    jlongArray timelineStartsUs,
    jlongArray timelineEndsUs,
    jlongArray sourceInsUs,
    jfloatArray volumes,
    jbooleanArray mutedFlags,
    jlongArray fadeInsUs,
    jlongArray fadeOutsUs,
    jfloatArray speeds,
    jintArray trackKinds,
    jfloatArray eqBandsFlat,
    jintArray voiceEffects,
    jfloatArray noiseReductions,
    jbooleanArray autoDuckFlags,
    jfloatArray duckAmounts,
    jintArray volKfOffsets,
    jintArray volKfCounts,
    jlongArray volKfTimesMs,
    jfloatArray volKfValues,
    jobjectArray itemIds
) {
    auto engine = lookupEngine(handle);
    if (!engine) return JNI_FALSE;
    std::vector<flowcut::NativeAudioTrackSpec> specs;
    if (!parseAudioTrackSpecsFromJni(
            env, fds, lengths, timelineStartsUs, timelineEndsUs, sourceInsUs,
            volumes, mutedFlags, fadeInsUs, fadeOutsUs, speeds, trackKinds,
            eqBandsFlat, voiceEffects, noiseReductions, autoDuckFlags, duckAmounts,
            volKfOffsets, volKfCounts, volKfTimesMs, volKfValues, itemIds, specs
        )) {
        return JNI_FALSE;
    }
    return engine->configureAudioTracks(specs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeUpdateAudioTrackParams(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray volumes,
    jbooleanArray mutedFlags,
    jlongArray fadeInsUs,
    jlongArray fadeOutsUs,
    jfloatArray eqBandsFlat,
    jintArray voiceEffects,
    jfloatArray noiseReductions,
    jbooleanArray autoDuckFlags,
    jfloatArray duckAmounts,
    jintArray volKfOffsets,
    jintArray volKfCounts,
    jlongArray volKfTimesMs,
    jfloatArray volKfValues,
    jobjectArray itemIds
) {
    auto engine = lookupEngine(handle);
    if (!engine) return JNI_FALSE;
    if (volumes == nullptr || mutedFlags == nullptr) return JNI_FALSE;

    const jsize n = env->GetArrayLength(volumes);
    if (n < 0 || env->GetArrayLength(mutedFlags) != n) return JNI_FALSE;
    if (fadeInsUs != nullptr && env->GetArrayLength(fadeInsUs) != n) return JNI_FALSE;
    if (fadeOutsUs != nullptr && env->GetArrayLength(fadeOutsUs) != n) return JNI_FALSE;

    const int64_t expectedEqLen = static_cast<int64_t>(n) * flowcut::NativeAudioDspConfig::kEqBandCount;
    if (eqBandsFlat != nullptr && static_cast<int64_t>(env->GetArrayLength(eqBandsFlat)) != expectedEqLen) return JNI_FALSE;
    if (voiceEffects != nullptr && env->GetArrayLength(voiceEffects) != n) return JNI_FALSE;
    if (noiseReductions != nullptr && env->GetArrayLength(noiseReductions) != n) return JNI_FALSE;
    if (autoDuckFlags != nullptr && env->GetArrayLength(autoDuckFlags) != n) return JNI_FALSE;
    if (duckAmounts != nullptr && env->GetArrayLength(duckAmounts) != n) return JNI_FALSE;

    const bool hasVolKfMeta = (volKfOffsets != nullptr || volKfCounts != nullptr);
    if (hasVolKfMeta) {
        if (volKfOffsets == nullptr || volKfCounts == nullptr ||
            env->GetArrayLength(volKfOffsets) != n ||
            env->GetArrayLength(volKfCounts) != n) {
            return JNI_FALSE;
        }
    }
    jsize totalKfCount = 0;
    if (volKfTimesMs != nullptr || volKfValues != nullptr) {
        if (volKfTimesMs == nullptr || volKfValues == nullptr) return JNI_FALSE;
        totalKfCount = env->GetArrayLength(volKfTimesMs);
        if (totalKfCount < 0 || env->GetArrayLength(volKfValues) != totalKfCount) return JNI_FALSE;
    }
    if (itemIds != nullptr && env->GetArrayLength(itemIds) != n) return JNI_FALSE;

    std::vector<flowcut::NativeAudioTrackSpec> specs;
    if (n > 0) {
        jfloat* volElems = env->GetFloatArrayElements(volumes, nullptr);
        jboolean* muteElems = env->GetBooleanArrayElements(mutedFlags, nullptr);
        jlong* fadeInElems = fadeInsUs ? env->GetLongArrayElements(fadeInsUs, nullptr) : nullptr;
        jlong* fadeOutElems = fadeOutsUs ? env->GetLongArrayElements(fadeOutsUs, nullptr) : nullptr;
        jfloat* eqElems = eqBandsFlat ? env->GetFloatArrayElements(eqBandsFlat, nullptr) : nullptr;
        jint* voiceElems = voiceEffects ? env->GetIntArrayElements(voiceEffects, nullptr) : nullptr;
        jfloat* nrElems = noiseReductions ? env->GetFloatArrayElements(noiseReductions, nullptr) : nullptr;
        jboolean* duckFlagElems = autoDuckFlags ? env->GetBooleanArrayElements(autoDuckFlags, nullptr) : nullptr;
        jfloat* duckAmtElems = duckAmounts ? env->GetFloatArrayElements(duckAmounts, nullptr) : nullptr;
        jint* kfOffElems = hasVolKfMeta ? env->GetIntArrayElements(volKfOffsets, nullptr) : nullptr;
        jint* kfCntElems = hasVolKfMeta ? env->GetIntArrayElements(volKfCounts, nullptr) : nullptr;
        jlong* kfTimeElems = (totalKfCount > 0 && volKfTimesMs) ? env->GetLongArrayElements(volKfTimesMs, nullptr) : nullptr;
        jfloat* kfValElems = (totalKfCount > 0 && volKfValues) ? env->GetFloatArrayElements(volKfValues, nullptr) : nullptr;

        bool valid = (volElems != nullptr && muteElems != nullptr);
        if (valid) {
            specs.reserve(static_cast<size_t>(n));
            for (jsize i = 0; i < n; ++i) {
                flowcut::NativeAudioTrackSpec s;
                s.volume = static_cast<float>(volElems[i]);
                s.muted = (muteElems[i] == JNI_TRUE);
                s.fadeInUs = fadeInElems ? static_cast<int64_t>(fadeInElems[i]) : 0;
                s.fadeOutUs = fadeOutElems ? static_cast<int64_t>(fadeOutElems[i]) : 0;
                if (itemIds != nullptr) {
                    auto* jItemId = static_cast<jstring>(env->GetObjectArrayElement(itemIds, i));
                    if (jItemId != nullptr) {
                        s.itemId = fromJString(env, jItemId);
                        env->DeleteLocalRef(jItemId);
                    }
                }
                if (eqElems) {
                    const size_t base = static_cast<size_t>(i) * flowcut::NativeAudioDspConfig::kEqBandCount;
                    for (size_t b = 0; b < static_cast<size_t>(flowcut::NativeAudioDspConfig::kEqBandCount); ++b) {
                        s.dsp.eqBandsDb[b] = static_cast<float>(eqElems[base + b]);
                    }
                }
                if (voiceElems) s.dsp.voiceEffect = static_cast<int32_t>(voiceElems[i]);
                if (nrElems) s.dsp.noiseReduction = static_cast<float>(nrElems[i]);
                if (duckFlagElems) s.dsp.autoDuck = (duckFlagElems[i] == JNI_TRUE);
                if (duckAmtElems) s.dsp.duckAmount = static_cast<float>(duckAmtElems[i]);
                s.dsp.sanitize();

                if (kfOffElems && kfCntElems) {
                    const jint off = kfOffElems[i];
                    const jint cnt = kfCntElems[i];
                    if (off < 0 || cnt < 0 || off > totalKfCount || cnt > (totalKfCount - off)) {
                        valid = false;
                        break;
                    }
                    if (cnt > 0 && kfTimeElems && kfValElems) {
                        s.volumeKeyframes.reserve(static_cast<size_t>(cnt));
                        for (jint k = 0; k < cnt; ++k) {
                            flowcut::NativeAudioVolumeKeyframe kf;
                            kf.localTimeMs = static_cast<int64_t>(kfTimeElems[off + k]);
                            kf.volume = static_cast<float>(kfValElems[off + k]);
                            s.volumeKeyframes.push_back(kf);
                        }
                    }
                }
                specs.push_back(std::move(s));
            }
        }

        if (volElems) env->ReleaseFloatArrayElements(volumes, volElems, JNI_ABORT);
        if (muteElems) env->ReleaseBooleanArrayElements(mutedFlags, muteElems, JNI_ABORT);
        if (fadeInElems) env->ReleaseLongArrayElements(fadeInsUs, fadeInElems, JNI_ABORT);
        if (fadeOutElems) env->ReleaseLongArrayElements(fadeOutsUs, fadeOutElems, JNI_ABORT);
        if (eqElems) env->ReleaseFloatArrayElements(eqBandsFlat, eqElems, JNI_ABORT);
        if (voiceElems) env->ReleaseIntArrayElements(voiceEffects, voiceElems, JNI_ABORT);
        if (nrElems) env->ReleaseFloatArrayElements(noiseReductions, nrElems, JNI_ABORT);
        if (duckFlagElems) env->ReleaseBooleanArrayElements(autoDuckFlags, duckFlagElems, JNI_ABORT);
        if (duckAmtElems) env->ReleaseFloatArrayElements(duckAmounts, duckAmtElems, JNI_ABORT);
        if (kfOffElems) env->ReleaseIntArrayElements(volKfOffsets, kfOffElems, JNI_ABORT);
        if (kfCntElems) env->ReleaseIntArrayElements(volKfCounts, kfCntElems, JNI_ABORT);
        if (kfTimeElems) env->ReleaseLongArrayElements(volKfTimesMs, kfTimeElems, JNI_ABORT);
        if (kfValElems) env->ReleaseFloatArrayElements(volKfValues, kfValElems, JNI_ABORT);

        if (!valid) return JNI_FALSE;
    }

    return engine->updateAudioTrackParams(specs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativePlay(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return JNI_FALSE;
    return engine->play() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativePause(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->pause();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSeekTo(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong timelineUs
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->seekTo(static_cast<int64_t>(timelineUs));
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSetScrubbing(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jboolean isScrubbing
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->setScrubbing(isScrubbing == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSetPlaybackRate(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jfloat rate
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->setPlaybackRate(static_cast<float>(rate));
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSetAudioDuckGain(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jfloat gain
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->setAudioDuckGain(static_cast<float>(gain));
}

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetMasterClockUs(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return 0L;
    return static_cast<jlong>(engine->getMasterClockUs());
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeReleaseAudio(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->releaseAudio();
}

// =========================================================================
// Multi-Track Video Decoder Pool (Dual-Slot Main + 4 Visible PiP)
// =========================================================================

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeConfigureVideoPool(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint maxHwDecoders
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->configureVideoPool(static_cast<int32_t>(maxHwDecoders));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeAttachVideoLayer(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint layerId,
    jboolean isMain,
    jint zOrder,
    jint slotIndex,
    jint fd,
    jlong length,
    jlong timelineStartUs,
    jlong timelineEndUs,
    jlong sourceInUs,
    jfloat playbackRate,
    jfloat targetMaxFps,
    jboolean disableOperatingRateKey,
    jboolean preferSoftwareDecode,
    jobject surface
) {
    auto engine = lookupEngine(handle);
    if (!engine || surface == nullptr || fd < 0) return JNI_FALSE;

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return JNI_FALSE;

    flowcut::NativeVideoLayerSpec spec;
    spec.layerId = static_cast<int32_t>(layerId);
    spec.isMain = (isMain == JNI_TRUE);
    spec.zOrder = static_cast<int32_t>(zOrder);
    spec.slotIndex = static_cast<int32_t>(slotIndex);
    spec.fd = static_cast<int>(fd);
    spec.length = static_cast<int64_t>(length);
    spec.timelineStartUs = static_cast<int64_t>(timelineStartUs);
    spec.timelineEndUs = static_cast<int64_t>(timelineEndUs);
    spec.sourceInUs = static_cast<int64_t>(sourceInUs);
    spec.playbackRate = static_cast<float>(playbackRate);
    spec.targetMaxFps = static_cast<float>(targetMaxFps);
    spec.disableOperatingRateKey = (disableOperatingRateKey == JNI_TRUE);
    spec.preferSoftwareDecode = (preferSoftwareDecode == JNI_TRUE);

    const bool attached = engine->attachVideoLayer(spec, window);
    ANativeWindow_release(window);
    return attached ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeDetachVideoLayer(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint layerId
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->detachVideoLayer(static_cast<int32_t>(layerId));
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeUpdateVisibleWindow(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong timelineUs
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->updateVisibleWindow(static_cast<int64_t>(timelineUs));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetLayerStats(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint layerId,
    jlongArray outStats
) {
    auto engine = lookupEngine(handle);
    if (!engine || outStats == nullptr || env->GetArrayLength(outStats) < 5) {
        return JNI_FALSE;
    }
    const flowcut::NativeLayerStats stats = engine->getLayerStats(static_cast<int32_t>(layerId));
    jlong values[5] = {
        static_cast<jlong>(static_cast<int32_t>(stats.activeMode)),
        static_cast<jlong>(stats.droppedFrames),
        static_cast<jlong>(stats.renderedFrames),
        static_cast<jlong>(stats.lastPtsUs),
        stats.isStalled ? 1L : 0L
    };
    env->SetLongArrayRegion(outStats, 0, 5, values);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeReleaseVideoPool(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->releaseVideoPool();
}

// =========================================================================
// GLES 3.0 Multi-OES + SW-2D Compositor & Slot SurfaceTextures
// =========================================================================

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeInitGl(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint shortSideCapPx,
    jintArray outOesTexIds
) {
    auto engine = lookupEngine(handle);
    if (!engine || outOesTexIds == nullptr) return JNI_FALSE;
    const jsize outLen = env->GetArrayLength(outOesTexIds);
    if (outLen < flowcut::NativeGlCompositor::kMaxSlots) {
        return JNI_FALSE;
    }
    constexpr int32_t kMaxSurfaceSlots = flowcut::NativeSurfaceSlotManager::kTotalSurfaceSlots;
    int32_t texIds[kMaxSurfaceSlots] = {0, 0, 0, 0, 0, 0};
    if (!engine->initGl(static_cast<int32_t>(shortSideCapPx), texIds, kMaxSurfaceSlots)) {
        return JNI_FALSE;
    }
    const jsize copyCount = std::min<jsize>(outLen, static_cast<jsize>(kMaxSurfaceSlots));
    jint jIds[kMaxSurfaceSlots];
    for (jsize i = 0; i < copyCount; ++i) {
        jIds[i] = static_cast<jint>(texIds[i]);
    }
    env->SetIntArrayRegion(outOesTexIds, 0, copyCount, jIds);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeResizeGl(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint viewWidth,
    jint viewHeight,
    jint shortSideCapPx
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->resizeGl(
        static_cast<int32_t>(viewWidth),
        static_cast<int32_t>(viewHeight),
        static_cast<int32_t>(shortSideCapPx)
    );
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeAttachSlotSurfaceTexture(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint slotIndex,
    jobject surfaceTexture
) {
    auto engine = lookupEngine(handle);
    if (!engine) return JNI_FALSE;
    ASurfaceTexture* nativeSt = (surfaceTexture != nullptr)
        ? ASurfaceTexture_fromSurfaceTexture(env, surfaceTexture)
        : nullptr;
    return engine->attachSlotSurfaceTexture(static_cast<int32_t>(slotIndex), nativeSt)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeUpdateLayerTransforms(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray packedTransforms,
    jint slotCount
) {
    auto engine = lookupEngine(handle);
    if (!engine || packedTransforms == nullptr || slotCount <= 0) return;
    const jsize len = env->GetArrayLength(packedTransforms);
    const jint clampedSlots = std::min<jint>(slotCount, flowcut::NativeGlCompositor::kMaxSlots);
    if (len < clampedSlots * flowcut::NativeGlCompositor::kFloatsPerTransform) return;

    jfloat* elems = env->GetFloatArrayElements(packedTransforms, nullptr);
    if (elems == nullptr) return;
    engine->updateLayerTransforms(elems, static_cast<int32_t>(clampedSlots));
    env->ReleaseFloatArrayElements(packedTransforms, elems, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRenderFrame(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->renderFrame();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeReleaseGl(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->releaseGl();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeMarkSlotFrameAvailable(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint slotIndex
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;
    engine->markSlotFrameAvailable(static_cast<int32_t>(slotIndex));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeHasFirstMainFrame(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto engine = lookupEngine(handle);
    if (!engine) return JNI_FALSE;
    return engine->hasFirstMainFrame() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRegisterStaticMediaFd(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring cacheKey,
    jint fd,
    jlong length
) {
    auto engine = lookupEngine(handle);
    if (!engine || cacheKey == nullptr || fd < 0) return JNI_FALSE;
    const char* keyChars = env->GetStringUTFChars(cacheKey, nullptr);
    if (keyChars == nullptr) return JNI_FALSE;
    std::string key(keyChars);
    env->ReleaseStringUTFChars(cacheKey, keyChars);
    return engine->registerStaticMediaFd(key, static_cast<int>(fd), static_cast<int64_t>(length))
        ? JNI_TRUE : JNI_FALSE;
}

// =========================================================================
// Phase 3B Zero-GC Overlay GPU Texture Upload & Performance Governor
// =========================================================================

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeUploadOverlayTexture(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring overlayId,
    jlong contentHash,
    jobject bitmap
) {
    auto engine = lookupEngine(handle);
    if (!engine || overlayId == nullptr || bitmap == nullptr) {
        return JNI_FALSE;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0u || info.height == 0u) {
        return JNI_FALSE;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == nullptr) {
        return JNI_FALSE;
    }

    const char* idChars = env->GetStringUTFChars(overlayId, nullptr);
    if (idChars == nullptr) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return JNI_FALSE;
    }
    std::string idStr(idChars);
    env->ReleaseStringUTFChars(overlayId, idChars);

    const bool ok = engine->uploadOverlayTexture(
        idStr,
        static_cast<int64_t>(contentHash),
        static_cast<const uint8_t*>(pixels),
        static_cast<int32_t>(info.width),
        static_cast<int32_t>(info.height),
        static_cast<int32_t>(info.stride),
        true
    );
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeEvictUnusedOverlayTextures(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobjectArray activeOverlayIds
) {
    auto engine = lookupEngine(handle);
    if (!engine) return;

    std::vector<std::string> ids;
    if (activeOverlayIds != nullptr) {
        const jsize count = env->GetArrayLength(activeOverlayIds);
        ids.reserve(static_cast<size_t>(std::max<jsize>(0, count)));
        for (jsize i = 0; i < count; ++i) {
            auto* jId = static_cast<jstring>(env->GetObjectArrayElement(activeOverlayIds, i));
            if (jId == nullptr) continue;
            const char* chars = env->GetStringUTFChars(jId, nullptr);
            if (chars != nullptr) {
                ids.emplace_back(chars);
                env->ReleaseStringUTFChars(jId, chars);
            }
            env->DeleteLocalRef(jId);
        }
    }
    engine->evictUnusedOverlayTextures(ids);
}

JNIEXPORT jstring JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetPerformanceGovernorInfo(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    flowcut::NativeGovernorSnapshot snap;
    if (auto engine = lookupEngine(handle)) {
        snap = engine->getPerformanceGovernorSnapshot();
    } else {
        flowcut::NativePerformanceGovernor fallback;
        snap = fallback.snapshot();
    }

    char buf[192];
    const int64_t cacheMb = snap.overlayCacheBudgetBytes / (1024LL * 1024LL);
    std::snprintf(
        buf,
        sizeof(buf),
        "%s|%d|%d|%lld|%d|%d",
        flowcut::NativePerformanceGovernor::tierName(snap.tier),
        snap.activePreviewCapPx,
        snap.maxOverlayBitmapDimPx,
        static_cast<long long>(cacheMb),
        snap.reducedBlurTaps ? 1 : 0,
        snap.stepDownCount
    );
    return makeSafeJString(env, std::string(buf));
}

JNIEXPORT jstring JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetPerfMetricsJson(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    if (auto engine = lookupEngine(handle)) {
        const flowcut::NativePerfMetricsSnapshot snap = engine->getPerfMetricsSnapshot();
        return makeSafeJString(env, flowcut::NativeEngine::formatPerfMetricsJson(snap));
    }
    return makeSafeJString(env, flowcut::NativeEngine::buildDefaultPerfMetricsJson());
}

// =========================================================================
// Phase 4 Native C++ Offline Export Engine (Isolated Export Sessions)
// =========================================================================

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeCreateExportSession(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return static_cast<jlong>(flowcut::NativeExportHandleRegistry::instance().createSession());
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeDestroyExportSession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle
) {
    flowcut::NativeExportHandleRegistry::instance().destroySession(
        static_cast<flowcut::NativeExportHandle>(exportHandle)
    );
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportApplySnapshot(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jobject directByteBuffer,
    jint byteLength
) {
    auto session = lookupExportSession(exportHandle);
    if (!session || directByteBuffer == nullptr || byteLength <= 0) return JNI_FALSE;
    auto* raw = static_cast<const uint8_t*>(env->GetDirectBufferAddress(directByteBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(directByteBuffer);
    if (raw == nullptr || capacity < byteLength) return JNI_FALSE;
    return session->applyTimelineSnapshot(raw, static_cast<size_t>(byteLength)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportRegisterMediaFd(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jstring mediaKey,
    jint fd,
    jlong length
) {
    auto session = lookupExportSession(exportHandle);
    if (!session || mediaKey == nullptr || fd < 0) return JNI_FALSE;
    const std::string key = fromJString(env, mediaKey);
    if (key.empty()) return JNI_FALSE;
    return session->registerMediaFd(key, static_cast<int>(fd), static_cast<int64_t>(length))
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportConfigureAudioTracks(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jintArray fds,
    jlongArray lengths,
    jlongArray timelineStartsUs,
    jlongArray timelineEndsUs,
    jlongArray sourceInsUs,
    jfloatArray volumes,
    jbooleanArray mutedFlags,
    jlongArray fadeInsUs,
    jlongArray fadeOutsUs,
    jfloatArray speeds,
    jintArray trackKinds,
    jfloatArray eqBandsFlat,
    jintArray voiceEffects,
    jfloatArray noiseReductions,
    jbooleanArray autoDuckFlags,
    jfloatArray duckAmounts,
    jintArray volKfOffsets,
    jintArray volKfCounts,
    jlongArray volKfTimesMs,
    jfloatArray volKfValues,
    jobjectArray itemIds
) {
    auto session = lookupExportSession(exportHandle);
    if (!session) return JNI_FALSE;
    std::vector<flowcut::NativeAudioTrackSpec> specs;
    if (!parseAudioTrackSpecsFromJni(
            env, fds, lengths, timelineStartsUs, timelineEndsUs, sourceInsUs,
            volumes, mutedFlags, fadeInsUs, fadeOutsUs, speeds, trackKinds,
            eqBandsFlat, voiceEffects, noiseReductions, autoDuckFlags, duckAmounts,
            volKfOffsets, volKfCounts, volKfTimesMs, volKfValues, itemIds, specs
        )) {
        return JNI_FALSE;
    }
    return session->configureAudioTracks(specs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportUploadOverlayTexture(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jstring overlayId,
    jlong contentHash,
    jobject bitmap
) {
    auto session = lookupExportSession(exportHandle);
    if (!session || overlayId == nullptr || bitmap == nullptr) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width == 0u || info.height == 0u) {
        return JNI_FALSE;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == nullptr) {
        return JNI_FALSE;
    }

    const std::string idStr = fromJString(env, overlayId);
    const bool ok = !idStr.empty() && session->stageOverlayTexture(
        idStr,
        static_cast<int64_t>(contentHash),
        static_cast<const uint8_t*>(pixels),
        static_cast<int32_t>(info.width),
        static_cast<int32_t>(info.height),
        static_cast<int32_t>(info.stride),
        true
    );
    AndroidBitmap_unlockPixels(env, bitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportStart(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jstring outputPath,
    jint width,
    jint height,
    jint displayWidth,
    jint displayHeight,
    jint fps,
    jint videoCodecId,
    jint videoBitrateBps,
    jint audioBitrateBps,
    jint retryPass,
    jint encodeRotationDegrees,
    jstring preferredEncoderName,
    jboolean forceSoftwareDecode,
    jboolean forceSoftwareEncode,
    jboolean supportsVbr,
    jint profile,
    jint level,
    jint thermalPaceDelayMs,
    jboolean lowMemoryMode,
    jboolean enableAudio
) {
    auto session = lookupExportSession(exportHandle);
    if (!session || outputPath == nullptr) return JNI_FALSE;

    flowcut::NativeExportConfig cfg;
    cfg.outputPath = fromJString(env, outputPath);
    cfg.width = static_cast<int32_t>(width);
    cfg.height = static_cast<int32_t>(height);
    cfg.displayWidth = (displayWidth > 0) ? static_cast<int32_t>(displayWidth) : cfg.width;
    cfg.displayHeight = (displayHeight > 0) ? static_cast<int32_t>(displayHeight) : cfg.height;
    cfg.fps = static_cast<int32_t>(fps);
    cfg.videoCodec = (videoCodecId == 1)
        ? flowcut::NativeExportVideoCodec::HEVC
        : flowcut::NativeExportVideoCodec::H264;
    cfg.videoBitrateBps = static_cast<int32_t>(videoBitrateBps);
    cfg.audioBitrateBps = (audioBitrateBps > 0) ? static_cast<int32_t>(audioBitrateBps) : 192000;
    cfg.retryPass = static_cast<int32_t>(retryPass);
    cfg.encodeRotationDegrees = static_cast<int32_t>(encodeRotationDegrees);
    cfg.preferredEncoderName = fromJString(env, preferredEncoderName);
    cfg.forceSoftwareDecode = (forceSoftwareDecode == JNI_TRUE);
    cfg.forceSoftwareEncode = (forceSoftwareEncode == JNI_TRUE);
    cfg.supportsVbr = (supportsVbr == JNI_TRUE);
    cfg.profile = static_cast<int32_t>(profile);
    cfg.level = static_cast<int32_t>(level);
    cfg.thermalPaceDelayMs = static_cast<int32_t>(thermalPaceDelayMs);
    cfg.lowMemoryMode = (lowMemoryMode == JNI_TRUE);
    cfg.enableAudio = (enableAudio == JNI_TRUE);

    return session->start(cfg) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportPause(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle
) {
    if (auto session = lookupExportSession(exportHandle)) {
        session->pause();
    }
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportResume(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle
) {
    if (auto session = lookupExportSession(exportHandle)) {
        session->resume();
    }
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportCancel(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle
) {
    if (auto session = lookupExportSession(exportHandle)) {
        session->cancel();
    }
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportSetThermalPaceDelayMs(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle,
    jint delayMs
) {
    if (auto session = lookupExportSession(exportHandle)) {
        session->setThermalPaceDelayMs(static_cast<int32_t>(delayMs));
    }
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportTrimMemory(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong exportHandle,
    jint level
) {
    if (auto session = lookupExportSession(exportHandle)) {
        session->requestTrimMemory(static_cast<int32_t>(level));
    }
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportPollProgress(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle,
    jlongArray outLongs,
    jfloatArray outFloats
) {
    auto session = lookupExportSession(exportHandle);
    if (!session || outLongs == nullptr || outFloats == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(outLongs) < 7 || env->GetArrayLength(outFloats) < 1) return JNI_FALSE;

    const flowcut::NativeExportProgress p = session->getProgress();
    const jlong longs[7] = {
        static_cast<jlong>(p.state),
        static_cast<jlong>(p.renderedFrames),
        static_cast<jlong>(p.totalFrames),
        static_cast<jlong>(p.etaMs),
        static_cast<jlong>(p.errorCode),
        static_cast<jlong>(p.encodedVideoPackets),
        static_cast<jlong>(p.encodedAudioPackets)
    };
    const jfloat floats[1] = { static_cast<jfloat>(p.progress) };
    env->SetLongArrayRegion(outLongs, 0, 7, longs);
    env->SetFloatArrayRegion(outFloats, 0, 1, floats);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExportGetStatusDetail(
    JNIEnv* env,
    jobject /* thiz */,
    jlong exportHandle
) {
    auto session = lookupExportSession(exportHandle);
    if (!session) return makeSafeJString(env, "|0|Export session not found");
    const flowcut::NativeExportProgress p = session->getProgress();
    std::string detail = p.activeEncoderName + "|" + (p.activeEncoderIsHardware ? "1" : "0") + "|" + p.errorMessage;
    return makeSafeJString(env, detail);
}

JNIEXPORT jstring JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRunExportSmokeTest(
    JNIEnv* env,
    jobject /* thiz */,
    jstring outputPath
) {
    const std::string path = fromJString(env, outputPath);
    std::string summary;
    flowcut::NativeExportSession::runSyntheticSmokeTest(path, summary);
    return makeSafeJString(env, summary);
}

// =========================================================================
// Wave 3: C++ FFmpeg Thumbnail & Frame Extractor (-ljnigraphics)
// =========================================================================

namespace {

bool lockBitmapAndRun(
    JNIEnv* env,
    jobject jBitmap,
    const std::function<bool(const flowcut::NativeThumbnailBitmapTarget&)>& fn
) {
    if (jBitmap == nullptr) return false;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, jBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return false;
    }
    if (info.width == 0 || info.height == 0 ||
        (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 &&
         info.format != ANDROID_BITMAP_FORMAT_RGB_565)) {
        return false;
    }
    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, jBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        return false;
    }

    flowcut::NativeThumbnailBitmapTarget target;
    target.pixels = pixels;
    target.width = static_cast<int32_t>(info.width);
    target.height = static_cast<int32_t>(info.height);
    target.strideBytes = static_cast<int32_t>(info.stride);
    target.androidBitmapFormat = static_cast<int32_t>(info.format);

    const bool ok = fn(target);
    AndroidBitmap_unlockPixels(env, jBitmap);
    return ok;
}

void writeRemuxMetrics(JNIEnv* env, jlongArray outMetrics, const flowcut::NativeRemuxOutcome& res) {
    if (outMetrics == nullptr || env->GetArrayLength(outMetrics) < 5) return;
    const jlong vals[5] = {
        static_cast<jlong>(res.syncOffsetUs),
        static_cast<jlong>(res.muxedDurationUs),
        static_cast<jlong>(res.videoPacketsWritten),
        static_cast<jlong>(res.audioPacketsWritten),
        res.streamCopied ? 1LL : 0LL
    };
    env->SetLongArrayRegion(outMetrics, 0, 5, vals);
}

} // namespace

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractFrameToBitmapFromPath(
    JNIEnv* env,
    jobject /* thiz */,
    jstring filePath,
    jlong timeUs,
    jboolean fastKeyframe,
    jobject targetBitmap
) {
    const std::string path = fromJString(env, filePath);
    if (path.empty() || targetBitmap == nullptr) return JNI_FALSE;
    const bool ok = lockBitmapAndRun(env, targetBitmap, [&](const flowcut::NativeThumbnailBitmapTarget& target) {
        return flowcut::NativeThumbnailExtractor::extractFrameFromPath(
            path,
            static_cast<int64_t>(timeUs),
            fastKeyframe == JNI_TRUE,
            target
        );
    });
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractFrameToBitmapFromFd(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length,
    jlong timeUs,
    jboolean fastKeyframe,
    jobject targetBitmap
) {
    if (fd < 0 || targetBitmap == nullptr) return JNI_FALSE;
    const bool ok = lockBitmapAndRun(env, targetBitmap, [&](const flowcut::NativeThumbnailBitmapTarget& target) {
        return flowcut::NativeThumbnailExtractor::extractFrameFromFd(
            static_cast<int>(fd),
            static_cast<int64_t>(length),
            static_cast<int64_t>(timeUs),
            fastKeyframe == JNI_TRUE,
            target
        );
    });
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractThumbnailStripFromPath(
    JNIEnv* env,
    jobject /* thiz */,
    jstring filePath,
    jlongArray timestampsUs,
    jboolean fastKeyframe,
    jlong cancelToken,
    jobjectArray targetBitmaps
) {
    const std::string path = fromJString(env, filePath);
    if (path.empty() || timestampsUs == nullptr || targetBitmaps == nullptr) return 0;

    const jsize count = std::min(env->GetArrayLength(timestampsUs), env->GetArrayLength(targetBitmaps));
    if (count <= 0) return 0;

    std::vector<int64_t> tsVec(static_cast<size_t>(count));
    std::vector<jlong> rawTs(static_cast<size_t>(count));
    env->GetLongArrayRegion(timestampsUs, 0, count, rawTs.data());
    for (jsize i = 0; i < count; ++i) {
        tsVec[static_cast<size_t>(i)] = static_cast<int64_t>(rawTs[static_cast<size_t>(i)]);
    }

    const int32_t extracted = flowcut::NativeThumbnailExtractor::extractStripFromPath(
        path,
        tsVec,
        fastKeyframe == JNI_TRUE,
        static_cast<int64_t>(cancelToken),
        [&](size_t idx, const std::function<bool(const flowcut::NativeThumbnailBitmapTarget&)>& writer) -> bool {
            jobject jBmp = env->GetObjectArrayElement(targetBitmaps, static_cast<jsize>(idx));
            if (jBmp == nullptr) return false;
            const bool ok = lockBitmapAndRun(env, jBmp, writer);
            env->DeleteLocalRef(jBmp);
            return ok;
        }
    );
    return static_cast<jint>(extracted);
}

JNIEXPORT jint JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractThumbnailStripFromFd(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length,
    jlongArray timestampsUs,
    jboolean fastKeyframe,
    jlong cancelToken,
    jobjectArray targetBitmaps
) {
    if (fd < 0 || timestampsUs == nullptr || targetBitmaps == nullptr) return 0;

    const jsize count = std::min(env->GetArrayLength(timestampsUs), env->GetArrayLength(targetBitmaps));
    if (count <= 0) return 0;

    std::vector<int64_t> tsVec(static_cast<size_t>(count));
    std::vector<jlong> rawTs(static_cast<size_t>(count));
    env->GetLongArrayRegion(timestampsUs, 0, count, rawTs.data());
    for (jsize i = 0; i < count; ++i) {
        tsVec[static_cast<size_t>(i)] = static_cast<int64_t>(rawTs[static_cast<size_t>(i)]);
    }

    const int32_t extracted = flowcut::NativeThumbnailExtractor::extractStripFromFd(
        static_cast<int>(fd),
        static_cast<int64_t>(length),
        tsVec,
        fastKeyframe == JNI_TRUE,
        static_cast<int64_t>(cancelToken),
        [&](size_t idx, const std::function<bool(const flowcut::NativeThumbnailBitmapTarget&)>& writer) -> bool {
            jobject jBmp = env->GetObjectArrayElement(targetBitmaps, static_cast<jsize>(idx));
            if (jBmp == nullptr) return false;
            const bool ok = lockBitmapAndRun(env, jBmp, writer);
            env->DeleteLocalRef(jBmp);
            return ok;
        }
    );
    return static_cast<jint>(extracted);
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeCancelThumbnailStrip(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong cancelToken
) {
    flowcut::NativeThumbnailExtractor::cancelStrip(static_cast<int64_t>(cancelToken));
}

// =========================================================================
// Wave 3: C++ FFmpeg Lossless Trimmed MP4 Remuxer & Video-to-Audio Extractor
// =========================================================================

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRemuxTrimmedMp4FromFd(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length,
    jstring outputPath,
    jlong startUs,
    jlong endUs,
    jint orientationHint,
    jboolean includeAudio,
    jlongArray outMetrics
) {
    const std::string outPath = fromJString(env, outputPath);
    const flowcut::NativeRemuxOutcome res = flowcut::NativeFfmpegRemuxer::remuxTrimmedMp4FromFd(
        static_cast<int>(fd),
        static_cast<int64_t>(length),
        outPath,
        static_cast<int64_t>(startUs),
        static_cast<int64_t>(endUs),
        static_cast<int32_t>(orientationHint),
        includeAudio == JNI_TRUE
    );
    writeRemuxMetrics(env, outMetrics, res);
    return res.success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeRemuxTrimmedMp4FromPath(
    JNIEnv* env,
    jobject /* thiz */,
    jstring inputPath,
    jstring outputPath,
    jlong startUs,
    jlong endUs,
    jint orientationHint,
    jboolean includeAudio,
    jlongArray outMetrics
) {
    const std::string inPath = fromJString(env, inputPath);
    const std::string outPath = fromJString(env, outputPath);
    const flowcut::NativeRemuxOutcome res = flowcut::NativeFfmpegRemuxer::remuxTrimmedMp4FromPath(
        inPath,
        outPath,
        static_cast<int64_t>(startUs),
        static_cast<int64_t>(endUs),
        static_cast<int32_t>(orientationHint),
        includeAudio == JNI_TRUE
    );
    writeRemuxMetrics(env, outMetrics, res);
    return res.success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractAudioStreamFromFd(
    JNIEnv* env,
    jobject /* thiz */,
    jint fd,
    jlong length,
    jstring outputPath,
    jlongArray outMetrics
) {
    const std::string outPath = fromJString(env, outputPath);
    const flowcut::NativeRemuxOutcome res = flowcut::NativeFfmpegRemuxer::extractAudioStreamFromFd(
        static_cast<int>(fd),
        static_cast<int64_t>(length),
        outPath
    );
    writeRemuxMetrics(env, outMetrics, res);
    return res.success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeExtractAudioStreamFromPath(
    JNIEnv* env,
    jobject /* thiz */,
    jstring inputPath,
    jstring outputPath,
    jlongArray outMetrics
) {
    const std::string inPath = fromJString(env, inputPath);
    const std::string outPath = fromJString(env, outputPath);
    const flowcut::NativeRemuxOutcome res = flowcut::NativeFfmpegRemuxer::extractAudioStreamFromPath(
        inPath,
        outPath
    );
    writeRemuxMetrics(env, outMetrics, res);
    return res.success ? JNI_TRUE : JNI_FALSE;
}

// =========================================================================
// Batch 3: In-Engine C++ Safe Mode Control (SW Decode/Encode + LOW Tier)
// =========================================================================

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSetSafeMode(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean enabled
) {
    flowcut::NativeDeviceQuirkRegistry::instance().setSafeMode(enabled == JNI_TRUE);
    const auto engines = flowcut::NativeHandleRegistry::instance().snapshotAll();
    for (const auto& engine : engines) {
        if (engine) {
            engine->refreshSafeModeProfile();
        }
    }
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeIsSafeMode(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return flowcut::NativeDeviceQuirkRegistry::instance().isSafeMode() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSyncLearnedQuirks(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean disableOperatingRateKey,
    jboolean preferSoftwareMainDecode,
    jboolean preferSoftwarePipDecode,
    jint maxSafeExportHeight
) {
    flowcut::NativeDeviceQuirkRegistry::instance().applyPersistedLearnedQuirks(
        disableOperatingRateKey == JNI_TRUE,
        preferSoftwareMainDecode == JNI_TRUE,
        preferSoftwarePipDecode == JNI_TRUE,
        static_cast<int32_t>(maxSafeExportHeight)
    );
    const auto engines = flowcut::NativeHandleRegistry::instance().snapshotAll();
    for (const auto& engine : engines) {
        if (engine) {
            engine->refreshSafeModeProfile();
        }
    }
}

// =========================================================================
// Feature Batch 4: C++20 Chunked Offline Reverse Video Clip Engine
// =========================================================================

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeAllocateReverseCancelToken(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return static_cast<jlong>(flowcut::NativeVideoReverser::allocateCancelToken());
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeCancelReverseVideo(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong cancelTokenId
) {
    flowcut::NativeVideoReverser::requestCancel(static_cast<int64_t>(cancelTokenId));
}

JNIEXPORT jobject JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeReverseVideoClip(
    JNIEnv* env,
    jobject /* thiz */,
    jint inputFd,
    jlong inputLength,
    jstring outputPath,
    jlong trimInUs,
    jlong trimOutUs,
    jlong cancelTokenId,
    jobject progressCallback
) {
    auto buildResultObject = [&](const flowcut::NativeReverseResult& r) -> jobject {
        jclass cls = env->FindClass(kReverseResultClass);
        if (cls == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return nullptr;
        }
        jmethodID ctor = env->GetMethodID(cls, "<init>", "(ZILjava/lang/String;JIIZ)V");
        if (ctor == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return nullptr;
        }
        jstring jErrMsg = makeSafeJString(env, r.errorMessage);
        jobject obj = env->NewObject(
            cls,
            ctor,
            r.success ? JNI_TRUE : JNI_FALSE,
            static_cast<jint>(r.errorCode),
            jErrMsg,
            static_cast<jlong>(r.durationUs),
            static_cast<jint>(r.width),
            static_cast<jint>(r.height),
            r.hasAudio ? JNI_TRUE : JNI_FALSE
        );
        if (jErrMsg != nullptr) env->DeleteLocalRef(jErrMsg);
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return nullptr;
        }
        return obj;
    };

    if (inputFd < 0 || outputPath == nullptr || trimInUs < 0 || (trimOutUs > 0 && trimOutUs <= trimInUs)) {
        flowcut::NativeReverseResult bad;
        bad.errorCode = flowcut::NativeReverseResult::kErrInvalidArgs;
        bad.errorMessage = "Invalid reverse arguments";
        return buildResultObject(bad);
    }

    const std::string outPathStr = fromJString(env, outputPath);
    if (outPathStr.empty()) {
        flowcut::NativeReverseResult bad;
        bad.errorCode = flowcut::NativeReverseResult::kErrInvalidArgs;
        bad.errorMessage = "Output path cannot be empty";
        return buildResultObject(bad);
    }

    jmethodID onProgressMid = nullptr;
    if (progressCallback != nullptr) {
        jclass cbClass = env->GetObjectClass(progressCallback);
        if (cbClass != nullptr) {
            onProgressMid = env->GetMethodID(cbClass, "onProgress", "(I)V");
            env->DeleteLocalRef(cbClass);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            onProgressMid = nullptr;
        }
    }

    flowcut::NativeVideoReverser::ProgressCallback cb;
    if (progressCallback != nullptr && onProgressMid != nullptr) {
        cb = [env, progressCallback, onProgressMid](int32_t pct) {
            env->CallVoidMethod(progressCallback, onProgressMid, static_cast<jint>(pct));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        };
    }

    const flowcut::NativeReverseResult result = flowcut::NativeVideoReverser::reverseVideoClip(
        static_cast<int>(inputFd),
        static_cast<int64_t>(inputLength),
        outPathStr,
        static_cast<int64_t>(trimInUs),
        static_cast<int64_t>(trimOutUs),
        static_cast<int64_t>(cancelTokenId),
        cb
    );
    return buildResultObject(result);
}

} // extern "C"
