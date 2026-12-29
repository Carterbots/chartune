#include "scheduler.h"

#include <algorithm>
#include <cmath>
#include <utility>

#include "geo.h"

namespace ctune {
namespace {

float dbToLinear(double db) {
    if (db <= -80.0) return 0.0f;
    return static_cast<float>(std::pow(10.0, db / 20.0));
}
std::string joinPath(const std::string& dir, const std::string& name) {
    if (name.empty() || name.front() == '/' || dir.empty()) return name;
    return dir.back() == '/' ? dir + name : dir + "/" + name;
}

} // namespace

Scheduler::Scheduler(int32_t sample_rate, int32_t channels)
    : sample_rate_(sample_rate), channels_(channels) {
    /* ~90 ms feedback comb; allocated once, never resized in render. */
    reverb_buffer_.assign(
        static_cast<size_t>(sample_rate_ * 0.09) * static_cast<size_t>(channels_),
        0.0f);
}

int32_t Scheduler::loadScene(const std::string& json_text,
                             const std::string& asset_dir,
                             ctune_asset_resolver_t resolver, void* resolver_data) {
    Scene scene;
    std::string error;
    if (!parseSceneJson(json_text, scene, error)) {
        return CTUNE_ERR_INVALID_SCENE;
    }
    return loadScene(std::move(scene), asset_dir, resolver, resolver_data);
}

int32_t Scheduler::loadScene(Scene scene, const std::string& asset_dir,
                             ctune_asset_resolver_t resolver, void* resolver_data) {
    if (scene.segments.empty()) {
        return CTUNE_ERR_INVALID_SCENE;
    }
    std::unordered_map<std::string, StemChannel> stems;
    auto load_stem = [&](const std::string& name) -> bool {
        if (name.empty() || stems.count(name) > 0) return true;
        std::string path;
        if (resolver) {
            if (name.find('\0') != std::string::npos) return false;
            const char* resolved = resolver(name.c_str(), resolver_data);
            if (!resolved || resolved[0] == '\0') return false;
            path = resolved;
        } else {
            path = joinPath(asset_dir, name);
        }
        auto source = loadStemSource(path, sample_rate_, channels_);
        if (!source) return false;
        StemChannel channel;
        channel.source = std::move(source);
        stems.emplace(name, std::move(channel));
        return true;
    };
    for (const auto& segment : scene.segments) {
        for (const auto& stem : segment.stems) {
            if (!load_stem(stem)) return CTUNE_ERR_ASSET_NOT_FOUND;
        }
        for (const auto& stem : segment.pool) {
            if (!load_stem(stem)) return CTUNE_ERR_ASSET_NOT_FOUND;
        }
    }
    for (const auto& transition : scene.transitions) {
        if (!load_stem(transition.bridge_clip)) {
            return CTUNE_ERR_ASSET_NOT_FOUND;
        }
    }

    /* Stage the trigger maps before replacing the active scene, so no
     * fallible allocations remain once the scheduler adopts it. */
    decltype(zone_inside_) zone_inside;
    decltype(rendezvous_fired_) rendezvous_fired;
    for (const auto& trigger : scene.triggers) {
        zone_inside.emplace(trigger.id, false);
        rendezvous_fired.emplace(trigger.id, false);
    }
    scene_ = std::move(scene);
    stems_ = std::move(stems);
    zone_inside_ = std::move(zone_inside);
    rendezvous_fired_ = std::move(rendezvous_fired);
    scene_loaded_ = true;
    samples_per_beat_ = sample_rate_ * 60.0 / scene_.bpm;
    return resetPlayback();
}

void Scheduler::discardPendingInput() {
    EnvMessage env_message;
    while (env_queue_.pop(env_message)) {
    }
    PeerMessage peer_message;
    while (peer_queue_.pop(peer_message)) {
    }
}

int32_t Scheduler::resetPlayback() {
    if (!scene_loaded_ || scene_.segments.empty()) {
        return CTUNE_ERR_NO_SCENE;
    }
    discardPendingInput();
    sample_position_ = 0;
    segment_start_bar_ = 0;
    pool_index_ = 0;
    pending_at_sample_ = -1;
    pending_segment_ = nullptr;
    nearest_node_ = nullptr;
    has_env_ = false;
    has_peer_ = false;
    reverb_wet_ = 0.0f;
    reverb_wet_target_ = 0.0f;
    reverb_ramp_coeff_ = 0.0f;
    reverb_index_ = 0;
    std::fill(reverb_buffer_.begin(), reverb_buffer_.end(), 0.0f);
    for (auto& entry : zone_inside_) entry.second = false;
    for (auto& entry : rendezvous_fired_) entry.second = false;
    /* Zero every gain before the opening crossfade so a bounce does
     * not inherit levels from a previous live session. */
    for (auto& entry : stems_) {
        entry.second.gain = 0.0f;
        entry.second.gain_target = 0.0f;
        entry.second.ramp_coeff = 0.0f;
        entry.second.source->restart();
    }
    published_bar_.store(0, std::memory_order_relaxed);
    published_beat_.store(0, std::memory_order_relaxed);
    published_peer_distance_m_.store(-1.0, std::memory_order_relaxed);
    published_nearest_distance_m_.store(0.0, std::memory_order_relaxed);
    published_reverb_wet_.store(0.0f, std::memory_order_relaxed);
    published_sun_phase_.store(CTUNE_SUN_NIGHT, std::memory_order_relaxed);
    sun_altitude_deg_.store(0.0, std::memory_order_relaxed);
    sun_azimuth_deg_.store(0.0, std::memory_order_relaxed);
    sunrise_utc_ms_.store(0, std::memory_order_relaxed);
    sunset_utc_ms_.store(0, std::memory_order_relaxed);
    switchSegment(scene_.segments.front(), 500);
    return CTUNE_OK;
}

void Scheduler::updateEnvironment(const ctune_env_state_t& state) {
    env_queue_.push(EnvMessage{state});
}

void Scheduler::updatePeer(double lat_wgs84, double lng_wgs84,
                           int64_t timestamp_utc_ms) {
    peer_queue_.push(PeerMessage{lat_wgs84, lng_wgs84, timestamp_utc_ms,
                                 peer_generation_.load(std::memory_order_relaxed)});
}

void Scheduler::clearPeer() {
    // A disconnect must take effect even if the position queue is full.
    peer_generation_.fetch_add(1, std::memory_order_release);
}

int64_t Scheduler::currentBar() const {
    if (samples_per_beat_ <= 0.0) return 0;
    const double bar_samples = samples_per_beat_ * scene_.beats_per_bar;
    return static_cast<int64_t>(sample_position_ / bar_samples);
}

float Scheduler::rampCoeff(int32_t ramp_ms) const {
    if (ramp_ms <= 0) return 1.0f;
    const double tau_samples = sample_rate_ * ramp_ms / 1000.0;
    return static_cast<float>(1.0 - std::exp(-1.0 / tau_samples));
}

void Scheduler::setStemGainLinear(StemChannel& channel, float linear,
                                  int32_t ramp_ms) {
    channel.gain_target = linear;
    channel.ramp_coeff = rampCoeff(ramp_ms);
}

void Scheduler::setStemGainDb(const std::string& stem, double db,
                              int32_t ramp_ms) {
    auto it = stems_.find(stem);
    if (it == stems_.end()) return;
    setStemGainLinear(it->second, dbToLinear(db), ramp_ms);
}

void Scheduler::switchSegment(const SceneSegment& segment,
                              int32_t crossfade_ms) {
    for (auto& entry : stems_) {
        setStemGainLinear(entry.second, 0.0f, crossfade_ms);
    }
    for (const auto& stem : segment.stems) {
        auto it = stems_.find(stem);
        if (it != stems_.end()) {
            it->second.source->restart();
            setStemGainLinear(it->second, 1.0f, crossfade_ms);
        }
    }
    if (!segment.pool.empty()) {
        const std::string& chosen =
            segment.pool[pool_index_ % segment.pool.size()];
        auto it = stems_.find(chosen);
        if (it != stems_.end()) {
            it->second.source->restart();
            setStemGainLinear(it->second, 1.0f, crossfade_ms);
        }
    }
    current_segment_ = &segment;
    segment_start_bar_ = currentBar();
    publishIds();
}

void Scheduler::requestSegment(const std::string& segment_id) {
    if (!current_segment_ || segment_id == current_segment_->id) return;
    const SceneSegment* target = scene_.findSegment(segment_id);
    if (!target) return;
    std::string_view quantize = "next_bar";
    int32_t crossfade_ms = 150;
    if (const SceneTransition* transition =
            scene_.findTransition(current_segment_->id, segment_id)) {
        quantize = transition->quantize;
        crossfade_ms = transition->crossfade_ms;
    }
    double boundary_samples = samples_per_beat_ * scene_.beats_per_bar;
    if (quantize == "immediate") {
        pending_segment_ = nullptr;
        pending_at_sample_ = -1;
        pool_index_ = 0;
        switchSegment(*target, crossfade_ms);
        return;
    }
    if (quantize == "next_beat") {
        boundary_samples = samples_per_beat_;
    } else if (quantize == "next_phrase") {
        boundary_samples = samples_per_beat_ * scene_.beats_per_bar * 4.0;
    }
    const double next = std::ceil((sample_position_ + 1) / boundary_samples) *
                        boundary_samples;
    pending_segment_ = target;
    pending_at_sample_ = static_cast<int64_t>(next);
    pending_crossfade_ms_ = crossfade_ms;
}

void Scheduler::runActions(const std::vector<TriggerAction>& actions) {
    for (const auto& action : actions) {
        if (action.cmd == "set_stem_gain") {
            setStemGainDb(action.stem, action.value_db, action.ramp_ms);
        } else if (action.cmd == "set_reverb_wet") {
            reverb_wet_target_ =
                static_cast<float>(std::clamp(action.value, 0.0, 1.0));
            reverb_ramp_coeff_ = rampCoeff(action.ramp_ms);
        } else if (action.cmd == "goto_segment") {
            requestSegment(action.segment);
        }
    }
}

double Scheduler::peerDistanceMeters() const {
    if (!has_env_ || !has_peer_) return -1.0;
    return geo::haversineMeters(env_.lat_wgs84, env_.lng_wgs84, peer_lat_,
                                peer_lng_);
}

void Scheduler::applyEnvironment(const ctune_env_state_t& state) {
    env_ = state;
    has_env_ = true;
    const astro::SunState sun = astro::computeSunState(
        state.lat_wgs84, state.lng_wgs84, state.timestamp_utc_ms);
    sun_altitude_deg_.store(sun.altitude_deg, std::memory_order_relaxed);
    sun_azimuth_deg_.store(sun.azimuth_deg, std::memory_order_relaxed);
    sunrise_utc_ms_.store(sun.sunrise_utc_ms, std::memory_order_relaxed);
    sunset_utc_ms_.store(sun.sunset_utc_ms, std::memory_order_relaxed);
    published_sun_phase_.store(static_cast<int32_t>(sun.phase),
                               std::memory_order_relaxed);
    evaluateTriggers();
}

void Scheduler::evaluateTriggers() {
    if (!scene_loaded_ || !has_env_) return;
    const SceneNode* nearest = nullptr;
    double nearest_distance = 0.0;
    for (const auto& node : scene_.nodes) {
        const double d = geo::haversineMeters(env_.lat_wgs84, env_.lng_wgs84,
                                              node.lat_wgs84, node.lng_wgs84);
        if (!nearest || d < nearest_distance) {
            nearest = &node;
            nearest_distance = d;
        }
    }
    published_nearest_distance_m_.store(nearest_distance,
                                        std::memory_order_relaxed);
    if (nearest != nearest_node_) {
        nearest_node_ = nearest;
        publishIds();
    }
    const double peer_distance = peerDistanceMeters();
    published_peer_distance_m_.store(peer_distance,
                                     std::memory_order_relaxed);

    for (const auto& trigger : scene_.triggers) {
        if (trigger.type == "zone_enter" || trigger.type == "zone_exit") {
            const SceneNode* node = scene_.findNode(trigger.target_node);
            if (!node) continue;
            const double d = geo::haversineMeters(
                env_.lat_wgs84, env_.lng_wgs84, node->lat_wgs84,
                node->lng_wgs84);
            bool& inside = zone_inside_[trigger.id];
            /* Schmitt trigger: enter at radius, leave only beyond
             * radius + hysteresis, so GPS drift on the boundary does
             * not flap the music. */
            if (!inside && d <= node->radius_m) {
                inside = true;
                if (trigger.type == "zone_enter") runActions(trigger.actions);
            } else if (inside && d > node->radius_m + trigger.hysteresis_m) {
                inside = false;
                if (trigger.type == "zone_exit") runActions(trigger.actions);
            }
        } else if (trigger.type == "rtpc_continuous" &&
                   trigger.source == "peer_distance_m") {
            const double span = trigger.range_far_m - trigger.range_near_m;
            double t = 0.0;
            if (peer_distance >= 0.0) {
                t = span > 0.0 ? (trigger.range_far_m - peer_distance) / span : 1.0;
            }
            t = std::clamp(t, 0.0, 1.0);
            const double db = trigger.rtpc_db_far +
                              (trigger.rtpc_db_near - trigger.rtpc_db_far) *
                                  t * t;
            setStemGainDb(trigger.rtpc_stem, db, 250);
        } else if (trigger.type == "multiplayer_rendezvous" &&
                   peer_distance >= 0.0) {
            const SceneNode* node = scene_.findNode(trigger.target_node);
            if (!node) continue;
            const double d = geo::haversineMeters(
                env_.lat_wgs84, env_.lng_wgs84, node->lat_wgs84,
                node->lng_wgs84);
            bool& fired = rendezvous_fired_[trigger.id];
            if (!fired && d <= node->radius_m &&
                peer_distance <= trigger.max_peer_distance_m) {
                fired = true;
                runActions(trigger.actions);
            }
        }
    }
}

void Scheduler::render(float* interleaved_out, uint32_t frames) {
    std::fill(interleaved_out, interleaved_out + frames * channels_, 0.0f);
    if (!scene_loaded_) return;

    EnvMessage env_message;
    bool env_changed = false;
    while (env_queue_.pop(env_message)) {
        env_ = env_message.state;
        env_changed = true;
    }
    PeerMessage peer_message;
    PeerMessage latest_peer{};
    bool received_peer = false;
    while (peer_queue_.pop(peer_message)) {
        latest_peer = peer_message;
        received_peer = true;
    }
    const uint32_t generation = peer_generation_.load(std::memory_order_acquire);
    bool peer_changed = false;
    if (rendered_peer_generation_ != generation) {
        peer_changed = has_peer_;
        has_peer_ = false;
        rendered_peer_generation_ = generation;
    }
    if (received_peer && latest_peer.generation == generation) {
        peer_lat_ = latest_peer.lat_wgs84;
        peer_lng_ = latest_peer.lng_wgs84;
        has_peer_ = true;
        peer_changed = true;
    }
    if (env_changed) {
        applyEnvironment(env_);
    } else if (peer_changed) {
        evaluateTriggers();
    }

    uint32_t rendered = 0;
    while (rendered < frames) {
        if (pending_at_sample_ >= 0 &&
            sample_position_ >= pending_at_sample_) {
            if (const SceneSegment* target = pending_segment_) {
                pool_index_ = 0;
                switchSegment(*target, pending_crossfade_ms_);
            }
            pending_at_sample_ = -1;
            pending_segment_ = nullptr;
        }
        /* Variation pool rotation at the segment's bar cycle end. */
        if (const SceneSegment* current = current_segment_) {
            if (!current->pool.empty() && current->bars > 0 &&
                currentBar() - segment_start_bar_ >= current->bars) {
                pool_index_ = (pool_index_ + 1) % current->pool.size();
                switchSegment(*current, 300);
            }
        }

        uint32_t chunk = std::min<uint32_t>(128, frames - rendered);
        if (pending_at_sample_ > sample_position_) {
            chunk = std::min<uint32_t>(
                chunk,
                static_cast<uint32_t>(pending_at_sample_ - sample_position_));
        }
        float* dst = interleaved_out + rendered * channels_;
        for (auto& entry : stems_) {
            StemChannel& channel = entry.second;
            const float alpha = channel.ramp_coeff;
            const float factor =
                alpha >= 1.0f
                    ? 1.0f
                    : 1.0f - std::pow(1.0f - alpha, static_cast<float>(chunk));
            channel.gain += (channel.gain_target - channel.gain) * factor;
            if (channel.gain > 0.0001f || channel.gain_target > 0.0001f) {
                channel.source->mixInto(dst, chunk, channel.gain);
            }
        }
        /* Reverb: single feedback comb per channel, wet smoothed. */
        const float wet_factor =
            reverb_ramp_coeff_ >= 1.0f
                ? 1.0f
                : 1.0f - std::pow(1.0f - reverb_ramp_coeff_,
                                  static_cast<float>(chunk));
        reverb_wet_ += (reverb_wet_target_ - reverb_wet_) * wet_factor;
        const float master = master_gain_.load(std::memory_order_relaxed);
        const size_t comb_frames = reverb_buffer_.size() / channels_;
        for (uint32_t frame = 0; frame < chunk; ++frame) {
            for (int32_t ch = 0; ch < channels_; ++ch) {
                float& sample = dst[frame * channels_ + ch];
                float& comb = reverb_buffer_[reverb_index_ * channels_ + ch];
                const float wet_sample = comb;
                comb = sample + wet_sample * 0.55f;
                sample = (sample + wet_sample * reverb_wet_) * master;
            }
            reverb_index_ = (reverb_index_ + 1) % comb_frames;
        }

        rendered += chunk;
        sample_position_ += chunk;
    }

    const int64_t bar = currentBar();
    published_bar_.store(bar, std::memory_order_relaxed);
    if (samples_per_beat_ > 0.0) {
        const int64_t beat = static_cast<int64_t>(sample_position_ /
                                                  samples_per_beat_);
        published_beat_.store(
            static_cast<int32_t>(beat % scene_.beats_per_bar),
            std::memory_order_relaxed);
    }
    published_reverb_wet_.store(reverb_wet_, std::memory_order_relaxed);
}

void Scheduler::publishIds() {
    auto store = [](auto& buffer, std::string_view id) {
        const size_t length = std::min(id.size(), buffer.size() - 1);
        for (size_t i = 0; i < buffer.size(); ++i) {
            buffer[i].store(i < length ? id[i] : '\0');
        }
    };
    publish_seq_.fetch_add(1); /* odd: writing */
    store(published_segment_id_, current_segment_ ? std::string_view(current_segment_->id) : "");
    store(published_node_id_, nearest_node_ ? std::string_view(nearest_node_->id) : "");
    publish_seq_.fetch_add(1); /* even: stable */
}

astro::SunState Scheduler::sunState() const {
    astro::SunState sun;
    sun.altitude_deg = sun_altitude_deg_.load(std::memory_order_relaxed);
    sun.azimuth_deg = sun_azimuth_deg_.load(std::memory_order_relaxed);
    sun.phase = static_cast<astro::SunPhase>(
        published_sun_phase_.load(std::memory_order_relaxed));
    sun.sunrise_utc_ms = sunrise_utc_ms_.load(std::memory_order_relaxed);
    sun.sunset_utc_ms = sunset_utc_ms_.load(std::memory_order_relaxed);
    return sun;
}

void Scheduler::playbackState(ctune_playback_state_t& out) const {
    for (;;) {
        const uint32_t seq_before = publish_seq_.load();
        if (seq_before % 2 != 0) continue;
        for (size_t i = 0; i < published_segment_id_.size(); ++i) {
            out.segment_id[i] = published_segment_id_[i].load();
        }
        for (size_t i = 0; i < published_node_id_.size(); ++i) {
            out.nearest_node_id[i] = published_node_id_[i].load();
        }
        if (publish_seq_.load() == seq_before) break;
    }
    out.distance_to_nearest_node_m =
        published_nearest_distance_m_.load(std::memory_order_relaxed);
    out.peer_distance_m =
        published_peer_distance_m_.load(std::memory_order_relaxed);
    out.bar_index = published_bar_.load(std::memory_order_relaxed);
    out.beat_in_bar = published_beat_.load(std::memory_order_relaxed);
    out.reverb_wet = published_reverb_wet_.load(std::memory_order_relaxed);
    out.sun_phase = published_sun_phase_.load(std::memory_order_relaxed);
}

} // namespace ctune
