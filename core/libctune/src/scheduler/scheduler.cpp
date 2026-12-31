#include "scheduler.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <utility>

#include "geo.h"
#include "route_geometry.h"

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

// Bound malformed score timings to a range with exact integer sample indices.
constexpr double kMaxFrames = 0x1p52;
int64_t roundedFrames(double frames) {
    return static_cast<int64_t>(std::clamp(std::ceil(frames), 0.0, kMaxFrames));
}

using route_geometry::validPoint;
constexpr double kPi = 3.14159265358979323846;
constexpr double kMetersPerDegree = 6371008.8 * kPi / 180.0;

} // namespace

Scheduler::Scheduler(int32_t sample_rate, int32_t channels)
    : sample_rate_(sample_rate), channels_(channels) {
    /* ~90 ms feedback comb; allocated once, never resized in render. */
    reverb_buffer_.assign(
        std::max<size_t>(1, static_cast<size_t>(sample_rate_ * 0.09)) * channels_,
        0.0f);
}

int32_t Scheduler::loadScene(const std::string& json_text,
                             const std::string& asset_dir,
                             ctune_asset_resolver_t resolver, void* resolver_data,
                             std::string* failed_stem) {
    Scene scene;
    std::string error;
    if (!parseSceneJson(json_text, scene, error)) {
        return CTUNE_ERR_INVALID_SCENE;
    }
    return loadScene(std::move(scene), asset_dir, resolver, resolver_data,
                     failed_stem);
}

