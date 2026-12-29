/*
 * jni_bridge.c - pure-C JNI bridge between Kotlin (NativeEngine) and
 * the libctune pure-C API (ctune_api.h). Every ctune_* function has
 * exactly one JNI counterpart here.
 *
 * Coordinates crossing this bridge are always WGS-84; GCJ-02 exists
 * only inside the AMap MapAdapter on the Kotlin side. Timestamps are
 * UTC Unix milliseconds, distances are meters.
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>

#include "ctune_api.h"

/* Cached model constructors, resolved once in JNI_OnLoad.
 * SunState(double altitudeDeg, double azimuthDeg, int phase,
 *          long sunriseUtcMs, long sunsetUtcMs)
 * PlaybackState(String segmentId, String nearestNodeId,
 *               double distanceToNearestNodeM, double peerDistanceM,
 *               long barIndex, int beatInBar, float reverbWet,
 *               int sunPhase) */
static jclass g_sun_state_class = NULL;
static jmethodID g_sun_state_ctor = NULL;
static jclass g_playback_state_class = NULL;
static jmethodID g_playback_state_ctor = NULL;

static int cache_model_class(JNIEnv* env, const char* name,
                             const char* ctor_signature, jclass* out_class,
                             jmethodID* out_ctor) {
    jclass local = (*env)->FindClass(env, name);
    if (local == NULL) return 0;
    jmethodID ctor = (*env)->GetMethodID(env, local, "<init>", ctor_signature);
    if (ctor == NULL) {
        (*env)->DeleteLocalRef(env, local);
        return 0;
    }
    *out_class = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    *out_ctor = ctor;
    return *out_class != NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)reserved;
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    if (!cache_model_class(env, "com/chartune/walk/SunState", "(DDIJJ)V",
                           &g_sun_state_class, &g_sun_state_ctor)) {
        return JNI_ERR;
    }
    if (!cache_model_class(
            env, "com/chartune/walk/PlaybackState",
            "(Ljava/lang/String;Ljava/lang/String;DDJIFI)V",
            &g_playback_state_class, &g_playback_state_ctor)) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

static ctune_engine_t* engine_from_handle(jlong handle) {
    return (ctune_engine_t*)(intptr_t)handle;
}

/* ctune_create */
JNIEXPORT jlong JNICALL
Java_com_chartune_walk_NativeEngine_nativeCreate(JNIEnv* env, jobject thiz,
                                                 jint sample_rate,
                                                 jint channels) {
    (void)env;
    (void)thiz;
    ctune_engine_t* engine = ctune_create(sample_rate, channels);
    return (jlong)(intptr_t)engine;
}

/* ctune_destroy */
JNIEXPORT void JNICALL
Java_com_chartune_walk_NativeEngine_nativeDestroy(JNIEnv* env, jobject thiz,
                                                  jlong handle) {
    (void)env;
    (void)thiz;
    ctune_destroy(engine_from_handle(handle));
}

/* ctune_load_scene_json */
JNIEXPORT jint JNICALL Java_com_chartune_walk_NativeEngine_nativeLoadSceneJson(
    JNIEnv* env, jobject thiz, jlong handle, jstring json_str,
    jstring asset_dir) {
    (void)thiz;
    if (json_str == NULL) return CTUNE_ERR_INVALID_ARGUMENT;
    const char* json_chars = (*env)->GetStringUTFChars(env, json_str, NULL);
    if (json_chars == NULL) return CTUNE_ERR_INVALID_ARGUMENT;
    const char* asset_chars =
        asset_dir != NULL ? (*env)->GetStringUTFChars(env, asset_dir, NULL)
                          : NULL;
    const int32_t result = ctune_load_scene_json(
        engine_from_handle(handle), json_chars,
        asset_chars != NULL ? asset_chars : "");
    if (asset_chars != NULL) {
        (*env)->ReleaseStringUTFChars(env, asset_dir, asset_chars);
    }
    (*env)->ReleaseStringUTFChars(env, json_str, json_chars);
    return result;
}

JNIEXPORT jint JNICALL Java_com_chartune_walk_NativeEngine_nativeLoadPackage(
    JNIEnv* env, jobject thiz, jlong handle, jstring package_path,
    jstring extract_dir) {
    (void)thiz;
    if (!package_path || !extract_dir) return CTUNE_ERR_INVALID_ARGUMENT;
    const char* path = (*env)->GetStringUTFChars(env, package_path, NULL);
    if (!path) return CTUNE_ERR_INVALID_ARGUMENT;
    const char* dir = (*env)->GetStringUTFChars(env, extract_dir, NULL);
    int32_t result = CTUNE_ERR_INVALID_ARGUMENT;
    if (dir) {
        result = ctune_load_package(engine_from_handle(handle), path, dir, NULL);
        (*env)->ReleaseStringUTFChars(env, extract_dir, dir);
    }
    (*env)->ReleaseStringUTFChars(env, package_path, path);
    return result;
}

/* ctune_update_environment: primitives are assembled into the C struct
 * here so no Kotlin object layout leaks across the boundary. */
