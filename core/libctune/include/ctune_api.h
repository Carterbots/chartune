/*
 * ctune_api.h - the single public interface of libctune.
 *
 * Pure C99: no C++ types, classes or exceptions cross this boundary.
 * All geographic coordinates are WGS-84. GCJ-02 conversion, when needed
 * for map rendering in mainland China, happens in the client's
 * MapAdapter layer and must never reach this API.
 * Absolute timestamps are UTC Unix milliseconds; elapsed times are relative.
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
    CTUNE_ERR_DEVICE = -5,
    /* .ctune package / offline bounce (see below). */
    CTUNE_ERR_INVALID_PACKAGE = -6,    /* malformed ZIP, manifest or score */
    CTUNE_ERR_CHECKSUM_MISMATCH = -7,  /* checksum.sha256 or ZIP CRC-32 */
    CTUNE_ERR_UNSUPPORTED_PACKAGE = -8, /* encryption, ZIP64, codec, ... */
    CTUNE_ERR_IO = -9,                 /* cannot read/write a local file */
    CTUNE_ERR_CANCELLED = -10,         /* bounce cancelled by the host */
    CTUNE_ERR_NO_SCENE = -11           /* bounce/reset before any load */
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
    float heading_deg; /* course over ground, 0 = north, clockwise; -1 if unknown */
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
 * score are already absolute paths. A successful load replaces the
 * previous scene and resets the musical clock. A rejected load leaves
 * the previous scene intact. Not real-time safe: serialize with other
 * control calls on the same engine, and stop and drain any host-driven
 * ctune_render callback before loading. Returns CTUNE_ERR_INVALID_ARGUMENT
 * if the built-in device is running. */
int32_t ctune_load_scene_json(ctune_engine_t* engine, const char* json_str,
                              const char* asset_dir);

/* Optional host-side resolution for unpackaged scores. The resolver is
 * called synchronously during load with the original UTF-8 stem reference.
 * Return an absolute UTF-8 path, valid until the next resolver call or
 * until this load returns, or NULL if the asset cannot be resolved.
 * The score reference remains the key used by stem-gain actions. */
typedef const char* (*ctune_asset_resolver_t)(const char* reference,
                                              void* user_data);
int32_t ctune_load_scene_json_with_resolver(ctune_engine_t* engine,
                                            const char* json_str,
                                            ctune_asset_resolver_t resolver,
                                            void* user_data);

/* Push the latest environment state. Lock-free; call from one producer thread. */
void ctune_update_environment(ctune_engine_t* engine,
                              const ctune_env_state_t* state);

/* Studio only: enqueue one fix constrained to a known route span. Indices
 * are zero-based in the original route_graph.edges array and the normalized
 * edge geometry (span i joins points i and i+1), before skipping degenerate
 * spans. Invalid or distant spans give no route match, never a different
 * branch. The hint applies only to this fix. Same producer/queue as above. */
void ctune_update_simulated_environment(ctune_engine_t* engine,
                                        const ctune_env_state_t* state,
                                        uint32_t edge_index, uint32_t span_index);

/* Push the latest peer (companion) position for distance RTPC mixing
 * and rendezvous triggers. Lock-free; serialize with clear_peer on
 * the same producer thread. */
void ctune_update_peer(ctune_engine_t* engine, double lat_wgs84,
                       double lng_wgs84, int64_t timestamp_utc_ms);

/* Invalidate the current peer and any queued positions from its connection. */
void ctune_clear_peer(ctune_engine_t* engine);

/* Optional live-only sonic wayfinding, for a confirmed fixed score route.
 * Submit each fresh walking fix once on the control thread (not the audio
 * thread). elapsed_ms is monotonic from walk start. Pass -1 for unknown
 * speed/course. Returns -1 for insufficient evidence, 0 on the route or 1
 * for a confirmed departure. A cue is not a turn or road recommendation.
 * No guidance input is replayed during bounce. Serialize update and clear
 * with each other and engine lifecycle calls; both may overlap rendering.
 * Clear on arrival or stale position. Pause and playback reset also clear. */
int32_t ctune_update_route_guidance(ctune_engine_t* engine,
                                    double lat_wgs84, double lng_wgs84,
                                    int64_t elapsed_ms, float accuracy_m,
                                    float speed_mps, float course_deg);
void ctune_clear_route_guidance(ctune_engine_t* engine);

/* Start/stop the platform audio device (miniaudio, or Oboe on
 * Android). Returns CTUNE_ERR_NOT_SUPPORTED when the library was
 * built without a device backend; hosts may then drive ctune_render
 * from their own audio callback instead. */