int32_t Scheduler::loadScene(Scene scene, const std::string& asset_dir,
                             ctune_asset_resolver_t resolver, void* resolver_data,
                             std::string* failed_stem) {
    if (failed_stem) failed_stem->clear();
    if (scene.segments.empty() ||
        (!scene.initial_segment.empty() && !scene.findSegment(scene.initial_segment)) ||
        std::any_of(scene.segments.begin(), scene.segments.end(),
                    [&](const SceneSegment& segment) { return !scene.hasValidOutro(segment); }) ||
        !(scene.bpm > 0.0) || scene.beats_per_bar <= 0) {
        return CTUNE_ERR_INVALID_SCENE;
    }
    std::unordered_map<std::string, StemChannel> stems;
    auto load_stem = [&](const std::string& name) -> bool {
        if (name.empty() || stems.count(name) > 0) return true;
        std::string path;
        if (resolver) {
            if (name.find('\0') != std::string::npos) {
                if (failed_stem) *failed_stem = name;
                return false;
            }
            const char* resolved = resolver(name.c_str(), resolver_data);
            if (!resolved || resolved[0] == '\0') {
                if (failed_stem) *failed_stem = name;
                return false;
            }
            path = resolved;
        } else {
            path = joinPath(asset_dir, name);
        }
        auto source = loadStemSource(path, sample_rate_, channels_);
        if (!source) {
            if (failed_stem) *failed_stem = name;
            return false;
        }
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

    // Stage all allocations before replacing the active scene.
    std::vector<TriggerState> triggers(scene.triggers.size());
    const bool needs_route = std::any_of(scene.triggers.begin(), scene.triggers.end(),
        [](const SceneTrigger& trigger) {
            return trigger.requires_edge || trigger.has_progress_range ||
                   (!trigger.direction.empty() && trigger.direction != "any");
        });
    // Also prepare geometry for walks with zone-only scores. Don't make the
    // audio thread match every environmental update just to enable guidance.
    bool can_guide = (scene.mode.empty() || scene.mode == "site_specific") &&
        scene.nodes.size() <= 2048 && !scene.edges.empty() && scene.edges.size() <= 1024;
    size_t shape_budget = 8192 * 14;
    for (const auto& edge : scene.edges) {
        if (!can_guide) break;
        if (edge.polyline.size() > shape_budget || edge.polyline_points.size() >
                (shape_budget - edge.polyline.size()) / 14) {
            can_guide = false;
            break;
        }
        shape_budget -= edge.polyline.size() + 14 * edge.polyline_points.size();
    }
    auto route_spans = needs_route || can_guide ? buildRouteSpans(scene) : std::vector<RouteSpan>{};
    can_guide_ = can_guide && !route_spans.empty() && route_spans.size() <= 8192;
    use_route_triggers_ = needs_route;
    scene_ = std::move(scene);
    stems_ = std::move(stems);
    trigger_state_ = std::move(triggers);
    route_spans_ = std::move(route_spans);
    scene_loaded_ = true;
    samples_per_beat_ = std::clamp(sample_rate_ * 60.0 / scene_.bpm, 1.0, kMaxFrames);
    return resetPlayback();
}

void Scheduler::discardPendingInput() {
    EnvMessage env_message;
    while (env_queue_.pop(env_message)) {
    }
    PeerMessage peer_message;
    while (peer_queue_.pop(peer_message)) {
    }
    clearRouteGuidance();
}

void Scheduler::pausePlayback() {
    discardPendingInput();
    // Remove the previous peer's influence without evaluating location
    // triggers against a stale fix or advancing any playing voices.
    if (has_peer_ && has_env_) {
        for (const auto& trigger : scene_.triggers) {
            if (trigger.type == "rtpc_continuous" && trigger.source == "peer_distance_m" &&
                matchesConditions(trigger)) {
                setStemGainDb(trigger.rtpc_stem, trigger.rtpc_db_far, 250);
            }
        }
    }
    has_peer_ = false;
    has_env_ = false;
    matched_edge_ = nullptr;
    route_ambiguous_ = false;
    can_interpolate_progress_ = false;
    route_direction_ = 0;
    // Keep visit latches so a resume inside the same zone cannot fire
    // it twice. Only new, consecutive fixes can complete a dwell.
    for (auto& state : trigger_state_) {
        state.stationary_since_ms = state.stationary_last_ms = 0;
        state.stationary_edge = nullptr;
    }
    nearest_node_ = nullptr;
    published_peer_distance_m_.store(-1.0, std::memory_order_relaxed);
    published_nearest_distance_m_.store(0.0, std::memory_order_relaxed);
    publishIds();
}

int32_t Scheduler::resetPlayback() {
    if (!scene_loaded_ || scene_.segments.empty()) {
        return CTUNE_ERR_NO_SCENE;
    }
    discardPendingInput();
    offline_playback_ = false;
    trigger_history_total_ = 0;
    sample_position_ = 0;
    next_variation_sample_ = 0.0;
    pool_index_ = 0;
    // Fixed seed so reset + event replay makes the same choices in WAV bounce.
    variation_state_ = 0x4d595df4d0f33173ULL;
    current_segment_ = nullptr;
    pending_ = {};
    bridge_ = nullptr;
    bridge_position_ = 0;
    nearest_node_ = nullptr;
    matched_edge_ = nullptr;
    can_interpolate_progress_ = false;
    route_ambiguous_ = false;
    route_progress_m_ = physical_progress_m_ = direction_anchor_m_ = 0.0;
    route_direction_ = 0;
    has_env_ = false;
    has_peer_ = false;
    reverb_wet_ = 0.0f;
    reverb_wet_target_ = 0.0f;
    reverb_ramp_coeff_ = 0.0f;
    reverb_index_ = 0;
    std::fill(reverb_buffer_.begin(), reverb_buffer_.end(), 0.0f);
    std::fill(trigger_state_.begin(), trigger_state_.end(), TriggerState{});
    // Preserve only the immutable PCM across playback resets.
    for (auto& entry : stems_) {
        auto source = std::move(entry.second.source);
        entry.second = {};
        entry.second.body_end = source->frameCount();
        entry.second.source = std::move(source);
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
    const SceneSegment* initial = scene_.initial_segment.empty()
                                      ? &scene_.segments.front()
                                      : scene_.findSegment(scene_.initial_segment);
    switchSegment(*initial, 500, pickupFrames(*initial));
    return CTUNE_OK;
}

void Scheduler::updateEnvironment(const ctune_env_state_t& state,
                                  std::optional<SimulationSpan> span) {
    env_queue_.push(EnvMessage{state, span});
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
    const double tau_samples = sample_rate_ * (ramp_ms / 1000.0);
    return static_cast<float>(-std::expm1(-1.0 / tau_samples));
}

void Scheduler::setStemGainLinear(StemChannel& channel, float linear,
                                  int32_t ramp_ms) {
    channel.gain_target = linear;
    channel.ramp_coeff = rampCoeff(ramp_ms);
}

bool Scheduler::setStemGainDb(const std::string& stem, double db,
                              int32_t ramp_ms) {
    auto it = stems_.find(stem);
    if (it == stems_.end() || it->second.ended || !std::isfinite(db)) return false;
    setStemGainLinear(it->second, dbToLinear(db), ramp_ms);
    return true;
}

int64_t Scheduler::pickupFrames(const SceneSegment& segment) const {
    if (segment.pickup_beats <= 0) return 0;
    return roundedFrames(samples_per_beat_ * segment.pickup_beats);
}

void Scheduler::releaseStem(StemChannel& stem, uint64_t tail_frames) {
    const uint64_t eof = stem.source->frameCount();
    if (tail_frames) {
        // Prefer an authored post-body tail. Otherwise continue through any
        // remaining PCM, but never loop it as part of the release.
        stem.tail_position = stem.body_end < eof ? stem.body_end : stem.position;
        stem.tail_end = stem.tail_position + std::min(tail_frames, eof - stem.tail_position);
        stem.tail_gain = stem.gain;
        const auto length = stem.tail_end - stem.tail_position;
        stem.tail_release_per_frame = length ? stem.gain / length : 0.0f;
    }
    stem.gain = stem.gain_target = 0.0f;
    stem.in_segment = false;
    stem.ended = true;
}

size_t Scheduler::chooseVariation(const SceneSegment& segment,
                                  bool repeat_cycle) {
    const size_t count = segment.pool.size();
    if (count <= 1) return 0;
    if (segment.loop_mode != "random_variation") {
        return repeat_cycle ? (pool_index_ + 1) % count : 0;
    }
    // An audio-thread-local PRNG avoids allocations and system calls.
    variation_state_ ^= variation_state_ >> 12;
    variation_state_ ^= variation_state_ << 25;
    variation_state_ ^= variation_state_ >> 27;
    const uint64_t draw = variation_state_ * 0x2545f4914f6cdd1dULL;
    if (!repeat_cycle) return static_cast<size_t>(draw % count);
    // Select from every index except the one that just played.
    const size_t index = static_cast<size_t>(draw % (count - 1));
    return index >= pool_index_ ? index + 1 : index;
}

void Scheduler::switchSegment(const SceneSegment& segment,
                              int32_t crossfade_ms, double downbeat, bool repeat_cycle) {
    const uint64_t tail = current_segment_ && !repeat_cycle
        ? static_cast<uint64_t>(sample_rate_) * std::max(0, current_segment_->tail_ms) / 1000
        : 0;
    for (auto& entry : stems_) {
        auto& stem = entry.second;
        if (stem.in_segment && tail) releaseStem(stem, tail);
        else {
            stem.in_segment = false;
            setStemGainLinear(stem, 0.0f, crossfade_ms);
        }
    }
    const uint64_t pickup = pickupFrames(segment);
    const auto lead = std::max<int64_t>(0, roundedFrames(downbeat) - sample_position_);
    const uint64_t skip = pickup - std::min<uint64_t>(pickup, lead);
    const double cycle = segment.bars > 0
        ? std::clamp(samples_per_beat_ * scene_.beats_per_bar * segment.bars,
                     1.0, kMaxFrames) : 0.0;
    const bool once = segment.loop_mode == "play_once_then_outro";
    double pcm_duration = 1.0;
    pool_index_ = chooseVariation(segment, repeat_cycle);
    auto start = [&](const std::string& name) {
        const auto found = stems_.find(name);
        if (found == stems_.end()) return;
        auto& stem = found->second;
        const uint64_t eof = stem.source->frameCount();
        // Only interpret an authored body boundary when the score opts in;
        // legacy looping layers without pickup/tail keep their file loop.
        const uint64_t body_frames = roundedFrames(downbeat + cycle) - roundedFrames(downbeat);
        stem.body_end = cycle > 0.0 && (once || pickup || segment.tail_ms > 0)
            ? std::min(eof, pickup + body_frames) : eof;
        const uint64_t body_start = std::min(pickup, stem.body_end);
        stem.position = std::min(skip, stem.body_end);
        stem.loop_start = once ? stem.body_end : body_start;
        stem.in_segment = true;
        stem.ended = false;
        pcm_duration = std::max(pcm_duration, static_cast<double>(stem.body_end - body_start));
        setStemGainLinear(stem, 1.0f, crossfade_ms);
    };
    for (const auto& stem : segment.stems) start(stem);
    if (!segment.pool.empty()) start(segment.pool[pool_index_]);
    next_variation_sample_ = once || (!segment.pool.empty() && cycle > 0.0)
        ? downbeat + (cycle > 0.0 ? cycle : pcm_duration) : 0.0;
    current_segment_ = &segment;
    publishIds();
}

bool Scheduler::requestSegment(const std::string& segment_id) {
    if (!current_segment_ || segment_id == current_segment_->id) return false;
    const SceneSegment* target = scene_.findSegment(segment_id);
    if (!target || target == pending_.target) return false;
    const auto* transition = scene_.findTransition(current_segment_->id, segment_id);
    scheduleSwitch(*target, transition);
    return true;
}

void Scheduler::scheduleSwitch(const SceneSegment& target,
                               const SceneTransition* transition, bool at_body_end) {
    const std::string_view quantize = transition
        ? std::string_view(transition->quantize) : std::string_view("next_bar");
    const int32_t crossfade = transition ? std::max(0, transition->crossfade_ms) : 150;
    const int64_t pickup = pickupFrames(target);
    double quantum = samples_per_beat_ * scene_.beats_per_bar;
    if (at_body_end || quantize == "immediate") quantum = 0.0;
    else if (quantize == "next_beat") quantum = samples_per_beat_;
    else if (quantize == "next_phrase") quantum *= 4.0;
    // Grid lines are rendered at ceil(grid), so a fractional grid line
    // between earliest - 1 and earliest already satisfies the lead time.
    const int64_t earliest = sample_position_ + std::max<int64_t>(1, pickup);
    const int64_t downbeat = quantum == 0.0 ? sample_position_ + pickup :
        roundedFrames((std::floor((earliest - 1) / quantum) + 1.0) * quantum);
    const StemSource* bridge = nullptr;
    if (transition && !transition->bridge_clip.empty()) {
        const auto found = stems_.find(transition->bridge_clip);
        if (found != stems_.end()) bridge = found->second.source.get();
    }
    // Start the fill before the incoming pickup when there is room. A late
    // fill starts now and may overlap the incoming segment rather than loop.
    const int64_t pickup_at = std::max(sample_position_, downbeat - pickup);
    const int64_t bridge_at = bridge ? pickup_at - static_cast<int64_t>(
        std::min<uint64_t>(bridge->frameCount(), pickup_at - sample_position_)) : -1;
    pending_ = {&target, bridge, bridge_at, pickup_at, downbeat, crossfade};
    applyScheduledSwitch();
}

void Scheduler::applyScheduledSwitch() {
    if (pending_.bridge_at >= 0 && sample_position_ >= pending_.bridge_at) {
        bridge_ = pending_.bridge;
        bridge_position_ = 0;
        pending_.bridge_at = -1;
    }
    if (!pending_.target || sample_position_ < pending_.pickup_at) return;
    const PendingSwitch next = pending_;
    pending_ = {};
    switchSegment(*next.target, next.crossfade_ms, next.downbeat);
}

void Scheduler::finishOneShot() {
    next_variation_sample_ = 0.0;
    const uint64_t tail = static_cast<uint64_t>(sample_rate_) *
                          std::max(0, current_segment_->tail_ms) / 1000;
    for (auto& entry : stems_) {
        if (entry.second.in_segment) releaseStem(entry.second, tail);
    }
    if (pending_.target) return; // explicit trigger wins
    if (!current_segment_->outro_segment.empty()) {
        const auto* target = scene_.findSegment(current_segment_->outro_segment);
        if (target) {
            const auto* transition = scene_.findTransition(current_segment_->id, target->id);
            scheduleSwitch(*target, transition, /*at_body_end=*/true);
        }
        return;
    }
    // Older scores continue only when a unique valid transition exists.
    const SceneTransition* exit = nullptr;
    const SceneSegment* target = nullptr;
    for (const auto& transition : scene_.transitions) {
        if (transition.from != current_segment_->id || transition.to == transition.from)
            continue;
        const auto* candidate = scene_.findSegment(transition.to);
        if (!candidate) continue;
        if (exit) return;
        exit = &transition;
        target = candidate;
    }
    if (target) scheduleSwitch(*target, exit, /*at_body_end=*/true);
}

void Scheduler::runActions(const SceneTrigger& trigger, ctune_trigger_kind_t kind) {
    uint32_t flags = 0;
    for (const auto& action : trigger.actions) {
        if (action.cmd == "set_stem_gain" &&
            setStemGainDb(action.stem, action.value_db, action.ramp_ms)) {
            flags |= CTUNE_TRIGGER_STEM_GAIN;
        } else if (action.cmd == "set_reverb_wet" && std::isfinite(action.value)) {
            reverb_wet_target_ = static_cast<float>(std::clamp(action.value, 0.0, 1.0));
            reverb_ramp_coeff_ = rampCoeff(action.ramp_ms);
            flags |= CTUNE_TRIGGER_REVERB;
        } else if (action.cmd == "goto_segment" && requestSegment(action.segment)) {
            flags |= CTUNE_TRIGGER_SEGMENT_REQUEST;
        }
    }
    if (offline_playback_ || flags == 0) return;
    if (trigger_history_total_ < CTUNE_TRIGGER_HISTORY_CAPACITY) {
        // An explicit "any" bypasses the filter; it is not a weather/sun condition.
        const auto restricted = [](const auto& names) {
            return !names.empty() && std::find(names.begin(), names.end(), "any") == names.end();
        };
        if (trigger.stationary_ms > 0) flags |= CTUNE_TRIGGER_DWELL;
        if (restricted(trigger.weather)) flags |= CTUNE_TRIGGER_WEATHER;
        if (restricted(trigger.sun_phases)) flags |= CTUNE_TRIGGER_SUN;
        trigger_history_[static_cast<size_t>(trigger_history_total_)] = {
            currentBar(), static_cast<int32_t>(kind), static_cast<int32_t>(flags)};
    }
    if (trigger_history_total_ < std::numeric_limits<int64_t>::max()) ++trigger_history_total_;
}

double Scheduler::peerDistanceMeters() const {
    if (!has_env_ || !has_peer_) return -1.0;
    return geo::haversineMeters(env_.lat_wgs84, env_.lng_wgs84, peer_lat_,
                                peer_lng_);
}

std::vector<Scheduler::RouteSpan> Scheduler::buildRouteSpans(const Scene& scene) {
    std::vector<RouteSpan> spans;
    for (size_t i = 0; i < scene.edges.size(); ++i) {
        const auto& edge = scene.edges[i];
        const auto* from = scene.findNode(edge.from);
        const auto* to = scene.findNode(edge.to);
        if (!from || !to) continue;
        const auto points = route_geometry::buildEdgeGeometry(
            {from->lat_wgs84, from->lng_wgs84}, {to->lat_wgs84, to->lng_wgs84},
            edge.polyline_points, edge.polyline);
        const size_t begin = spans.size();
        double length = 0.0;
        for (size_t j = 1; j < points.size(); ++j) {
            const auto a = points[j - 1];
            const auto b = points[j];
            const double scale = kMetersPerDegree * std::cos((a.lat + b.lat) * kPi / 360.0);
            const double east = std::remainder(b.lng - a.lng, 360.0) * scale;
            const double north = (b.lat - a.lat) * kMetersPerDegree;
            const double span_length = std::hypot(east, north);
            if (span_length < 0.01) continue;
            spans.push_back({i, j - 1, a.lat, a.lng, east, north, scale, span_length, length, 1.0, from == to});
            length += span_length;
        }
        if (length > 0.0 && std::isfinite(edge.distance_m) && edge.distance_m > 0.0) {
            for (size_t j = begin; j < spans.size(); ++j)
                spans[j].distance_scale = edge.distance_m / length;
        }
    }
    return spans;
}

Scheduler::RouteSpan::Projection Scheduler::RouteSpan::project(double lat_wgs84, double lng_wgs84) const {
    const double east = std::remainder(lng_wgs84 - lng, 360.0) * lng_scale;
    const double north = (lat_wgs84 - lat) * kMetersPerDegree;
    const double t = std::clamp((east * east_m + north * north_m) / (length_m * length_m), 0.0, 1.0);
    const double dx = t * east_m - east, dy = t * north_m - north;
    return {t, dx, dy, std::hypot(dx, dy)};
}

void Scheduler::matchRoute(const EnvMessage& message) {
    const auto& state = message.state;
    const SceneEdge* best = nullptr;
    double best_score = std::numeric_limits<double>::infinity();
    double best_progress = 0.0;
    int heading_direction = 0;
    double best_along_m = 0.0;
    route_ambiguous_ = false;
    // Give continuity weight only to a physically plausible pair of fixes.
    // Weather refreshes can resubmit the same measurement at the same time.
    const bool valid = validPoint({state.lat_wgs84, state.lng_wgs84});
    const int64_t elapsed_ms = has_env_ && env_.timestamp_utc_ms > 0 &&
        state.timestamp_utc_ms >= env_.timestamp_utc_ms
        ? state.timestamp_utc_ms - env_.timestamp_utc_ms : -1;
    const double limit_m = 10.0 + 6.0 * (elapsed_ms / 1000.0);
    const bool continuous = valid && matched_edge_ && elapsed_ms >= 0 && elapsed_ms <= 15000 &&
        geo::haversineMeters(env_.lat_wgs84, env_.lng_wgs84,
                             state.lat_wgs84, state.lng_wgs84) <= limit_m;
    const bool heading_valid = state.speed_mps > 0.5f &&
                               state.heading_deg >= 0.0f && state.heading_deg <= 360.0f;
    const double course = heading_valid ? state.heading_deg * kPi / 180.0 : 0.0;
    const double heading_east = std::sin(course), heading_north = std::cos(course);
    if (valid) {
        for (auto& span : route_spans_) {
            span.score = std::numeric_limits<double>::infinity();
            // Self-loop shapes are previewable but aren't trigger edges.
            if (span.self_loop) continue;
            // A simulated walker knows its exact leg, even on coincident
            // forks and self-crossing polylines. Still check the corridor.
            if (message.simulation &&
                (message.simulation->edge_index != span.edge_index ||
                 message.simulation->span_index != span.span_index)) continue;
            const auto& edge = scene_.edges[span.edge_index];
            const auto projection = span.project(state.lat_wgs84, state.lng_wgs84);
            const double distance = projection.distance;
            const double t = projection.t;
            const double alignment = heading_valid
                ? (heading_east * span.east_m + heading_north * span.north_m) / span.length_m
                : 0.0;
            span.along_m = span.start_m + t * span.length_m;
            const bool same = continuous && &edge == matched_edge_ &&
                std::abs(span.along_m - physical_progress_m_) <= limit_m;
            if (distance > (same ? 38.0 : 30.0)) continue;
            // The small signed term favors the matching course on opposite edges.
            span.score = distance - (same ? 5.0 : 0.0) - 6.0 * std::abs(alignment) - alignment;
            if (span.score >= best_score) continue;
            best = &edge;
            best_score = span.score;
            best_progress = span.along_m * span.distance_scale;
            best_along_m = span.along_m;
            heading_direction = alignment > 0.5 ? 1 : alignment < -0.5 ? -1 : 0;
        }
    }
    if (best && !message.simulation) {
        // Nearby spans around a bend can describe the same progress. A
        // competing branch or distant pass on a folded edge cannot. Wait
        // for a clearer fix instead of breaking those ties by JSON order.
        constexpr double kAmbiguityMarginM = 1.5;
        constexpr double kSameVisitM = 12.0;
        for (const auto& span : route_spans_) {
            if (span.score > best_score + kAmbiguityMarginM) continue;
            if (&scene_.edges[span.edge_index] != best ||
                std::abs(span.along_m - best_along_m) > kSameVisitM) {
                route_ambiguous_ = true;
                best = nullptr;
                best_along_m = 0.0;
                best_progress = 0.0;
                heading_direction = 0;
                break;
            }
        }
    }
    previous_progress_m_ = route_progress_m_;
    const bool same_visit = continuous && best == matched_edge_ &&
        std::abs(best_along_m - physical_progress_m_) <= limit_m;
    can_interpolate_progress_ = same_visit && elapsed_ms > 0;
    if (!same_visit) {
        direction_anchor_m_ = best_along_m;
        route_direction_ = heading_direction;
    } else if (std::abs(best_along_m - direction_anchor_m_) >= 5.0) {
        route_direction_ = best_along_m > direction_anchor_m_ ? 1 : -1;
        direction_anchor_m_ = best_along_m;
    } else if (heading_direction != 0) {
        route_direction_ = heading_direction;
    }
    matched_edge_ = best;
    physical_progress_m_ = best_along_m;
    route_progress_m_ = best_progress;
}

bool Scheduler::matchesConditions(const SceneTrigger& trigger) const {
    if (trigger.requires_edge && (!matched_edge_ ||
        trigger.edge_from != matched_edge_->from || trigger.edge_to != matched_edge_->to))
        return false;
    int direction = route_direction_;
    if (trigger.has_progress_range) {
        const double lo = trigger.progress_min_m, hi = trigger.progress_max_m;
        if (!matched_edge_ || !std::isfinite(lo) || !std::isfinite(hi) || lo < 0.0 || lo > hi)
            return false;
        if (route_progress_m_ < lo || route_progress_m_ > hi) {
            // Both samples must be strictly outside on opposite sides. Leaving
            // a range after firing inside it must not count as a second visit.
            if (!can_interpolate_progress_ || trigger.type != "route_progress" ||
                trigger.stationary_ms != 0) return false;
            if (previous_progress_m_ < lo && route_progress_m_ > hi) direction = 1;
            else if (previous_progress_m_ > hi && route_progress_m_ < lo) direction = -1;
            else return false;
        }
    }
    if (!trigger.direction.empty() && trigger.direction != "any" &&
        (!matched_edge_ || !((trigger.direction == "forward" && direction > 0) ||
          (trigger.direction == "reverse" && direction < 0))))
        return false;
    if (!trigger.weather.empty()) {
        constexpr std::string_view names[] = {"unknown", "clear", "cloudy", "overcast",
                                              "rain", "snow", "fog", "thunderstorm"};
        const int weather = env_.weather_code >= 0 && env_.weather_code <= 7
            ? env_.weather_code : CTUNE_WEATHER_UNKNOWN;
        bool matched = false;
        for (const auto& name : trigger.weather) {
            if (name == "any" || name == names[weather]) { matched = true; break; }
        }
        if (!matched) return false;
    }
    if (trigger.has_speed_range &&
        (!std::isfinite(env_.speed_mps) || !std::isfinite(trigger.speed_min_mps) ||
         !std::isfinite(trigger.speed_max_mps) || trigger.speed_min_mps < 0.0 ||
         trigger.speed_min_mps > trigger.speed_max_mps ||
         env_.speed_mps < trigger.speed_min_mps || env_.speed_mps > trigger.speed_max_mps))
        return false;
    if (trigger.stationary_ms < 0) return false;
    if (!trigger.sun_phases.empty()) {
        constexpr std::string_view phases[] = {"night", "dawn", "day", "dusk"};
        const int phase = std::clamp(published_sun_phase_.load(std::memory_order_relaxed), 0, 3);
        bool matched = false;
        for (const auto& name : trigger.sun_phases) {
            if (name == "any" || name == phases[phase]) { matched = true; break; }
        }
        if (!matched) return false;
    }
    return true;
}

void Scheduler::applyEnvironment(const ctune_env_state_t& state, bool evaluate_peer) {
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
    evaluateTriggers(evaluate_peer);
    can_interpolate_progress_ = false;
}

void Scheduler::evaluateTriggers(bool evaluate_peer) {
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

    for (size_t i = 0; i < scene_.triggers.size(); ++i) {
        const auto& trigger = scene_.triggers[i];
        auto& state = trigger_state_[i];
        const bool allowed = matchesConditions(trigger);
        const auto dwellReady = [&](bool eligible, const SceneEdge* edge) {
            if (trigger.stationary_ms == 0) return eligible;
            const auto now = env_.timestamp_utc_ms;
            if (!eligible || !std::isfinite(env_.speed_mps) || env_.speed_mps < 0.0 ||
                env_.speed_mps > trigger.stationary_speed_mps || now <= 0) {
                state.stationary_since_ms = 0;
                return false;
            }
            // Do not count time without updates or keep a dwell across a clock
            // jump, a different edge, or a visit to a different zone.
            if (state.stationary_since_ms == 0 || edge != state.stationary_edge ||
                now < state.stationary_last_ms || now - state.stationary_last_ms > 6000) {
                state.stationary_since_ms = now;
                state.stationary_edge = edge;
            }
            state.stationary_last_ms = now;
            return now - state.stationary_since_ms >= trigger.stationary_ms;
        };
        if (trigger.type == "route_progress" && trigger.has_progress_range) {
            if (route_ambiguous_) {
                // Uncertainty interrupts a dwell, but is not proof that the
                // walker left a progress interval that already fired.
                state.stationary_since_ms = 0;
                continue;
            }
            const double margin = std::max(0.0, trigger.hysteresis_m);
            if (state.edge != matched_edge_) state.fired = false;
            const bool ready = dwellReady(allowed, matched_edge_);
            if (!state.fired && ready) {
                state.fired = true;
                state.edge = matched_edge_;
                runActions(trigger, CTUNE_TRIGGER_ROUTE_PROGRESS);
            }
            // Rearm after evaluation: crossing the far margin ends this visit,
            // including when the entire visit lay between consecutive fixes.
            if (route_progress_m_ < trigger.progress_min_m - margin ||
                route_progress_m_ > trigger.progress_max_m + margin) state.fired = false;
        } else if (trigger.type == "zone_enter" || trigger.type == "zone_exit") {
            const SceneNode* node = scene_.findNode(trigger.target_node);
            if (!node) continue;
            const double d = geo::haversineMeters(
                env_.lat_wgs84, env_.lng_wgs84, node->lat_wgs84,
                node->lng_wgs84);
            // Track geometry independently of conditions. A zone_enter can
            // still fire once on this visit when its conditions become true.
            if (!state.inside && d <= node->radius_m) {
                state.inside = true;
            } else if (state.inside && d > node->radius_m + trigger.hysteresis_m) {
                state.inside = false;
                state.fired = false;
                if (allowed && trigger.type == "zone_exit") runActions(trigger, CTUNE_TRIGGER_ZONE_EXIT);
            }
            if (trigger.type == "zone_enter") {
                const bool ready = dwellReady(allowed && state.inside,
                                              trigger.requires_edge || trigger.has_progress_range
                                                  ? matched_edge_ : nullptr);
                if (!state.fired && ready) {
                    state.fired = true;
                    runActions(trigger, CTUNE_TRIGGER_ZONE_ENTER);
                }
            }
        } else if (evaluate_peer && allowed && trigger.type == "rtpc_continuous" &&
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
        } else if (evaluate_peer && allowed && trigger.type == "multiplayer_rendezvous" &&
                   peer_distance >= 0.0) {
            const SceneNode* node = scene_.findNode(trigger.target_node);
            if (!node) continue;
            const double d = geo::haversineMeters(
                env_.lat_wgs84, env_.lng_wgs84, node->lat_wgs84,
                node->lng_wgs84);
            if (!state.fired && d <= node->radius_m &&
                peer_distance <= trigger.max_peer_distance_m) {
                state.fired = true;
                runActions(trigger, CTUNE_TRIGGER_RENDEZVOUS);
            }
        }
    }
}

int64_t Scheduler::triggerHistory(ctune_trigger_event_t* out, int32_t capacity) const {
    if (!scene_loaded_) return CTUNE_ERR_NO_SCENE;
    if (capacity < 0 || (capacity > 0 && !out)) return CTUNE_ERR_INVALID_ARGUMENT;
    const int64_t count = std::min<int64_t>({trigger_history_total_, capacity, CTUNE_TRIGGER_HISTORY_CAPACITY});
    if (count > 0) std::copy_n(trigger_history_.begin(), count, out);
    return trigger_history_total_;
}

void Scheduler::render(float* interleaved_out, uint32_t frames, bool offline) {
    offline_playback_ = offline;
    std::fill(interleaved_out, interleaved_out + frames * channels_, 0.0f);
    if (!scene_loaded_) return;

    PeerMessage peer_message;
    PeerMessage latest_peer{};
    bool received_peer = false;
    for (size_t i = 0; i < kInputCapacity && peer_queue_.pop(peer_message); ++i) {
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
    EnvMessage env_message;
    // Bound callback work even while a producer is concurrently refilling
    // the queue. Pair peer state with the final fix in this batch only.
    if (env_queue_.pop(env_message)) {
        for (size_t count = 1; ; ++count) {
            EnvMessage next;
            const bool has_next = count < kInputCapacity && env_queue_.pop(next);
            if (use_route_triggers_ && !route_spans_.empty()) matchRoute(env_message);
            applyEnvironment(env_message.state, !has_next);
            if (!has_next) break;
            env_message = next;
        }
    } else if (peer_changed) {
        evaluateTriggers();
    }

    uint32_t rendered = 0;
    while (rendered < frames) {
        applyScheduledSwitch();
        if (next_variation_sample_ > 0.0 &&
            static_cast<double>(sample_position_) >= next_variation_sample_) {
            if (current_segment_->loop_mode == "play_once_then_outro") {
                finishOneShot();
            } else {
                switchSegment(*current_segment_, 300, next_variation_sample_,
                              /*repeat_cycle=*/true);
            }
        }

        uint32_t chunk = std::min<uint32_t>(128, frames - rendered);
        const auto splitAt = [&](int64_t frame) {
            if (frame > sample_position_ && frame - sample_position_ < chunk)
                chunk = static_cast<uint32_t>(frame - sample_position_);
        };
        splitAt(pending_.bridge_at);
        splitAt(pending_.pickup_at);
        if (next_variation_sample_ > 0.0) {
            const double until_cycle = std::ceil(next_variation_sample_) -
                                       static_cast<double>(sample_position_);
            if (until_cycle > 0.0 && until_cycle < chunk) {
                chunk = static_cast<uint32_t>(until_cycle);
            }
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
            const bool audible = channel.gain > 0.0001f || channel.gain_target > 0.0001f;
            if (!channel.ended && (audible || channel.in_segment)) {
                channel.source->mixInto(dst, chunk, audible ? channel.gain : 0.0f,
                    channel.position, channel.body_end, channel.loop_start);
            }
            if (channel.tail_position < channel.tail_end) {
                const auto count = static_cast<uint32_t>(std::min<uint64_t>(
                    chunk, channel.tail_end - channel.tail_position));
                channel.source->mixInto(dst, count, channel.tail_gain,
                    channel.tail_position, channel.tail_end, channel.tail_end,
                    channel.tail_release_per_frame);
                channel.tail_gain = std::max(0.0f, channel.tail_gain -
                                                   channel.tail_release_per_frame * count);
            }
        }
        if (bridge_) {
            const auto end = bridge_->frameCount();
            bridge_->mixInto(dst, chunk, 1.0f, bridge_position_, end, end);
            if (bridge_position_ == end) bridge_ = nullptr;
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

        mixCue(dst, chunk, master);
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
