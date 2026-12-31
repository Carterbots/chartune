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
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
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

/* ctune_pause */
JNIEXPORT void JNICALL
Java_com_chartune_walk_NativeEngine_nativePause(JNIEnv* env, jobject thiz,
                                                jlong handle) {
    (void)env;
    (void)thiz;
    ctune_pause(engine_from_handle(handle));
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

/* Offline bounce accepts parallel primitive arrays so JNI never retains
 * Kotlin object/array storage. Every array is length-checked before copying. */
JNIEXPORT jint JNICALL Java_com_chartune_walk_NativeEngine_nativeBounceToWav(
    JNIEnv* env, jobject thiz, jlong handle, jstring output_path,
    jlong duration_ms, jint sample_bits, jint fade_out_ms,
    jlongArray offsets, jintArray types, jdoubleArray latitudes,
    jdoubleArray longitudes, jlongArray timestamps, jintArray weather_codes,
    jfloatArray temperatures, jfloatArray winds, jfloatArray speeds,
    jfloatArray headings, jdoubleArray peer_latitudes, jdoubleArray peer_longitudes,
    jfloatArray master_gains, jint count) {
    (void)thiz;
    if (output_path == NULL || duration_ms <= 0 || count < 0 || count > 4096 ||
        (count > 0 && (!offsets || !types || !latitudes || !longitudes ||
         !timestamps || !weather_codes || !temperatures || !winds || !speeds || !headings ||
         !peer_latitudes || !peer_longitudes || !master_gains)))
        return CTUNE_ERR_INVALID_ARGUMENT;
    const char* path = (*env)->GetStringUTFChars(env, output_path, NULL);
    if (!path) return CTUNE_ERR_INVALID_ARGUMENT;
    jarray arrays[] = {(jarray)offsets, (jarray)types, (jarray)latitudes,
        (jarray)longitudes, (jarray)timestamps, (jarray)weather_codes,
        (jarray)temperatures, (jarray)winds, (jarray)speeds, (jarray)headings,
        (jarray)peer_latitudes, (jarray)peer_longitudes, (jarray)master_gains};
    for (int i = 0; i < 13 && count > 0; ++i) {
        if ((*env)->GetArrayLength(env, arrays[i]) < count) {
            (*env)->ReleaseStringUTFChars(env, output_path, path);
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
    }
    ctune_bounce_event_t* events = count ? calloc((size_t)count, sizeof(*events)) : NULL;
    if (count && !events) {
        (*env)->ReleaseStringUTFChars(env, output_path, path);
        return CTUNE_ERR_IO;
    }
    if (count) {
        jlong* o = (*env)->GetLongArrayElements(env, offsets, NULL);
        jint* t = (*env)->GetIntArrayElements(env, types, NULL);
        jdouble* la = (*env)->GetDoubleArrayElements(env, latitudes, NULL);
        jdouble* lo = (*env)->GetDoubleArrayElements(env, longitudes, NULL);
        jlong* ts = (*env)->GetLongArrayElements(env, timestamps, NULL);
        jint* wc = (*env)->GetIntArrayElements(env, weather_codes, NULL);
        jfloat* temp = (*env)->GetFloatArrayElements(env, temperatures, NULL);
        jfloat* wind = (*env)->GetFloatArrayElements(env, winds, NULL);
        jfloat* speed = (*env)->GetFloatArrayElements(env, speeds, NULL);
        jfloat* heading = (*env)->GetFloatArrayElements(env, headings, NULL);
        jdouble* peer_lat = (*env)->GetDoubleArrayElements(env, peer_latitudes, NULL);
        jdouble* peer_lng = (*env)->GetDoubleArrayElements(env, peer_longitudes, NULL);
        jfloat* gain = (*env)->GetFloatArrayElements(env, master_gains, NULL);
        if (!o || !t || !la || !lo || !ts || !wc || !temp || !wind || !speed || !heading ||
            !peer_lat || !peer_lng || !gain) {
            if (o) (*env)->ReleaseLongArrayElements(env, offsets, o, JNI_ABORT);
            if (t) (*env)->ReleaseIntArrayElements(env, types, t, JNI_ABORT);
            if (la) (*env)->ReleaseDoubleArrayElements(env, latitudes, la, JNI_ABORT);
            if (lo) (*env)->ReleaseDoubleArrayElements(env, longitudes, lo, JNI_ABORT);
            if (ts) (*env)->ReleaseLongArrayElements(env, timestamps, ts, JNI_ABORT);
            if (wc) (*env)->ReleaseIntArrayElements(env, weather_codes, wc, JNI_ABORT);
            if (temp) (*env)->ReleaseFloatArrayElements(env, temperatures, temp, JNI_ABORT);
            if (wind) (*env)->ReleaseFloatArrayElements(env, winds, wind, JNI_ABORT);
            if (speed) (*env)->ReleaseFloatArrayElements(env, speeds, speed, JNI_ABORT);
            if (heading) (*env)->ReleaseFloatArrayElements(env, headings, heading, JNI_ABORT);
            if (peer_lat) (*env)->ReleaseDoubleArrayElements(env, peer_latitudes, peer_lat, JNI_ABORT);
            if (peer_lng) (*env)->ReleaseDoubleArrayElements(env, peer_longitudes, peer_lng, JNI_ABORT);
            if (gain) (*env)->ReleaseFloatArrayElements(env, master_gains, gain, JNI_ABORT);
            free(events); (*env)->ReleaseStringUTFChars(env, output_path, path);
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        int valid = 1;
        for (jint i = 0; i < count; ++i) {
            if (o[i] < 0 || (i && o[i] < o[i - 1]) ||
                (t[i] != CTUNE_BOUNCE_EVENT_ENVIRONMENT &&
                 t[i] != CTUNE_BOUNCE_EVENT_PEER &&
                 t[i] != CTUNE_BOUNCE_EVENT_MASTER_GAIN &&
                 t[i] != CTUNE_BOUNCE_EVENT_CLEAR_PEER &&
                 t[i] != CTUNE_BOUNCE_EVENT_PAUSE &&
                 t[i] != CTUNE_BOUNCE_EVENT_RESUME) ||
                (t[i] == CTUNE_BOUNCE_EVENT_ENVIRONMENT &&
                 (!isfinite(la[i]) || !isfinite(lo[i]) || la[i] < -90.0 ||
                  la[i] > 90.0 || lo[i] < -180.0 || lo[i] > 180.0 ||
                  !isfinite(temp[i]) || !isfinite(wind[i]) ||
                  !isfinite(speed[i]) || !isfinite(heading[i]))) ||
                (t[i] == CTUNE_BOUNCE_EVENT_PEER &&
                 (!isfinite(peer_lat[i]) || !isfinite(peer_lng[i]) ||
                  peer_lat[i] < -90.0 || peer_lat[i] > 90.0 ||
                  peer_lng[i] < -180.0 || peer_lng[i] > 180.0)) ||
                (t[i] == CTUNE_BOUNCE_EVENT_MASTER_GAIN &&
                 (!isfinite(gain[i]) || gain[i] < 0.0f))) {
                valid = 0;
                break;
            }
            events[i].offset_ms = o[i]; events[i].type = t[i];
            events[i].env.lat_wgs84 = la[i]; events[i].env.lng_wgs84 = lo[i];
            events[i].env.timestamp_utc_ms = ts[i]; events[i].env.weather_code = wc[i];
            events[i].env.temperature_c = temp[i]; events[i].env.wind_speed_mps = wind[i];
            events[i].env.speed_mps = speed[i]; events[i].env.heading_deg = heading[i];
            events[i].peer_lat_wgs84 = peer_lat[i]; events[i].peer_lng_wgs84 = peer_lng[i];
            events[i].peer_timestamp_utc_ms = ts[i]; events[i].master_gain = gain[i];
        }
        (*env)->ReleaseLongArrayElements(env, offsets, o, JNI_ABORT);
        (*env)->ReleaseIntArrayElements(env, types, t, JNI_ABORT);
        (*env)->ReleaseDoubleArrayElements(env, latitudes, la, JNI_ABORT);
        (*env)->ReleaseDoubleArrayElements(env, longitudes, lo, JNI_ABORT);
        (*env)->ReleaseLongArrayElements(env, timestamps, ts, JNI_ABORT);
        (*env)->ReleaseIntArrayElements(env, weather_codes, wc, JNI_ABORT);
        (*env)->ReleaseFloatArrayElements(env, temperatures, temp, JNI_ABORT);
        (*env)->ReleaseFloatArrayElements(env, winds, wind, JNI_ABORT);
        (*env)->ReleaseFloatArrayElements(env, speeds, speed, JNI_ABORT);
        (*env)->ReleaseFloatArrayElements(env, headings, heading, JNI_ABORT);
        (*env)->ReleaseDoubleArrayElements(env, peer_latitudes, peer_lat, JNI_ABORT);
        (*env)->ReleaseDoubleArrayElements(env, peer_longitudes, peer_lng, JNI_ABORT);
        (*env)->ReleaseFloatArrayElements(env, master_gains, gain, JNI_ABORT);
        if (!valid) { free(events); (*env)->ReleaseStringUTFChars(env, output_path, path); return CTUNE_ERR_INVALID_ARGUMENT; }
    }
    ctune_bounce_options_t options = {0};
    options.output_wav_path = path;
    options.duration_ms = duration_ms;
    options.bits_per_sample = sample_bits;
    options.master_gain = 1.0f;
    options.fade_out_ms = fade_out_ms;
    options.events = events;
    options.event_count = count;
    int32_t result = ctune_bounce_to_wav(engine_from_handle(handle), &options, NULL);
    free(events);
    (*env)->ReleaseStringUTFChars(env, output_path, path);
    return result;
}

JNIEXPORT jint JNICALL Java_com_chartune_walk_NativeEngine_nativeUpdateRouteGuidance(
    JNIEnv* env, jobject thiz, jlong handle, jdouble lat, jdouble lng,
    jlong elapsed_ms, jfloat accuracy_m, jfloat speed_mps, jfloat course_deg) {
    (void)env;
    (void)thiz;
    return ctune_update_route_guidance(engine_from_handle(handle), lat, lng, elapsed_ms,
                                        accuracy_m, speed_mps, course_deg);
}

JNIEXPORT void JNICALL Java_com_chartune_walk_NativeEngine_nativeClearRouteGuidance(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    ctune_clear_route_guidance(engine_from_handle(handle));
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

/* Bounded trigger history as [total, bar, kind, flags, ...]. */
JNIEXPORT jlongArray JNICALL
Java_com_chartune_walk_NativeEngine_nativeGetTriggerHistory(JNIEnv* env,
                                                            jobject thiz,
                                                            jlong handle) {
    (void)thiz;
    ctune_trigger_event_t events[CTUNE_TRIGGER_HISTORY_CAPACITY];
    const int64_t total = ctune_get_trigger_history(
        engine_from_handle(handle), events, CTUNE_TRIGGER_HISTORY_CAPACITY);
    if (total < 0) return NULL;
    const int32_t count = (int32_t)(total < CTUNE_TRIGGER_HISTORY_CAPACITY
        ? total : CTUNE_TRIGGER_HISTORY_CAPACITY);
    const jsize length = (jsize)(1 + count * 3);
    jlongArray result = (*env)->NewLongArray(env, length);
    if (result == NULL) return NULL;
    jlong values[1 + CTUNE_TRIGGER_HISTORY_CAPACITY * 3];
    values[0] = (jlong)total;
    for (int32_t i = 0; i < count; ++i) {
        values[1 + i * 3] = (jlong)events[i].bar_index;
        values[2 + i * 3] = (jlong)events[i].kind;
        values[3 + i * 3] = (jlong)events[i].flags;
    }
    (*env)->SetLongArrayRegion(env, result, 0, length, values);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, result);
        return NULL;
    }
    return result;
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