int32_t ctune_start(ctune_engine_t* engine);
void ctune_stop(ctune_engine_t* engine);

/* Pause a walk on the control thread. Stops the device and discards
 * pending positions, peer state and incomplete dwell/crossing evidence.
 * Preserves musical time, playheads, pending switches and master gain.
 * Serialize with input producers. External renderers must be stopped
 * before this call. Withhold positions and render calls until resuming
 * via ctune_start (or the next host-driven ctune_render). */
void ctune_pause(ctune_engine_t* engine);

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

enum { CTUNE_TRIGGER_HISTORY_CAPACITY = 64 };
typedef enum {
    CTUNE_TRIGGER_ZONE_ENTER = 1,
    CTUNE_TRIGGER_ZONE_EXIT = 2,
    CTUNE_TRIGGER_ROUTE_PROGRESS = 3,
    CTUNE_TRIGGER_RENDEZVOUS = 4
} ctune_trigger_kind_t;
typedef enum {
    CTUNE_TRIGGER_STEM_GAIN = 1,
    CTUNE_TRIGGER_REVERB = 2,
    CTUNE_TRIGGER_SEGMENT_REQUEST = 4,
    CTUNE_TRIGGER_DWELL = 8,
    CTUNE_TRIGGER_WEATHER = 16,
    CTUNE_TRIGGER_SUN = 32
} ctune_trigger_flag_t;

typedef struct {
    int64_t bar_index; /* 0-based musical bar; pauses do not advance it */
    int32_t kind;      /* ctune_trigger_kind_t */
    int32_t flags;     /* OR of accepted actions and optional condition flags */
} ctune_trigger_event_t;

/* Read after stopping the device or draining any host-driven render callback;
 * serialize with all engine calls. One entry per discrete trigger with at least
 * one accepted action, not per action or continuous RTPC update. A scheduled
 * segment request need not have become audible. Returns total firings, copying
 * the first min(total, capacity, CTUNE_TRIGGER_HISTORY_CAPACITY) entries in
 * order. Use NULL with zero capacity for the count alone. A negative return
 * is a ctune_result_t error. Pause preserves history. Load, reset and offline
 * bounce reset it; take the live snapshot before exporting. No GPS, IDs or
 * peer data are included. */
int64_t ctune_get_trigger_history(ctune_engine_t* engine,
                                  ctune_trigger_event_t* out,
                                  int32_t capacity);

/* Human-readable detail for the most recent failed call on this
 * thread (package validation and bounce report the offending entry
 * or file here). Copies at most capacity-1 chars plus a NUL into out
 * and returns the full message length in chars, excluding the NUL.
 * Returns 0 when there is no recorded error. */
int32_t ctune_get_last_error(char* out, int32_t capacity);

/* ---- .ctune package loading ----------------------------------------
 * A .ctune file is a ZIP container (docs/ctune-format.md §3.3) holding at its root:
 *   manifest.json    work metadata, version, copyright, environment
 *   score.json       route topology, triggers, music state machine
 *   checksum.sha256  "<hex>  <path>" lines, one per packaged file
 *   audio/...        .ogg/.wav stems referenced by score.json
 *   cover.webp, map_snapshot/..., presets/...   (optional)
 * A single wrapping top-level directory inside the ZIP is tolerated.
 * Coordinates inside the package are WGS-84 only; a manifest or score
 * declaring any other coord_system is rejected. Encrypted entries
 * (including AES-256 paid packages) and ZIP64 archives return
 * CTUNE_ERR_UNSUPPORTED_PACKAGE: the locked stack carries no crypto
 * or ZIP dependency, so decryption happens before this API.
 * checksum.sha256 must cover manifest.json, score.json and all audio.
 * Stem, pool and bridge filenames are relative to audio/ and may
 * include that prefix. Every listed file is verified, as is each
 * ZIP CRC-32. Entry paths that are absolute, contain ".." or a
 * backslash, or are symlinks are rejected (zip-slip guard). */

typedef struct {
    char id[64];             /* manifest id, e.g. "ct_98f2a1b4" */
    char title[128];
    char version[32];        /* package version from the manifest */
    char schema_version[32]; /* score schema, e.g. "1.0.0" */
    char author[128];
    int32_t entry_count;             /* files in the ZIP */
    int32_t audio_file_count;        /* files under audio/ */
    int32_t has_cover;               /* cover.webp present */
    int32_t checksum_verified;       /* 1 after checksum.sha256 passes */
    int64_t total_uncompressed_bytes;
    double total_distance_m; /* from score meta, 0 when undeclared */
    double bpm;              /* from score meta */
} ctune_package_info_t;

