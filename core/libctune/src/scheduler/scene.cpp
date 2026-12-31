#include "scene.h"

#include "json.h"

#include <algorithm>
#include <cmath>
#include <limits>

namespace ctune {
namespace {

std::string strField(const json::Value& obj, const char* key,
                     const std::string& fallback = "") {
    const json::Value* v = obj.find(key);
    return v ? v->stringOr(fallback) : fallback;
}
double numField(const json::Value& obj, const char* key, double fallback) {
    const json::Value* v = obj.find(key);
    return v ? v->numberOr(fallback) : fallback;
}
int32_t nonnegativeInt(double value) {
    return static_cast<int32_t>(std::clamp(value, 0.0,
        static_cast<double>(std::numeric_limits<int32_t>::max())));
}
std::vector<std::string> stringArray(const json::Value* v) {
    std::vector<std::string> out;
    if (v && v->isArray()) {
        for (const auto& element : v->array) {
            if (element.isString()) out.push_back(element.str);
        }
    }
    return out;
}
TriggerAction parseAction(const json::Value& v) {
    TriggerAction action;
    action.cmd = strField(v, "cmd");
    action.stem = strField(v, "stem");
    action.segment = strField(v, "segment");
    action.value_db = numField(v, "value_db", 0.0);
    action.value = numField(v, "value", 0.0);
    action.ramp_ms = static_cast<int32_t>(numField(v, "ramp_ms", 0.0));
    return action;
}

} // namespace

const SceneNode* Scene::findNode(const std::string& id) const {
    for (const auto& node : nodes) {
        if (node.id == id) return &node;
    }
    return nullptr;
}
const SceneSegment* Scene::findSegment(const std::string& id) const {
    for (const auto& segment : segments) {
        if (segment.id == id) return &segment;
    }
    return nullptr;
}
const SceneSegment* Scene::findSegment(const char* id) const {
    for (const auto& segment : segments) {
        if (segment.id == id) return &segment;
    }
    return nullptr;
}
bool Scene::hasValidOutro(const SceneSegment& segment) const {
    return segment.outro_segment.empty() ||
           (segment.loop_mode == "play_once_then_outro" &&
            segment.outro_segment != segment.id && findSegment(segment.outro_segment));
}
const SceneTransition* Scene::findTransition(std::string_view from,
                                             std::string_view to) const {
    for (const auto& transition : transitions) {
        if (transition.from == from && transition.to == to) return &transition;
    }
    return nullptr;
}

bool parseSceneJson(const std::string& json_text, Scene& out,
                    std::string& error) {
    json::Value root;
    if (!json::parse(json_text, root, error)) return false;
    if (!root.isObject()) {
        error = "score root must be a JSON object";
        return false;
    }
    Scene scene;
    scene.schema_version = strField(root, "schema_version");
    if (const json::Value* meta = root.find("meta")) {
        scene.id = strField(*meta, "id");
        scene.title = strField(*meta, "title");
        scene.coord_system = strField(*meta, "coord_system");
        scene.mode = strField(*meta, "mode", "site_specific");
        scene.total_distance_m = numField(*meta, "total_distance_m", 0.0);
        scene.bpm = numField(*meta, "bpm", 120.0);
        scene.key = strField(*meta, "key");
        if (const json::Value* sig = meta->find("time_signature")) {
            if (sig->isArray() && !sig->array.empty()) {
                scene.beats_per_bar = nonnegativeInt(sig->array[0].numberOr(4.0));
            }
        }
    }
    if (scene.bpm <= 0.0 || scene.beats_per_bar <= 0) {
        error = "meta.bpm and time_signature must be positive";
        return false;
    }

    if (const json::Value* graph = root.find("route_graph")) {
        if (const json::Value* nodes = graph->find("nodes")) {
            if (nodes->isArray()) {
                for (const auto& n : nodes->array) {
                    SceneNode node;
                    node.id = strField(n, "id");
                    node.name = strField(n, "name");
                    node.lat_wgs84 = numField(n, "lat", 0.0);
                    node.lng_wgs84 = numField(n, "lng", 0.0);
                    node.radius_m = numField(n, "radius_m", 25.0);
                    node.role = strField(n, "role");
                    if (!node.id.empty()) scene.nodes.push_back(std::move(node));
                }
            }
        }
        if (const json::Value* edges = graph->find("edges")) {
            if (edges->isArray()) {
                for (const auto& e : edges->array) {
                    SceneEdge edge;
                    edge.from = strField(e, "from");
                    edge.to = strField(e, "to");
                    edge.distance_m = numField(e, "distance_m", 0.0);
                    if (const auto* polyline = e.find("polyline")) {
                        if (polyline->isString()) {
                            edge.polyline = polyline->str;
                        } else if (polyline->isArray()) {
                            for (const auto& point : polyline->array) {
                                double lat = 0.0;
                                double lng = 0.0;
                                if (point.isArray() && point.array.size() >= 2) {
                                    lat = point.array[0].numberOr(1000.0);
                                    lng = point.array[1].numberOr(1000.0);
                                } else if (point.isObject()) {
                                    lat = numField(point, "lat", 1000.0);
                                    lng = numField(point, "lng", 1000.0);
                                } else {
                                    continue;
                                }
                                if (std::isfinite(lat) && std::isfinite(lng) &&
                                    lat >= -90.0 && lat <= 90.0 &&
                                    lng >= -180.0 && lng <= 180.0) {
                                    edge.polyline_points.emplace_back(lat, lng);
                                }
                            }
                        }
                    }
                    scene.edges.push_back(std::move(edge));
                }
            }
        }
    }

    if (const json::Value* music = root.find("music_graph")) {
        if (const auto* initial = music->find("initial_segment")) {
            if (!initial->isString() || initial->str.empty()) {
                error = "music_graph.initial_segment must be a non-empty string";
                return false;
            }
            scene.initial_segment = initial->str;
        }
        if (const json::Value* segments = music->find("segments")) {
            if (segments->isObject()) {
                for (const auto& member : segments->object) {
                    const json::Value& s = member.second;
                    SceneSegment segment;
                    segment.id = member.first;
                    segment.bars = nonnegativeInt(numField(s, "bars", 8.0));
                    segment.loop_mode = strField(s, "loop_mode", "loop");
                    if (const auto* outro = s.find("outro_segment")) {
                        if (!outro->isString() || outro->str.empty()) {
                            error = "segment '" + segment.id + "': outro_segment must be a non-empty string";
                            return false;
                        }
                        segment.outro_segment = outro->str;
                    }
                    segment.stems = stringArray(s.find("stems"));
                    segment.pool = stringArray(s.find("pool"));
                    segment.pickup_beats = nonnegativeInt(numField(s, "pickup_beats", 0.0));
                    segment.tail_ms = nonnegativeInt(numField(s, "tail_ms", 0.0));
                    scene.segments.push_back(std::move(segment));
                }
            }
        }
        if (const json::Value* transitions = music->find("transitions")) {
            if (transitions->isArray()) {
                for (const auto& t : transitions->array) {
                    SceneTransition transition;
                    transition.from = strField(t, "from");
                    transition.to = strField(t, "to");
                    transition.quantize = strField(t, "quantize", "next_bar");
                    transition.bridge_clip = strField(t, "bridge_clip");
                    transition.crossfade_ms = nonnegativeInt(numField(t, "crossfade_ms", 150.0));
                    scene.transitions.push_back(std::move(transition));
                }
            }
        }
    }
    if (scene.segments.empty()) {
        error = "music_graph.segments must define at least one segment";
        return false;
    }
    if (!scene.initial_segment.empty() && !scene.findSegment(scene.initial_segment)) {
        error = "music_graph.initial_segment references an unknown segment";
        return false;
    }
    for (const auto& segment : scene.segments) {
        if (!scene.hasValidOutro(segment)) {
            error = "segment '" + segment.id + "': outro_segment requires play_once_then_outro "
                    "and must reference a different, defined segment";
            return false;
        }
    }

    if (const json::Value* triggers = root.find("triggers")) {
        if (triggers->isArray()) {
            for (const auto& t : triggers->array) {
                SceneTrigger trigger;
                trigger.id = strField(t, "id");
                trigger.type = strField(t, "type");
                trigger.target_node = strField(t, "target_node");
                trigger.hysteresis_m = numField(t, "hysteresis_m", 8.0);
                if (const auto* conditions = t.find("conditions")) {
                    if (const auto* direction = conditions->find("direction")) {
                        trigger.direction = direction->stringOr("");
                        if (!direction->isString() ||
                            (trigger.direction != "any" && trigger.direction != "forward" &&
                             trigger.direction != "reverse")) {
                            trigger.direction = "invalid";
                        }
                    }
                    if (const auto* weather = conditions->find("weather")) {
                        trigger.weather = stringArray(weather);
                        if (!weather->isArray() || trigger.weather.empty() ||
                            trigger.weather.size() != weather->array.size()) {
                            trigger.weather = {""}; // malformed filters never match
                        }
                    }
                    if (const auto* phases = conditions->find("sun_phase")) {
                        trigger.sun_phases = stringArray(phases);
                        if (trigger.sun_phases.empty() ||
                            trigger.sun_phases.size() != phases->array.size()) {
                            trigger.sun_phases = {""}; // malformed filters never match
                        }
                    }
                    if (const auto* speed = conditions->find("speed_mps")) {
                        trigger.has_speed_range = true;
                        trigger.speed_min_mps = 1.0;
                        trigger.speed_max_mps = 0.0;
                        if (speed->isArray() && speed->array.size() == 2) {
                            trigger.speed_min_mps = speed->array[0].numberOr(-1.0);
                            trigger.speed_max_mps = speed->array[1].numberOr(-1.0);
                        }
                    }
                    if (const auto* stationary = conditions->find("stationary_ms")) {
                        const double dwell_ms = stationary->numberOr(-1.0);
                        const auto* threshold = conditions->find("stationary_speed_mps");
                        const double speed_mps = threshold ? threshold->numberOr(-1.0) : 0.5;
                        if ((trigger.type == "zone_enter" || trigger.type == "route_progress") &&
                            std::isfinite(dwell_ms) && dwell_ms >= 0.0 &&
                            dwell_ms <= 24.0 * 60.0 * 60.0 * 1000.0 &&
                            std::floor(dwell_ms) == dwell_ms &&
                            std::isfinite(speed_mps) && speed_mps >= 0.0) {
                            trigger.stationary_ms = static_cast<int64_t>(dwell_ms);
                            trigger.stationary_speed_mps = speed_mps;
                        } else {
                            // Do not drop a malformed predicate and fire unconditionally.
                            trigger.stationary_ms = -1;
                        }
                    }
                    if (const auto* edge = conditions->find("edge")) {
                        trigger.requires_edge = true;
                        trigger.edge_from = strField(*edge, "from");
                        trigger.edge_to = strField(*edge, "to");
                    }
                    if (const auto* progress = conditions->find("progress_m")) {
                        trigger.has_progress_range = true;
                        // Present but malformed ranges never match.
                        trigger.progress_min_m = 1.0;
                        trigger.progress_max_m = 0.0;
                        if (progress->isArray() && progress->array.size() == 2) {
                            trigger.progress_min_m = progress->array[0].numberOr(-1.0);
                            trigger.progress_max_m = progress->array[1].numberOr(-1.0);
                        }
                    }
                }
                trigger.source = strField(t, "source");
                trigger.max_peer_distance_m =
                    numField(t, "max_peer_distance_m", 25.0);
                if (const json::Value* range = t.find("range")) {
                    if (range->isArray() && range->array.size() >= 2) {
                        trigger.range_far_m = range->array[0].numberOr(300.0);
                        trigger.range_near_m = range->array[1].numberOr(30.0);
                    }
                }
                if (const json::Value* action = t.find("action")) {
                    trigger.rtpc_stem = strField(*action, "stem");
                    if (const json::Value* db = action->find("target_db")) {
                        if (db->isArray() && db->array.size() >= 2) {
                            trigger.rtpc_db_far = db->array[0].numberOr(-60.0);
                            trigger.rtpc_db_near = db->array[1].numberOr(-6.0);
                        }
                    }
                }
                if (const json::Value* actions = t.find("actions")) {
                    if (actions->isArray()) {
                        for (const auto& a : actions->array) {
                            trigger.actions.push_back(parseAction(a));
                        }
                    }
                }
                scene.triggers.push_back(std::move(trigger));
            }
        }
    }

    if (const json::Value* slots = root.find("echo_slots")) {
        if (slots->isArray()) {
            for (const auto& s : slots->array) {
                EchoSlot slot;
                slot.node_id = strField(s, "node_id");
                slot.max_duration_s =
                    static_cast<int32_t>(numField(s, "max_duration_s", 8.0));
                slot.dsp_preset = strField(s, "dsp_preset");
                slot.probability = numField(s, "probability", 0.6);
                slot.max_concurrent =
                    static_cast<int32_t>(numField(s, "max_concurrent", 1.0));
                slot.key_lock = strField(s, "key_lock");
                scene.echo_slots.push_back(std::move(slot));
            }
        }
    }

    out = std::move(scene);
    return true;
}

} // namespace ctune
