#include "scheduler.h"

#include <algorithm>
#include <cmath>
#include <numbers>

#include "geo.h"
#include "route_geometry.h"

namespace ctune {

// Single control-thread producer. The command serial distinguishes two cues
// panned to the same side. Clear supersedes even an as-yet unrendered cue.
void Scheduler::publishCue(Cue cue) {
    const uint32_t serial = (cue_command_.load(std::memory_order_relaxed) + 4u) & ~3u;
    cue_command_.store(serial | static_cast<uint32_t>(cue), std::memory_order_release);
}

void Scheduler::clearRouteGuidance() {
    guidance_ = {};
    publishCue(Cue::Silent);
}

int32_t Scheduler::updateRouteGuidance(double lat, double lng, int64_t elapsed_ms,
                                       float accuracy_m, float speed_mps, float course_deg) {
    if (!can_guide_ || elapsed_ms < 0) return -1;
    auto& g = guidance_;
    if (elapsed_ms <= g.last_ms) return -1;
    if (!route_geometry::validPoint({lat, lng}) || !(accuracy_m > 0 && accuracy_m <= 20) ||
        !std::isfinite(speed_mps) || speed_mps > 6) {
        g.near_since_ms = g.far_since_ms = -1;
        publishCue(Cue::Silent);
        return -1;
    }
    if (g.last_ms >= 0) {
        const int64_t gap = elapsed_ms - g.last_ms;
        const double step = geo::haversineMeters(g.lat, g.lng, lat, lng);
        if (gap > 10000 || !(step <= 10.0 + 6.0 * (gap / 1000.0))) {
            // A jump or long gap cannot be evidence of walking off a route.
            // Reacquire it before announcing another departure.
            clearRouteGuidance();
        } else if (gap > 5000) {
            g.near_since_ms = g.far_since_ms = -1;
        }
    }
    g.lat = lat;
    g.lng = lng;
    g.last_ms = elapsed_ms;

    // Read only immutable geometry, never the audio thread's match scores.
    // The union of all edges is deliberate: choosing another branch is fine.
    auto nearest = route_spans_.front().project(lat, lng);
    for (size_t i = 1; i < route_spans_.size(); ++i) {
        const auto p = route_spans_[i].project(lat, lng);
        if (p.distance < nearest.distance) nearest = p;
    }
    if (nearest.distance <= 20) {
        g.far_since_ms = -1;
        if (g.near_since_ms < 0) g.near_since_ms = elapsed_ms;
        if (elapsed_ms - g.near_since_ms >= 1500) {
            g.engaged = true;
            g.departed = false;
        }
        publishCue(Cue::Silent);
        return g.engaged && !g.departed ? 0 : -1;
    }
    g.near_since_ms = -1;
    if (!g.engaged || nearest.distance <= 30.0 + accuracy_m) {
        g.far_since_ms = -1;
        if (!g.engaged) return -1;
        return g.departed ? 1 : 0;
    }
    if (g.far_since_ms < 0) g.far_since_ms = elapsed_ms;
    if (elapsed_ms - g.far_since_ms < 3000) return g.departed ? 1 : -1;
    const bool first = !g.departed;
    g.departed = true;
    // No timer-driven sound: repeats need fresh evidence and movement.
    if (g.cue_ms >= 0 && (elapsed_ms - g.cue_ms < 30000 || (!first && speed_mps < 0.5f)))
        return 1;

    Cue cue = Cue::Center;
    if (speed_mps >= 0.5f && course_deg >= 0 && course_deg < 360 && nearest.distance < 500) {
        // Project onto the walker's right (east when walking due north).
        const double course = course_deg * std::numbers::pi / 180.0;
        const double east = std::cos(course), north = -std::sin(course);
        const auto side = [&](const RouteSpan::Projection& p) {
            const double lateral = p.east_to_route * east + p.north_to_route * north;
            if (std::abs(lateral) <= std::max(0.35 * p.distance, 2.0 * accuracy_m)) return Cue::Center;
            return lateral > 0 ? Cue::Right : Cue::Left;
        };
        cue = side(nearest);
        // Check all plausible projections, not just the next vertex of a
        // densely sampled line. Don't steer between competing branches.
        if (cue != Cue::Center) {
            for (const auto& span : route_spans_) {
                const auto p = span.project(lat, lng);
                if (p.distance <= nearest.distance + 2.0 * accuracy_m && side(p) != cue) {
                    cue = Cue::Center;
                    break;
                }
            }
        }
    }
    publishCue(cue);
    g.cue_ms = elapsed_ms;
    return 1;
}

void Scheduler::mixCue(float* dst, uint32_t frames, float master) {
    const uint32_t command = cue_command_.load(std::memory_order_acquire);
    const Cue cue = static_cast<Cue>(command & 3u);
    if (cue == Cue::Silent) return;
    if (command != rendered_cue_) {
        rendered_cue_ = command;
        cue_frame_ = 0;
        cue_filter_[0] = cue_filter_[1] = 0;
    }
    const int64_t length = static_cast<int64_t>(sample_rate_) * 3 / 4;
    if (cue_frame_ >= length) return;
    if (master == 0.0f) {
        cue_frame_ += frames;
        cue_filter_[0] = cue_filter_[1] = 0;
        return;
    }
    // Short, softly struck chime, mixed after the comb so it leaves no tail
    // in the score. Brief low-pass ducking never changes stem or master state.
    const float alpha = 1.0f - std::exp(-2.0f * std::numbers::pi_v<float> * 1500 / sample_rate_);
    for (uint32_t i = 0; i < frames && cue_frame_ < length; ++i, ++cue_frame_) {
        const double t = static_cast<double>(cue_frame_) / sample_rate_;
        const double phase = 2.0 * std::numbers::pi * 740.0 * t;
        const double fade = std::min({1.0, t * 25, (0.75 - t) * 5});
        const float bell = static_cast<float>(0.085 * fade * std::exp(-5.5 * t) *
            (std::sin(phase) + 0.22 * std::sin(2.71 * phase)));
        for (int ch = 0; ch < channels_; ++ch) {
            float& sample = dst[i * channels_ + ch];
            auto& filtered = cue_filter_[ch];
            filtered += alpha * (sample - filtered);
            const float pan = channels_ == 1 || cue == Cue::Center ? 0.75f :
                ((ch == 0) == (cue == Cue::Left) ? 1.0f : 0.25f);
            sample += static_cast<float>(fade) * (0.32f * filtered - 0.45f * sample) + master * pan * bell;
        }
    }
}

} // namespace ctune
