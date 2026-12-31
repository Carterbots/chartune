#include "ctune_api.h"

#include <algorithm>
#include <cstring>
#include <memory>
#include <string>
#include <string_view>
#include <utility>

#include "audio/audio_device.h"
#include "audio/bounce.h"
#include "scheduler/package.h"
#include "scheduler/scheduler.h"

namespace {
/* Detail for the most recent failed call on this thread. Package and
 * bounce failures name the offending entry or file here. */
thread_local std::string last_error;

int32_t fail(int32_t code, std::string_view message) noexcept {
    try {
        last_error.assign(message);
    } catch (...) {
        last_error.clear();
    }
    return code;
}
} // namespace

struct ctune_engine_t {
    ctune::Scheduler scheduler;
    std::unique_ptr<ctune::AudioDevice> device;
    bool running = false;

    ctune_engine_t(int32_t sample_rate, int32_t channels)
        : scheduler(sample_rate, channels),
          device(ctune::makeAudioDevice(sample_rate, channels)) {}
};

extern "C" {

ctune_engine_t* ctune_create(int32_t sample_rate, int32_t channels) try {
    if (sample_rate <= 0 || (channels != 1 && channels != 2)) return nullptr;
    return new ctune_engine_t(sample_rate, channels);
} catch (...) {
    fail(CTUNE_ERR_IO, "could not allocate the audio engine");
    return nullptr;
}

void ctune_destroy(ctune_engine_t* engine) {
    if (!engine) return;
    ctune_stop(engine);
    delete engine;
}

static int32_t load_scene_json(ctune_engine_t* engine, const char* json_str,
                               const char* asset_dir, ctune_asset_resolver_t resolver,
                               void* resolver_data) try {
    if (!engine || !json_str) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT, "engine and json_str are required");
    }
    if (engine->running) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "stop playback before loading a JSON scene");
    }
    const int32_t result = engine->scheduler.loadScene(
        json_str, asset_dir ? asset_dir : "", resolver, resolver_data);
    if (result == CTUNE_ERR_INVALID_SCENE) {
        return fail(result, "invalid scene JSON or score structure");
    }
    if (result == CTUNE_ERR_ASSET_NOT_FOUND) {
        return fail(result, "a referenced audio file is missing or could not be decoded");
    }
    last_error.clear();
    return result;
} catch (...) {
    return fail(CTUNE_ERR_IO, "could not read or allocate the scene");
}

int32_t ctune_load_scene_json(ctune_engine_t* engine, const char* json_str,
                              const char* asset_dir) {
    return load_scene_json(engine, json_str, asset_dir, nullptr, nullptr);
}

int32_t ctune_load_scene_json_with_resolver(ctune_engine_t* engine,
                                            const char* json_str,
                                            ctune_asset_resolver_t resolver,
                                            void* user_data) {
    if (!resolver) return fail(CTUNE_ERR_INVALID_ARGUMENT, "asset resolver is required");
    return load_scene_json(engine, json_str, nullptr, resolver, user_data);
}

void ctune_update_environment(ctune_engine_t* engine,
                              const ctune_env_state_t* state) {
    if (!engine || !state) return;
    engine->scheduler.updateEnvironment(*state);
}

void ctune_update_simulated_environment(ctune_engine_t* engine,
                                        const ctune_env_state_t* state,
                                        uint32_t edge_index, uint32_t span_index) {
    if (!engine || !state) return;
    engine->scheduler.updateEnvironment(*state, ctune::Scheduler::SimulationSpan{
        edge_index, span_index});
}

void ctune_update_peer(ctune_engine_t* engine, double lat_wgs84,
                       double lng_wgs84, int64_t timestamp_utc_ms) {
    if (!engine) return;
    engine->scheduler.updatePeer(lat_wgs84, lng_wgs84, timestamp_utc_ms);
}

void ctune_clear_peer(ctune_engine_t* engine) {
    if (engine) engine->scheduler.clearPeer();
}

int32_t ctune_update_route_guidance(ctune_engine_t* engine, double lat_wgs84, double lng_wgs84,
                                    int64_t elapsed_ms, float accuracy_m, float speed_mps,
                                    float course_deg) {
    if (!engine) return -1;
    return engine->scheduler.updateRouteGuidance(lat_wgs84, lng_wgs84, elapsed_ms,
                                                  accuracy_m, speed_mps, course_deg);
}

void ctune_clear_route_guidance(ctune_engine_t* engine) {
    if (engine) engine->scheduler.clearRouteGuidance();
}

