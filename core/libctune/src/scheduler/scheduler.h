#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

#include "ctune_api.h"
#include "../astro/suncalc.h"
#include "ring_buffer.h"
#include "scene.h"
#include "stem_source.h"

namespace ctune {

/* Adaptive-music scheduler: the heart of libctune.
 *
 * Threading contract:
 *  - loadScene() runs on a control thread with rendering stopped
 *    (allocates, decodes stems).
 *  - updateEnvironment()/updatePeer() each have one producer and push
 *    into lock-free ring buffers. clearPeer() shares the peer producer.
 *  - render() runs on the real-time audio thread: it drains the ring
 *    buffers, advances the musical clock, evaluates zone/RTPC/
 *    rendezvous triggers against preallocated state, and mixes stems.
 *    It never allocates, locks, logs or touches the filesystem.
 *
 * Musical model (docs/architecture.md §6.2): macro structure changes are quantized
 * to the next beat/bar/phrase boundary (horizontal re-sequencing),
 * micro emotion changes apply immediately through smoothed stem gains
 * and reverb wet (vertical re-orchestration). Playback speed is never
 * time-stretched; body loops, pickups and transitions share the musical clock.
 */
class Scheduler {
public:
    static constexpr size_t kInputCapacity = 64;
    Scheduler(int32_t sample_rate, int32_t channels);

    /* Parse score.json and decode every referenced stem from
     * asset_dir. Returns a ctune_result_t code. */
    int32_t loadScene(const std::string& json_text,
                      const std::string& asset_dir,
                      ctune_asset_resolver_t resolver = nullptr,
                      void* resolver_data = nullptr,
                      std::string* failed_stem = nullptr);
    /* Adopt an already-parsed score (the package reader parses it once
     * during validation) and decode every referenced stem. */
    int32_t loadScene(Scene scene, const std::string& asset_dir,
                      ctune_asset_resolver_t resolver = nullptr,
                      void* resolver_data = nullptr,
                      std::string* failed_stem = nullptr);

    struct SimulationSpan {
        uint32_t edge_index;
        uint32_t span_index;
    };
    void updateEnvironment(const ctune_env_state_t& state,
                           std::optional<SimulationSpan> span = std::nullopt);
    void updatePeer(double lat_wgs84, double lng_wgs84,
                    int64_t timestamp_utc_ms);
    void clearPeer();
    int32_t updateRouteGuidance(double lat, double lng, int64_t elapsed_ms,
                                float accuracy_m, float speed_mps, float course_deg);
    void clearRouteGuidance();
    void setMasterGain(float gain_linear) {
        master_gain_.store(gain_linear, std::memory_order_relaxed);
    }

    void render(float* interleaved_out, uint32_t frames, bool offline = false);

    /* Offline bounce support (main thread, playback stopped). */
    int32_t sampleRate() const { return sample_rate_; }
    int32_t channels() const { return channels_; }
    bool sceneLoaded() const { return scene_loaded_; }
    float masterGain() const {
        return master_gain_.load(std::memory_order_relaxed);
    }
    /* Back to bar 0 of the first segment: clears queued environment
     * and peer updates, trigger state, stem gains/playheads and the
     * reverb tail. Returns a ctune_result_t code. */
    int32_t resetPlayback();
    // Only when no render call is active.
    void discardPendingInput();
    void pausePlayback();

    astro::SunState sunState() const;
    void playbackState(ctune_playback_state_t& out) const;
    int64_t triggerHistory(ctune_trigger_event_t* out, int32_t capacity) const;

private:
    struct StemChannel {
        std::unique_ptr<StemSource> source;
        float gain = 0.0f;        /* current, audio thread only */
        float gain_target = 0.0f; /* audio thread only */
        float ramp_coeff = 0.0f;  /* per-sample one-pole coefficient */
        uint64_t position = 0;
        uint64_t body_end = 0;
        uint64_t loop_start = 0;
        bool in_segment = false;
        bool ended = false;
        uint64_t tail_position = 0;
        uint64_t tail_end = 0;
        float tail_gain = 0.0f;
        float tail_release_per_frame = 0.0f;
    };
    struct PendingSwitch {
        const SceneSegment* target = nullptr;
        const StemSource* bridge = nullptr;
        int64_t bridge_at = -1;
        int64_t pickup_at = -1;
        int64_t downbeat = 0;
        int32_t crossfade_ms = 150;
    };
    struct TriggerState {
        bool inside = false;
        bool fired = false;
        const SceneEdge* edge = nullptr;
        int64_t stationary_since_ms = 0;
        int64_t stationary_last_ms = 0;
        const SceneEdge* stationary_edge = nullptr;
    };
    struct RouteSpan {
        size_t edge_index, span_index;
        double lat, lng;
        double east_m, north_m, lng_scale, length_m;
        double start_m, distance_scale;
        bool self_loop;
        struct Projection { double t, east_to_route, north_to_route, distance; };
        Projection project(double lat_wgs84, double lng_wgs84) const;
        // Projection scratch, owned by the render thread. Populated only
        // for candidates in the corridor of the current fix.
        double score = 0.0, along_m = 0.0;
    };
    struct EnvMessage {
        ctune_env_state_t state;
        std::optional<SimulationSpan> simulation;
    };
    struct PeerMessage {
        double lat_wgs84;
        double lng_wgs84;
        int64_t timestamp_utc_ms;
        uint32_t generation;
    };

