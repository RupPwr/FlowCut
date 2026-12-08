#include <android/native_window_jni.h>
#include <android/surface_texture_jni.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <vector>

#include "core/NativeEngine.h"
#include "media/NativeMetadataProbe.h"

namespace {

constexpr const char* kCapabilitiesClass =
    "com/flowcut/app/engine/nativeengine/NativeCapabilities";
constexpr const char* kMetadataClass =
    "com/flowcut/app/engine/nativeengine/NativeMediaMetadata";

jstring makeSafeJString(JNIEnv* env, const std::string& value) {
    jstring str = env->NewStringUTF(value.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    return str;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeCreateSession(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    auto* engine = flowcut::NativeEngine::create();
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeDestroySession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    flowcut::NativeEngine::destroy(engine);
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
    if (handle != 0L) {
        auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
        caps = engine->queryCapabilities();
    } else {
        auto* temp = flowcut::NativeEngine::create();
        caps = temp->queryCapabilities();
        flowcut::NativeEngine::destroy(temp);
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

    jmethodID ctor = env->GetMethodID(cls, "<init>", "(IIJFILjava/lang/String;IIZZ)V");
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
        meta.usedFfmpeg ? JNI_TRUE : JNI_FALSE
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
    jbooleanArray mutedFlags
) {
    if (handle == 0L || fds == nullptr || lengths == nullptr || timelineStartsUs == nullptr ||
        timelineEndsUs == nullptr || sourceInsUs == nullptr || volumes == nullptr || mutedFlags == nullptr) {
        return JNI_FALSE;
    }

    const jsize n = env->GetArrayLength(fds);
    if (n < 0 ||
        env->GetArrayLength(lengths) != n ||
        env->GetArrayLength(timelineStartsUs) != n ||
        env->GetArrayLength(timelineEndsUs) != n ||
        env->GetArrayLength(sourceInsUs) != n ||
        env->GetArrayLength(volumes) != n ||
        env->GetArrayLength(mutedFlags) != n) {
        return JNI_FALSE;
    }

    jint* fdElems = env->GetIntArrayElements(fds, nullptr);
    jlong* lenElems = env->GetLongArrayElements(lengths, nullptr);
    jlong* startElems = env->GetLongArrayElements(timelineStartsUs, nullptr);
    jlong* endElems = env->GetLongArrayElements(timelineEndsUs, nullptr);
    jlong* srcInElems = env->GetLongArrayElements(sourceInsUs, nullptr);
    jfloat* volElems = env->GetFloatArrayElements(volumes, nullptr);
    jboolean* muteElems = env->GetBooleanArrayElements(mutedFlags, nullptr);

    std::vector<flowcut::NativeAudioTrackSpec> specs;
    const jsize count = std::min<jsize>(n, flowcut::NativeAudioTrackDecoder::kMaxTracks);
    if (fdElems && lenElems && startElems && endElems && srcInElems && volElems && muteElems) {
        specs.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            flowcut::NativeAudioTrackSpec s;
            s.fd = static_cast<int>(fdElems[i]);
            s.length = static_cast<int64_t>(lenElems[i]);
            s.timelineStartUs = static_cast<int64_t>(startElems[i]);
            s.timelineEndUs = static_cast<int64_t>(endElems[i]);
            s.sourceInUs = static_cast<int64_t>(srcInElems[i]);
            s.volume = static_cast<float>(volElems[i]);
            s.muted = (muteElems[i] == JNI_TRUE);
            specs.push_back(s);
        }
    }

    if (fdElems) env->ReleaseIntArrayElements(fds, fdElems, JNI_ABORT);
    if (lenElems) env->ReleaseLongArrayElements(lengths, lenElems, JNI_ABORT);
    if (startElems) env->ReleaseLongArrayElements(timelineStartsUs, startElems, JNI_ABORT);
    if (endElems) env->ReleaseLongArrayElements(timelineEndsUs, endElems, JNI_ABORT);
    if (srcInElems) env->ReleaseLongArrayElements(sourceInsUs, srcInElems, JNI_ABORT);
    if (volElems) env->ReleaseFloatArrayElements(volumes, volElems, JNI_ABORT);
    if (muteElems) env->ReleaseBooleanArrayElements(mutedFlags, muteElems, JNI_ABORT);

    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    return engine->configureAudioTracks(specs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativePlay(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    return engine->play() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativePause(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->pause();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSeekTo(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong timelineUs
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->seekTo(static_cast<int64_t>(timelineUs));
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeSetPlaybackRate(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jfloat rate
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->setPlaybackRate(static_cast<float>(rate));
}

JNIEXPORT jlong JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeGetMasterClockUs(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return 0L;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    return static_cast<jlong>(engine->getMasterClockUs());
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeEngineBridge_nativeReleaseAudio(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->releaseAudio();
}

// Phase C: Multi-Track Video Decoder Pool JNI exports (NativeVideoPoolBridge)

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeConfigureVideoPool(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint maxHwDecoders
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->configureVideoPool(static_cast<int32_t>(maxHwDecoders));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeAttachVideoLayer(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint layerId,
    jboolean isMain,
    jint zOrder,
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
    if (handle == 0L || surface == nullptr || fd < 0) return JNI_FALSE;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) return JNI_FALSE;

    flowcut::NativeVideoLayerSpec spec;
    spec.layerId = static_cast<int32_t>(layerId);
    spec.isMain = (isMain == JNI_TRUE);
    spec.zOrder = static_cast<int32_t>(zOrder);
    spec.fd = static_cast<int>(fd);
    spec.length = static_cast<int64_t>(length);
    spec.timelineStartUs = static_cast<int64_t>(timelineStartUs);
    spec.timelineEndUs = static_cast<int64_t>(timelineEndUs);
    spec.sourceInUs = static_cast<int64_t>(sourceInUs);
    spec.playbackRate = static_cast<float>(playbackRate);
    spec.targetMaxFps = static_cast<float>(targetMaxFps);
    spec.disableOperatingRateKey = (disableOperatingRateKey == JNI_TRUE);
    spec.preferSoftwareDecode = (preferSoftwareDecode == JNI_TRUE);

    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    const bool attached = engine->attachVideoLayer(spec, window);
    ANativeWindow_release(window);
    return attached ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeDetachVideoLayer(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint layerId
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->detachVideoLayer(static_cast<int32_t>(layerId));
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeUpdateVisibleWindow(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong timelineUs
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->updateVisibleWindow(static_cast<int64_t>(timelineUs));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeGetLayerStats(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint layerId,
    jlongArray outStats
) {
    if (handle == 0L || outStats == nullptr || env->GetArrayLength(outStats) < 5) {
        return JNI_FALSE;
    }
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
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
Java_com_flowcut_app_engine_nativeengine_NativeVideoPoolBridge_nativeReleaseVideoPool(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->releaseVideoPool();
}

// Phase D: Single-Pass GLES 3.0 Multi-OES Compositor JNI exports (NativePreviewLayoutMath)

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeInitGl(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint shortSideCapPx,
    jintArray outOesTexIds
) {
    if (handle == 0L || outOesTexIds == nullptr ||
        env->GetArrayLength(outOesTexIds) < flowcut::NativeGlCompositor::kMaxSlots) {
        return JNI_FALSE;
    }
    int32_t texIds[flowcut::NativeGlCompositor::kMaxSlots] = {0, 0, 0, 0, 0};
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    if (!engine->initGl(static_cast<int32_t>(shortSideCapPx), texIds)) {
        return JNI_FALSE;
    }
    jint jIds[flowcut::NativeGlCompositor::kMaxSlots];
    for (int i = 0; i < flowcut::NativeGlCompositor::kMaxSlots; ++i) {
        jIds[i] = static_cast<jint>(texIds[i]);
    }
    env->SetIntArrayRegion(outOesTexIds, 0, flowcut::NativeGlCompositor::kMaxSlots, jIds);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeResizeGl(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint viewWidth,
    jint viewHeight,
    jint shortSideCapPx
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->resizeGl(
        static_cast<int32_t>(viewWidth),
        static_cast<int32_t>(viewHeight),
        static_cast<int32_t>(shortSideCapPx)
    );
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeAttachSlotSurfaceTexture(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint slotIndex,
    jobject surfaceTexture
) {
    if (handle == 0L) return JNI_FALSE;
    ASurfaceTexture* nativeSt = (surfaceTexture != nullptr)
        ? ASurfaceTexture_fromSurfaceTexture(env, surfaceTexture)
        : nullptr;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    return engine->attachSlotSurfaceTexture(static_cast<int32_t>(slotIndex), nativeSt)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeUpdateLayerTransforms(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jfloatArray packedTransforms,
    jint slotCount
) {
    if (handle == 0L || packedTransforms == nullptr || slotCount <= 0) return;
    const jsize len = env->GetArrayLength(packedTransforms);
    const jint clampedSlots = std::min<jint>(slotCount, flowcut::NativeGlCompositor::kMaxSlots);
    if (len < clampedSlots * flowcut::NativeGlCompositor::kFloatsPerTransform) return;

    jfloat* elems = env->GetFloatArrayElements(packedTransforms, nullptr);
    if (elems == nullptr) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->updateLayerTransforms(elems, static_cast<int32_t>(clampedSlots));
    env->ReleaseFloatArrayElements(packedTransforms, elems, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeRenderFrame(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->renderFrame();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeReleaseGl(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->releaseGl();
}

JNIEXPORT void JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeMarkSlotFrameAvailable(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint slotIndex
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    engine->markSlotFrameAvailable(static_cast<int32_t>(slotIndex));
}

JNIEXPORT jboolean JNICALL
Java_com_flowcut_app_engine_nativeengine_NativePreviewLayoutMath_nativeHasFirstMainFrame(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    auto* engine = reinterpret_cast<flowcut::NativeEngine*>(handle);
    return engine->hasFirstMainFrame() ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