int32_t ctune_start(ctune_engine_t* engine) try {
    if (!engine) return CTUNE_ERR_INVALID_ARGUMENT;
    if (engine->running) return CTUNE_OK;
    if (!engine->device) return CTUNE_ERR_NOT_SUPPORTED;
    if (!engine->device->start(engine->scheduler)) {
        engine->scheduler.discardPendingInput();
        return CTUNE_ERR_DEVICE;
    }
    engine->running = true;
    return CTUNE_OK;
} catch (...) {
    return fail(CTUNE_ERR_DEVICE, "could not initialize the audio device");
}

void ctune_stop(ctune_engine_t* engine) {
    if (!engine || !engine->running) return;
    engine->device->stop();
    engine->running = false;
    engine->scheduler.clearRouteGuidance();
}

void ctune_pause(ctune_engine_t* engine) {
    if (!engine) return;
    ctune_stop(engine);
    engine->scheduler.pausePlayback();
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

int64_t ctune_get_trigger_history(ctune_engine_t* engine, ctune_trigger_event_t* out,
                                  int32_t capacity) {
    if (!engine || engine->running || capacity < 0 || (capacity > 0 && !out)) {
        return CTUNE_ERR_INVALID_ARGUMENT;
    }
    return engine->scheduler.triggerHistory(out, capacity);
}

int32_t ctune_get_last_error(char* out, int32_t capacity) {
    const int32_t length = static_cast<int32_t>(last_error.size());
    if (out && capacity > 0) {
        const size_t copy =
            std::min(static_cast<size_t>(capacity - 1), last_error.size());
        std::memcpy(out, last_error.data(), copy);
        out[copy] = '\0';
    }
    return length;
}

int32_t ctune_inspect_package(const char* package_path,
                              ctune_package_info_t* out) try {
    if (!package_path || package_path[0] == '\0') {
        return fail(CTUNE_ERR_INVALID_ARGUMENT, "package_path is empty");
    }
    ctune::package::PackageInfo info;
    std::string error;
    const int32_t result =
        ctune::package::inspectPackage(package_path, info, error);
    if (result != CTUNE_OK) return fail(result, error);
    last_error.clear();
    if (out) ctune::package::fillPublicInfo(info, *out);
    return CTUNE_OK;
} catch (...) {
    return fail(CTUNE_ERR_IO, "could not read or allocate the package");
}

int32_t ctune_load_package(ctune_engine_t* engine,
                           const char* package_path,
                           const char* extract_dir,
                           ctune_package_info_t* out) try {
    if (!engine || !package_path || package_path[0] == '\0' ||
        !extract_dir || extract_dir[0] == '\0') {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "engine, package_path and extract_dir are required");
    }
    if (engine->running) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "stop playback before loading a .ctune package");
    }
    ctune::package::ExtractedPackage extracted;
    std::string error;
    int32_t result = ctune::package::extractPackage(
        package_path, extract_dir, extracted, error);
    if (result != CTUNE_OK) return fail(result, error);
    std::string failed_stem;
    result = engine->scheduler.loadScene(std::move(extracted.scene),
                                         extracted.asset_dir, nullptr, nullptr,
                                         &failed_stem);
    if (result != CTUNE_OK) {
        if (!failed_stem.empty()) {
            return fail(result, "package audio file could not be decoded: audio/" +
                                    failed_stem);
        }
        if (result == CTUNE_ERR_ASSET_NOT_FOUND) {
            return fail(result,
                        "package extracted but its stems could not be decoded");
        }
        return fail(result, "package score could not be loaded");
    }
    last_error.clear();
    if (out) ctune::package::fillPublicInfo(extracted.info, *out);
    return CTUNE_OK;
} catch (...) {
    return fail(CTUNE_ERR_IO, "could not extract or allocate the package");
}

int32_t ctune_bounce_to_wav(ctune_engine_t* engine,
                            const ctune_bounce_options_t* options,
                            ctune_bounce_result_t* out) {
    if (!engine || !options) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "engine and bounce options are required");
    }
    if (engine->running) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "stop playback before an offline bounce");
    }
    ctune_bounce_result_t result{};
    std::string error;
    const int32_t code =
        ctune::bounceToWav(engine->scheduler, *options, result, error);
    if (code != CTUNE_OK) return fail(code, error);
    last_error.clear();
    if (out) *out = result;
    return CTUNE_OK;
}

int32_t ctune_reset_playback(ctune_engine_t* engine) {
    if (!engine) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT, "engine is required");
    }
    if (engine->running) {
        return fail(CTUNE_ERR_INVALID_ARGUMENT,
                    "stop playback before resetting it");
    }
    const int32_t result = engine->scheduler.resetPlayback();
    if (result != CTUNE_OK) {
        return fail(result, "no scene is loaded");
    }
    last_error.clear();
    return CTUNE_OK;
}

} // extern "C"