    void applyEnvironment(const ctune_env_state_t& state, bool evaluate_peer);
    void evaluateTriggers(bool evaluate_peer = true);
    static std::vector<RouteSpan> buildRouteSpans(const Scene& scene);
    void matchRoute(const EnvMessage& message);
    bool matchesConditions(const SceneTrigger& trigger) const;
    void runActions(const SceneTrigger& trigger, ctune_trigger_kind_t kind);
    bool requestSegment(const std::string& segment_id);
    void scheduleSwitch(const SceneSegment& target, const SceneTransition* transition,
                        bool at_body_end = false);
    void applyScheduledSwitch();
    void finishOneShot();
    void releaseStem(StemChannel& stem, uint64_t tail_frames);
    void switchSegment(const SceneSegment& segment, int32_t crossfade_ms,
                       double downbeat, bool repeat_cycle = false);
    int64_t pickupFrames(const SceneSegment& segment) const;
    size_t chooseVariation(const SceneSegment& segment, bool repeat_cycle);
    bool setStemGainDb(const std::string& stem, double db, int32_t ramp_ms);
    void setStemGainLinear(StemChannel& channel, float linear,
                           int32_t ramp_ms);
    float rampCoeff(int32_t ramp_ms) const;
    double peerDistanceMeters() const;
    int64_t currentBar() const;
    void publishIds();

    const int32_t sample_rate_;
    const int32_t channels_;

    Scene scene_;
    bool scene_loaded_ = false;
    std::unordered_map<std::string, StemChannel> stems_;

    SpscRingBuffer<EnvMessage, kInputCapacity> env_queue_;
    SpscRingBuffer<PeerMessage, kInputCapacity> peer_queue_;

    // Guidance is a separate control-thread consumer of immutable span geometry.
    // Only the latest cue (never a location) crosses to the audio callback.
    struct Guidance {
        int64_t last_ms = -1, near_since_ms = -1, far_since_ms = -1, cue_ms = -1;
        double lat = 0, lng = 0;
        bool engaged = false, departed = false;
    } guidance_;
    bool use_route_triggers_ = false;
    bool can_guide_ = false;
    enum class Cue : uint32_t { Silent, Center, Left, Right };
    std::atomic<uint32_t> cue_command_{0};
    void publishCue(Cue cue);
    // Render thread only, or stopped during reset.
    uint32_t rendered_cue_ = 0;
    int64_t cue_frame_ = 0;
    float cue_filter_[2]{};
    void mixCue(float* dst, uint32_t frames, float master);

    std::atomic<uint32_t> peer_generation_{0};
    uint32_t rendered_peer_generation_ = 0;

    /* Audio-thread state. */
    ctune_env_state_t env_{};
    bool has_env_ = false;
    bool has_peer_ = false;
    double peer_lat_ = 0.0;
    double peer_lng_ = 0.0;
    /* Pointers into scene_, valid until the next stopped scene load. */
    const SceneSegment* current_segment_ = nullptr;
    const SceneNode* nearest_node_ = nullptr;
    PendingSwitch pending_;
    const StemSource* bridge_ = nullptr;
    uint64_t bridge_position_ = 0;
    std::vector<RouteSpan> route_spans_;
    const SceneEdge* matched_edge_ = nullptr;
    double route_progress_m_ = 0.0;
    double physical_progress_m_ = 0.0;
    bool route_ambiguous_ = false;
    // Only valid while evaluating the newest fix, never for peer-only updates.
    double previous_progress_m_ = 0.0;
    bool can_interpolate_progress_ = false;
    double direction_anchor_m_ = 0.0;
    int route_direction_ = 0;
    int64_t sample_position_ = 0;
    double samples_per_beat_ = 0.0;
    double next_variation_sample_ = 0.0;
    size_t pool_index_ = 0;
    uint64_t variation_state_ = 0;
    std::vector<TriggerState> trigger_state_;
    // Single render-thread writer. Read only after the audio callback stops.
    std::array<ctune_trigger_event_t, CTUNE_TRIGGER_HISTORY_CAPACITY> trigger_history_{};
    int64_t trigger_history_total_ = 0;
    bool offline_playback_ = false;
    float reverb_wet_ = 0.0f;
    float reverb_wet_target_ = 0.0f;
    float reverb_ramp_coeff_ = 0.0f;
    std::vector<float> reverb_buffer_; /* feedback comb, preallocated */
    size_t reverb_index_ = 0;

    std::atomic<float> master_gain_{1.0f};
    /* Published for UI queries; written on the audio thread at bar
     * boundaries and on environment updates, read on the main thread. */
    std::atomic<int64_t> published_bar_{0};
    std::atomic<int32_t> published_beat_{0};
    std::atomic<double> published_peer_distance_m_{-1.0};
    std::atomic<double> published_nearest_distance_m_{0.0};
    std::atomic<float> published_reverb_wet_{0.0f};
    std::atomic<int32_t> published_sun_phase_{0};
    /* Atomic bytes keep concurrent reads safe. The sequence counter
     * makes the two IDs an internally consistent snapshot. */
    static_assert(std::atomic<char>::is_always_lock_free);
    static_assert(std::atomic<uint32_t>::is_always_lock_free);
    std::atomic<uint32_t> publish_seq_{0};
    std::array<std::atomic<char>, 64> published_segment_id_{};
    std::array<std::atomic<char>, 64> published_node_id_{};
    std::atomic<double> sun_altitude_deg_{0.0};
    std::atomic<double> sun_azimuth_deg_{0.0};
    std::atomic<int64_t> sunrise_utc_ms_{0};
    std::atomic<int64_t> sunset_utc_ms_{0};
};

} // namespace ctune