/* Validate a .ctune package without loading or extracting it:
 * ZIP structure, manifest, score and every checksum. out may be
 * NULL when only the result code matters. Not real-time safe. */
int32_t ctune_inspect_package(const char* package_path,
                              ctune_package_info_t* out);

/* Validate, extract into extract_dir (created if needed; same-named
 * files are overwritten, nothing outside extract_dir is touched),
 * then load score.json with the extracted audio/ directory as the
 * asset dir. Replaces any previous scene like ctune_load_scene_json.
 * Playback must be stopped. Call on a control or worker thread with
 * exclusive access to the engine. out may be NULL. */
int32_t ctune_load_package(ctune_engine_t* engine,
                           const char* package_path,
                           const char* extract_dir,
                           ctune_package_info_t* out);

/* ---- Offline bounce -------------------------------------------------
 * Replays a recorded playback event log through the loaded scene
 * faster than real time and writes a WAV file (docs/architecture.md §6.2, the
 * "专属录音带" export). The engine's musical clock is reset first, so
 * the bounce is deterministic for a given scene and event log; the
 * engine is left at the end of the bounce afterwards. Playback must
 * be stopped and a scene must be loaded. Events must be sorted by
 * non-decreasing offset_ms. Same-frame events are submitted in array
 * order before rendering; only the latest valid peer position is used.
 * A frame accepts up to 64 environment and 64 peer positions separately.
 * CLEAR_PEER invalidates prior positions without consuming a queue slot.
 * PAUSE and RESUME alternate, starting with PAUSE. The log may end
 * paused. Paused time counts toward duration_ms and produces silence
 * without advancing the scheduler. Only MASTER_GAIN, CLEAR_PEER and
 * RESUME are valid while paused. A pause drops unrendered positions
 * already submitted at that frame, just like ctune_pause.
 * The end is exclusive: events at duration_ms produce no audio. */

typedef enum {
    CTUNE_BOUNCE_EVENT_ENVIRONMENT = 1, /* env field is used */
    CTUNE_BOUNCE_EVENT_PEER = 2,        /* peer_* fields are used */
    CTUNE_BOUNCE_EVENT_MASTER_GAIN = 3, /* master_gain field is used */
    CTUNE_BOUNCE_EVENT_CLEAR_PEER = 4,  /* clear/invalidate peer state */
    CTUNE_BOUNCE_EVENT_PAUSE = 5,       /* no payload */
    CTUNE_BOUNCE_EVENT_RESUME = 6       /* no payload */
} ctune_bounce_event_type_t;

typedef struct {
    int64_t offset_ms; /* from bounce start, >= 0 */
    int32_t type;      /* ctune_bounce_event_type_t */
    ctune_env_state_t env;
    double peer_lat_wgs84;
    double peer_lng_wgs84;
    int64_t peer_timestamp_utc_ms;
    float master_gain; /* linear */
} ctune_bounce_event_t;

/* Progress callback, called on the bouncing thread roughly every
 * 100 ms of rendered audio. Return 0 to continue, non-zero to cancel
 * (the partial WAV file is then deleted). */
typedef int32_t (*ctune_bounce_progress_fn)(void* user_data,
                                            int64_t frames_done,
                                            int64_t frames_total);

typedef struct {
    const char* output_wav_path;
    int64_t duration_ms;    /* total bounce length, > 0 */
    int32_t bits_per_sample; /* 16 or 24 (integer PCM), 32 (float) */
    float master_gain;      /* initial linear gain; negative keeps the
                               engine's current master gain */
    int32_t fade_out_ms;    /* linear fade at the end, 0 = none */
    const ctune_bounce_event_t* events; /* may be NULL if count is 0 */
    int32_t event_count;
    ctune_bounce_progress_fn progress; /* may be NULL */
    void* progress_user_data;
    const int32_t* cancel_flag; /* optional; non-zero cancels */
} ctune_bounce_options_t;

typedef struct {
    int64_t frames_written;
    int64_t duration_ms;
    float peak_linear;      /* loudest sample before quantization */
    int32_t clipped_samples; /* samples at or beyond +/-1.0 */
} ctune_bounce_result_t;

int32_t ctune_bounce_to_wav(ctune_engine_t* engine,
                            const ctune_bounce_options_t* options,
                            ctune_bounce_result_t* out);

/* Reset the musical clock, trigger state and stem playheads to the
 * start of the loaded scene without reloading it. Playback must be
 * stopped. Returns CTUNE_ERR_NO_SCENE when nothing is loaded. */
int32_t ctune_reset_playback(ctune_engine_t* engine);

#ifdef __cplusplus
}
#endif

#endif /* CTUNE_API_H */
