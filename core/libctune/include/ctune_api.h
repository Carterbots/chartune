/*
 * ctune_api.h - the single public interface of libctune.
 *
 * Pure C99: no C++ types, classes or exceptions cross this boundary.
 * All geographic coordinates are WGS-84. GCJ-02 conversion, when needed
 * for map rendering in mainland China, happens in the client's
 * MapAdapter layer and must never reach this API.
 * All timestamps are UTC Unix milliseconds (int64, suffix _ms).
 * All distances are meters.
 */
#ifndef CTUNE_API_H
#define CTUNE_API_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct ctune_engine_t ctune_engine_t;

/* Unified internal weather codes. The server maps provider-specific
 * codes (QWeather / OpenWeather) onto these values. */
typedef enum {
    CTUNE_WEATHER_UNKNOWN = 0,
    CTUNE_WEATHER_CLEAR = 1,
    CTUNE_WEATHER_CLOUDY = 2,
    CTUNE_WEATHER_OVERCAST = 3,
    CTUNE_WEATHER_RAIN = 4,
    CTUNE_WEATHER_SNOW = 5,
    CTUNE_WEATHER_FOG = 6,
    CTUNE_WEATHER_THUNDERSTORM = 7
} ctune_weather_code_t;

typedef enum {
    CTUNE_SUN_NIGHT = 0,
    CTUNE_SUN_DAWN = 1,
    CTUNE_SUN_DAY = 2,
    CTUNE_SUN_DUSK = 3
} ctune_sun_phase_t;

typedef enum {
    CTUNE_OK = 0,
    CTUNE_ERR_INVALID_ARGUMENT = -1,
    CTUNE_ERR_INVALID_SCENE = -2,
    CTUNE_ERR_ASSET_NOT_FOUND = -3,
    CTUNE_ERR_NOT_SUPPORTED = -4,
    CTUNE_ERR_DEVICE = -5
} ctune_result_t;

/* Environment snapshot pushed by the client every 100-500 ms.
 * The engine runs SunCalc internally from lat/lng/timestamp and
 * smooths audio parameters towards the new state. */
typedef struct {
    double lat_wgs84;
    double lng_wgs84;
    int64_t timestamp_utc_ms;
    int32_t weather_code; /* ctune_weather_code_t */
    float temperature_c;
    float wind_speed_mps;
    float speed_mps;   /* ground speed, for idle-variation detection */
    float heading_deg; /* course over ground, 0 = north, clockwise */
} ctune_env_state_t;

typedef struct {
    double altitude_deg; /* solar altitude above horizon */
    double azimuth_deg;  /* solar azimuth, 0 = north, clockwise */
    int32_t phase;       /* ctune_sun_phase_t */
    int64_t sunrise_utc_ms; /* 0 when the sun does not rise that UTC day */
    int64_t sunset_utc_ms;  /* 0 when the sun does not set that UTC day */
} ctune_sun_state_t;

typedef struct {
    char segment_id[64];       /* currently sounding music segment */
    char nearest_node_id[64];  /* nearest route node, empty if none */
    double distance_to_nearest_node_m;
    double peer_distance_m;    /* -1 when no peer state is known */
    int64_t bar_index;         /* bars elapsed since scene start */
    int32_t beat_in_bar;       /* 0-based beat within the current bar */
    float reverb_wet;          /* 0..1 */
    int32_t sun_phase;         /* ctune_sun_phase_t */
} ctune_playback_state_t;

/* Lifecycle. sample_rate in Hz (e.g. 48000), channels 1 or 2. */
ctune_engine_t* ctune_create(int32_t sample_rate, int32_t channels);
void ctune_destroy(ctune_engine_t* engine);

/* Load a spatial score (the score.json document of a .ctune package).
 * asset_dir is the local sandbox directory holding the .ogg/.wav stems
 * referenced by the score; pass an empty string when stem names in the
 * score are already absolute paths. Loading replaces any previous
 * scene and resets the musical clock. Not real-time safe: call from
 * the main thread while playback is stopped or accept a brief fade. */
int32_t ctune_load_scene_json(ctune_engine_t* engine, const char* json_str,
                              const char* asset_dir);

/* Push the latest environment state. Lock-free; safe from any thread. */
void ctune_update_environment(ctune_engine_t* engine,
                              const ctune_env_state_t* state);

/* Push the latest peer (companion) position for distance RTPC mixing
 * and rendezvous triggers. Lock-free; safe from any thread. */
void ctune_update_peer(ctune_engine_t* engine, double lat_wgs84,
                       double lng_wgs84, int64_t timestamp_utc_ms);

/* Start/stop the platform audio device (miniaudio, or Oboe on
 * Android). Returns CTUNE_ERR_NOT_SUPPORTED when the library was
 * built without a device backend; hosts may then drive ctune_render
 * from their own audio callback instead. */
int32_t ctune_start(ctune_engine_t* engine);
void ctune_stop(ctune_engine_t* engine);

/* Render interleaved float32 PCM. Real-time safe: no allocation, no
 * locks, no file I/O, no logging. When the device backend is running
 * the host must not call this concurrently. */
void ctune_render(ctune_engine_t* engine, float* interleaved_out,
                  int32_t frame_count);

void ctune_set_master_gain(ctune_engine_t* engine, float gain_linear);

/* Snapshot queries for UI. Safe from the main thread. */
void ctune_get_sun_state(ctune_engine_t* engine, ctune_sun_state_t* out);
void ctune_get_playback_state(ctune_engine_t* engine,
                              ctune_playback_state_t* out);

#ifdef __cplusplus
}
#endif

#endif /* CTUNE_API_H */
