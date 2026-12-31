#pragma once

#include <cstdint>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace ctune {

/* In-memory form of a .ctune score.json document (see docs/ctune-format.md §3.3). Coordinates are WGS-84, distances meters, gains decibels in
 * the document and linear in the scheduler. */

struct SceneNode {
    std::string id;
    std::string name;
    double lat_wgs84 = 0.0;
    double lng_wgs84 = 0.0;
    double radius_m = 25.0;
    std::string role;
};

struct SceneEdge {
    std::string from;
    std::string to;
    double distance_m = 0.0;
    // Accept explicit WGS-84 [lat,lng] / {lat,lng} points and the
    // legacy encoded-polyline string; the scheduler normalizes both.
    std::string polyline;
    std::vector<std::pair<double, double>> polyline_points;
};

struct SceneSegment {
    std::string id;
    int32_t bars = 8;
    std::string loop_mode; /* random_variation / play_once_then_outro / loop */
    // Optional explicit destination at the end of a one-shot segment.
    std::string outro_segment;
    std::vector<std::string> stems; /* simultaneous layers */
    std::vector<std::string> pool;  /* variation pool, one at a time */
    int32_t pickup_beats = 0; /* PCM prefix before the integer-bar body */
    int32_t tail_ms = 0;      /* maximum release from available PCM */
};

struct SceneTransition {
    std::string from;
    std::string to;
    std::string quantize; /* immediate / next_beat / next_bar / next_phrase */
    std::string bridge_clip;
    int32_t crossfade_ms = 150;
};

struct TriggerAction {
    std::string cmd; /* set_stem_gain / set_reverb_wet / goto_segment */
    std::string stem;
    std::string segment;
    double value_db = 0.0;
    double value = 0.0;
    int32_t ramp_ms = 0;
};

struct SceneTrigger {
    std::string id;
    std::string type; /* zone_enter / zone_exit / route_progress /
                         rtpc_continuous / multiplayer_rendezvous */
    std::string target_node;
    double hysteresis_m = 8.0;
    // Optional predicates on the matched directed edge. Edge selectors use
    // {"from": "node_a", "to": "node_b"}; progress_m is [min, max] on that edge.
    bool requires_edge = false;
    std::string edge_from;
    std::string edge_to;
    bool has_progress_range = false;
    double progress_min_m = 0.0;
    double progress_max_m = 0.0;
    std::string direction;
    std::vector<std::string> weather;
    std::vector<std::string> sun_phases; /* night / dawn / day / dusk */
    bool has_speed_range = false;
    double speed_min_mps = 0.0;
    double speed_max_mps = 0.0;
    int64_t stationary_ms = 0; /* 0: absent; -1: invalid */
    double stationary_speed_mps = 0.5;
    /* rtpc_continuous */
    std::string source; /* peer_distance_m */
    double range_far_m = 300.0;
    double range_near_m = 30.0;
    std::string rtpc_stem;
    double rtpc_db_far = -60.0;
    double rtpc_db_near = -6.0;
    /* multiplayer_rendezvous */
    double max_peer_distance_m = 25.0;
    std::vector<TriggerAction> actions;
};

struct EchoSlot {
    std::string node_id;
    int32_t max_duration_s = 8;
    std::string dsp_preset;
    double probability = 0.6;
    int32_t max_concurrent = 1;
    std::string key_lock;
};

struct Scene {
    std::string id;
    std::string title;
    std::string schema_version;
    std::string coord_system;
    std::string mode; /* site_specific / relocatable / distributed */
    double total_distance_m = 0.0;
    double bpm = 120.0;
    int32_t beats_per_bar = 4;
    std::string key;
    std::vector<SceneNode> nodes;
    std::vector<SceneEdge> edges;
    std::vector<SceneSegment> segments;
    /* Optional explicit entry segment. Older scores fall back to segments.front(). */
    std::string initial_segment;
    std::vector<SceneTransition> transitions;
    std::vector<SceneTrigger> triggers;
    std::vector<EchoSlot> echo_slots;

    const SceneNode* findNode(const std::string& id) const;
    const SceneSegment* findSegment(const std::string& id) const;
    const SceneSegment* findSegment(const char* id) const;
    bool hasValidOutro(const SceneSegment& segment) const;
    const SceneTransition* findTransition(std::string_view from,
                                          std::string_view to) const;
};

/* Parse score.json text. Returns false with a human-readable error. */
bool parseSceneJson(const std::string& json_text, Scene& out,
                    std::string& error);

} // namespace ctune
