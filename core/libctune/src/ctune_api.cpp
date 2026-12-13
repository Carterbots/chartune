#include "ctune_api.h"

#include <memory>

#include "audio/audio_device.h"
#include "scheduler/scheduler.h"

struct ctune_engine_t {
    ctune::Scheduler scheduler;
    std::unique_ptr<ctune::AudioDevice> device;
    bool running = false;

    ctune_engine_t(int32_t sample_rate, int32_t channels)
        : scheduler(sample_rate, channels),
          device(ctune::makeAudioDevice(sample_rate, channels)) {}
};

extern "C" {

ctune_engine_t* ctune_create(int32_t sample_rate, int32_t channels) {
    if (sample_rate <= 0 || (channels != 1 && channels != 2)) return nullptr;
    return new ctune_engine_t(sample_rate, channels);
}

void ctune_destroy(ctune_engine_t* engine) {
    if (!engine) return;
    ctune_stop(engine);
    delete engine;
}

int32_t ctune_load_scene_json(ctune_engine_t* engine, const char* json_str,
                              const char* asset_dir) {
    if (!engine || !json_str) return CTUNE_ERR_INVALID_ARGUMENT;
    return engine->scheduler.loadScene(json_str, asset_dir ? asset_dir : "");
}

void ctune_update_environment(ctune_engine_t* engine,
                              const ctune_env_state_t* state) {
    if (!engine || !state) return;
    engine->scheduler.updateEnvironment(*state);
}

void ctune_update_peer(ctune_engine_t* engine, double lat_wgs84,
                       double lng_wgs84, int64_t timestamp_utc_ms) {
    if (!engine) return;
    engine->scheduler.updatePeer(lat_wgs84, lng_wgs84, timestamp_utc_ms);
}

int32_t ctune_start(ctune_engine_t* engine) {
    if (!engine) return CTUNE_ERR_INVALID_ARGUMENT;
    if (engine->running) return CTUNE_OK;
    if (!engine->device) return CTUNE_ERR_NOT_SUPPORTED;
    if (!engine->device->start(engine->scheduler)) return CTUNE_ERR_DEVICE;
    engine->running = true;
    return CTUNE_OK;
}

void ctune_stop(ctune_engine_t* engine) {
    if (!engine || !engine->running) return;
    engine->device->stop();
    engine->running = false;
}

void ctune_render(ctune_engine_t* engine, float* interleaved_out,
                  int32_t frame_count) {
    if (!engine || !interleaved_out || frame_count <= 0) return;
    engine->scheduler.render(interleaved_out,
                             static_cast<uint32_t>(frame_count));
}

void ctune_set_master_gain(ctune_engine_t* engine, float gain_linear) {
    if (!engine) return;
    engine->scheduler.setMasterGain(gain_linear);
}

void ctune_get_sun_state(ctune_engine_t* engine, ctune_sun_state_t* out) {
    if (!engine || !out) return;
    const ctune::astro::SunState sun = engine->scheduler.sunState();
    out->altitude_deg = sun.altitude_deg;
    out->azimuth_deg = sun.azimuth_deg;
    out->phase = static_cast<int32_t>(sun.phase);
    out->sunrise_utc_ms = sun.sunrise_utc_ms;
    out->sunset_utc_ms = sun.sunset_utc_ms;
}

void ctune_get_playback_state(ctune_engine_t* engine,
                              ctune_playback_state_t* out) {
    if (!engine || !out) return;
    engine->scheduler.playbackState(*out);
}

} // extern "C"