JNIEXPORT void JNICALL
Java_com_chartune_walk_NativeEngine_nativeUpdateEnvironment(
    JNIEnv* env, jobject thiz, jlong handle, jdouble lat_wgs84,
    jdouble lng_wgs84, jlong timestamp_utc_ms, jint weather_code,
    jfloat temperature_c, jfloat wind_speed_mps, jfloat speed_mps,
    jfloat heading_deg) {
    (void)env;
    (void)thiz;
    ctune_env_state_t state;
    memset(&state, 0, sizeof(state));
    state.lat_wgs84 = lat_wgs84;
    state.lng_wgs84 = lng_wgs84;
    state.timestamp_utc_ms = timestamp_utc_ms;
    state.weather_code = weather_code;
    state.temperature_c = temperature_c;
    state.wind_speed_mps = wind_speed_mps;
    state.speed_mps = speed_mps;
    state.heading_deg = heading_deg;
    ctune_update_environment(engine_from_handle(handle), &state);
}

/* ctune_update_peer */
JNIEXPORT void JNICALL Java_com_chartune_walk_NativeEngine_nativeUpdatePeer(
    JNIEnv* env, jobject thiz, jlong handle, jdouble lat_wgs84,
    jdouble lng_wgs84, jlong timestamp_utc_ms) {
    (void)env;
    (void)thiz;
    ctune_update_peer(engine_from_handle(handle), lat_wgs84, lng_wgs84,
                      timestamp_utc_ms);
}

JNIEXPORT void JNICALL Java_com_chartune_walk_NativeEngine_nativeClearPeer(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    ctune_clear_peer(engine_from_handle(handle));
}

/* ctune_start */
JNIEXPORT jint JNICALL
Java_com_chartune_walk_NativeEngine_nativeStart(JNIEnv* env, jobject thiz,
                                                jlong handle) {
    (void)env;
    (void)thiz;
    return ctune_start(engine_from_handle(handle));
}

/* ctune_stop */
JNIEXPORT void JNICALL
Java_com_chartune_walk_NativeEngine_nativeStop(JNIEnv* env, jobject thiz,
                                               jlong handle) {
    (void)env;
    (void)thiz;
    ctune_stop(engine_from_handle(handle));
}

/* ctune_render: host-driven rendering into a Kotlin FloatArray of
 * interleaved samples. Returns frames rendered, or a negative
 * ctune_result_t on invalid arguments. */
JNIEXPORT jint JNICALL Java_com_chartune_walk_NativeEngine_nativeRender(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray interleaved_out,
    jint frame_count, jint channels) {
    (void)thiz;
    if (interleaved_out == NULL || frame_count <= 0 || channels <= 0) {
        return CTUNE_ERR_INVALID_ARGUMENT;
    }
    const jsize capacity = (*env)->GetArrayLength(env, interleaved_out);
    if (capacity < frame_count * channels) return CTUNE_ERR_INVALID_ARGUMENT;
    jfloat* buffer =
        (*env)->GetFloatArrayElements(env, interleaved_out, NULL);
    if (buffer == NULL) return CTUNE_ERR_INVALID_ARGUMENT;
    ctune_render(engine_from_handle(handle), buffer, frame_count);
    (*env)->ReleaseFloatArrayElements(env, interleaved_out, buffer, 0);
    return frame_count;
}

/* ctune_set_master_gain */
JNIEXPORT void JNICALL
Java_com_chartune_walk_NativeEngine_nativeSetMasterGain(JNIEnv* env,
                                                        jobject thiz,
                                                        jlong handle,
                                                        jfloat gain_linear) {
    (void)env;
    (void)thiz;
    ctune_set_master_gain(engine_from_handle(handle), gain_linear);
}

/* ctune_get_sun_state */
JNIEXPORT jobject JNICALL
Java_com_chartune_walk_NativeEngine_nativeGetSunState(JNIEnv* env,
                                                      jobject thiz,
                                                      jlong handle) {
    (void)thiz;
    ctune_sun_state_t state;
    memset(&state, 0, sizeof(state));
    ctune_get_sun_state(engine_from_handle(handle), &state);
    return (*env)->NewObject(env, g_sun_state_class, g_sun_state_ctor,
                             (jdouble)state.altitude_deg,
                             (jdouble)state.azimuth_deg, (jint)state.phase,
                             (jlong)state.sunrise_utc_ms,
                             (jlong)state.sunset_utc_ms);
}

/* ctune_get_playback_state */
JNIEXPORT jobject JNICALL
Java_com_chartune_walk_NativeEngine_nativeGetPlaybackState(JNIEnv* env,
                                                           jobject thiz,
                                                           jlong handle) {
    (void)thiz;
    ctune_playback_state_t state;
    memset(&state, 0, sizeof(state));
    ctune_get_playback_state(engine_from_handle(handle), &state);
    /* Fixed-size C strings are NUL-terminated by the engine; enforce
     * termination defensively before handing them to NewStringUTF. */
    state.segment_id[sizeof(state.segment_id) - 1] = '\0';
    state.nearest_node_id[sizeof(state.nearest_node_id) - 1] = '\0';
    jstring segment_id = (*env)->NewStringUTF(env, state.segment_id);
    jstring nearest_node_id = (*env)->NewStringUTF(env, state.nearest_node_id);
    jobject result = (*env)->NewObject(
        env, g_playback_state_class, g_playback_state_ctor, segment_id,
        nearest_node_id, (jdouble)state.distance_to_nearest_node_m,
        (jdouble)state.peer_distance_m, (jlong)state.bar_index,
        (jint)state.beat_in_bar, (jfloat)state.reverb_wet,
        (jint)state.sun_phase);
    if (segment_id != NULL) (*env)->DeleteLocalRef(env, segment_id);
    if (nearest_node_id != NULL) (*env)->DeleteLocalRef(env, nearest_node_id);
    return result;
}
