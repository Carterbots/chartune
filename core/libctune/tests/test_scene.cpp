#include <string>
#include <vector>

#include "ctune_api.h"
#include "scheduler/json.h"
#include "scheduler/scene.h"
#include "test_harness.h"

namespace {

void checkEnvironmentConditionParsing() {
    ctune::Scene scene;
    std::string error;
    const std::string score = R"({
      "meta":{"bpm":120,"time_signature":[4,4]},
      "route_graph":{"nodes":[],"edges":[]},
      "music_graph":{"segments":{"loop":{}}},
      "triggers":[{"id":"dwell","type":"route_progress",
        "conditions":{"sun_phase":["dusk"],"speed_mps":[0,2],
                       "stationary_ms":5000,"stationary_speed_mps":0.4}}]})";
    CHECK(ctune::parseSceneJson(score, scene, error));
    CHECK(scene.triggers.size() == 1);
    if (scene.triggers.size() == 1) {
        const auto& trigger = scene.triggers.front();
        CHECK(trigger.sun_phases.size() == 1 && trigger.sun_phases[0] == "dusk");
        CHECK(trigger.has_speed_range && trigger.speed_min_mps == 0.0 &&
              trigger.speed_max_mps == 2.0);
        CHECK(trigger.stationary_ms == 5000 && trigger.stationary_speed_mps == 0.4);
    }
}

void checkStationaryZoneTrigger() {
    constexpr const char* score = R"({
      "meta":{"bpm":120,"time_signature":[1,4]},
      "route_graph":{"nodes":[{"id":"stop","lat":0,"lng":0,"radius_m":20}],"edges":[]},
      "music_graph":{"initial_segment":"before","segments":{"before":{},"after":{}},
        "transitions":[{"from":"before","to":"after","quantize":"immediate"}]},

      "triggers":[{"id":"rest","type":"zone_enter","target_node":"stop",
        "conditions":{"stationary_ms":2000,"stationary_speed_mps":0.5},
        "actions":[{"cmd":"goto_segment","segment":"after"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    auto state = ctune_env_state_t{};
    state.lat_wgs84 = 0.0;
    state.lng_wgs84 = 0.0;
    state.weather_code = CTUNE_WEATHER_CLEAR;
    state.speed_mps = 0.0f;
    state.timestamp_utc_ms = 1782014400000LL;
    auto submit = [&](int64_t timestamp, float speed) {
        state.timestamp_utc_ms = timestamp;
        state.speed_mps = speed;
        ctune_update_environment(engine, &state);
        float sample = 0.0f;
        ctune_render(engine, &sample, 1);
        ctune_playback_state_t playback{};
        ctune_get_playback_state(engine, &playback);
        return std::string(playback.segment_id);
    };
    const int64_t start = state.timestamp_utc_ms;
    CHECK(submit(start, 0.0f) == "before");
    CHECK(submit(start + 1000, 0.0f) == "before");
    // A high-speed sample resets dwell; the next stationary samples start over.
    CHECK(submit(start + 2000, 1.0f) == "before");
    CHECK(submit(start + 3000, 0.0f) == "before");
    CHECK(submit(start + 5000, 0.0f) == "after");
    ctune_trigger_event_t fired[2]{};
    CHECK(ctune_get_trigger_history(engine, fired, 2) == 1);
    CHECK(fired[0].bar_index == 0);
    CHECK(fired[0].kind == CTUNE_TRIGGER_ZONE_ENTER);
    CHECK((fired[0].flags & CTUNE_TRIGGER_SEGMENT_REQUEST) != 0);
    CHECK((fired[0].flags & CTUNE_TRIGGER_DWELL) != 0);
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    CHECK(ctune_get_trigger_history(engine, fired, 2) == 0);
    CHECK(submit(start, 0.0f) == "before");
    state.timestamp_utc_ms = start + 2000;
    ctune_update_environment(engine, &state);
    ctune_update_peer(engine, 0, 0, state.timestamp_utc_ms);
    ctune_pause(engine); // Discard queued inputs and the incomplete dwell.
    CHECK(submit(start + 3000, 0.0f) == "before");
    ctune_playback_state_t resumed{};
    ctune_get_playback_state(engine, &resumed);
    CHECK(resumed.peer_distance_m == -1.0);
    CHECK(submit(start + 5000, 0.0f) == "after");
    ctune_destroy(engine);
}

void checkRouteProgressCrossing() {
    constexpr const char* score = R"({
      "meta":{"bpm":120,"time_signature":[1,4]},
      "route_graph":{"nodes":[{"id":"a","lat":0,"lng":0},
        {"id":"b","lat":0,"lng":0.002}],
        "edges":[{"from":"a","to":"b","distance_m":200}]},
      "music_graph":{"initial_segment":"before","segments":{"before":{},"after":{}},
        "transitions":[{"from":"before","to":"after","quantize":"immediate"}]},
      "triggers":[{"id":"cross","type":"route_progress",
        "conditions":{"edge":{"from":"a","to":"b"},"progress_m":[99,101],
                      "direction":"forward"},
        "actions":[{"cmd":"goto_segment","segment":"after"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    ctune_env_state_t fix{};
    fix.weather_code = CTUNE_WEATHER_CLEAR;
    fix.speed_mps = 1.0f;
    fix.heading_deg = 90.0f;
    fix.timestamp_utc_ms = 1710000000000LL;
    auto step = [&](double lng) {
        fix.lng_wgs84 = lng;
        fix.timestamp_utc_ms += 1000;
        ctune_update_environment(engine, &fix);
        float sample = 0.0f;
        ctune_render(engine, &sample, 1);
        ctune_playback_state_t playback{};
        ctune_get_playback_state(engine, &playback);
        return std::string(playback.segment_id);
    };
    CHECK(step(0.0) == "before");
    CHECK(step(0.002) == "before"); // Implausible 222 m jump in one second.
    CHECK(step(0.00102) == "before");
    CHECK(step(0.00098) == "before"); // Reverse crossing.
    fix.timestamp_utc_ms += 15000;
    CHECK(step(0.00102) == "before"); // Stale pair.
    CHECK(step(0.00098) == "before");
    ctune_pause(engine);
    CHECK(step(0.00102) == "before"); // No crossing through a pause.
    CHECK(step(0.00098) == "before");
    CHECK(step(0.00102) == "after"); // Valid crossing from 98 m to 102 m.
    ctune_trigger_event_t fired{};
    CHECK(ctune_get_trigger_history(engine, &fired, 1) == 1);
    CHECK(fired.kind == CTUNE_TRIGGER_ROUTE_PROGRESS);
    CHECK(fired.flags == CTUNE_TRIGGER_SEGMENT_REQUEST);
    ctune_destroy(engine);
}

void checkTriggerHistory() {
    auto* engine = ctune_create(8000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == CTUNE_ERR_NO_SCENE);
    constexpr const char* score = R"({
      "meta":{"bpm":120,"time_signature":[1,4]},
      "route_graph":{"nodes":[{"id":"a","lat":0,"lng":0,"radius_m":20}]},
      "music_graph":{"initial_segment":"first","segments":{"first":{},"next":{}}},
      "triggers":[
        {"type":"zone_enter","target_node":"a","conditions":{"weather":["clear"],"sun_phase":["any"]},
         "actions":[{"cmd":"set_reverb_wet","value":0.5},{"cmd":"goto_segment","segment":"next"}]},
        {"type":"zone_enter","target_node":"a","actions":[{"cmd":"set_reverb_wet","value":0.3},{"cmd":"goto_segment","segment":"next"}]},
        {"type":"zone_enter","target_node":"a","actions":[{"cmd":"set_stem_gain","stem":"absent"}]},
        {"type":"zone_exit","target_node":"a","actions":[{"cmd":"set_reverb_wet","value":0}]},
        {"type":"multiplayer_rendezvous","target_node":"a","actions":[{"cmd":"set_reverb_wet","value":0.2}]},
        {"type":"rtpc_continuous","source":"peer_distance_m"}]})";
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    CHECK(ctune_get_trigger_history(engine, nullptr, 1) == CTUNE_ERR_INVALID_ARGUMENT);
    CHECK(ctune_get_trigger_history(engine, nullptr, -1) == CTUNE_ERR_INVALID_ARGUMENT);
    ctune_env_state_t fix{};
    fix.weather_code = CTUNE_WEATHER_CLEAR;
    fix.timestamp_utc_ms = 1710000000000LL;
    std::vector<float> samples(4000); // One bar at 120 bpm in 1/4 time.
    auto visit = [&](double lat, int frames = 1) {
        fix.lat_wgs84 = lat;
        fix.timestamp_utc_ms += 1000;
        ctune_update_environment(engine, &fix);
        ctune_render(engine, samples.data(), frames);
    };
    ctune_update_peer(engine, 0, 0, fix.timestamp_utc_ms);
    visit(0, 4000);
    // Two entries for the two reverb triggers, plus the rendezvous.
    // The missing stem and continuous RTPC add no entries.
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == 3);
    ctune_pause(engine);
    visit(0);
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == 3);
    visit(0.001);
    ctune_trigger_event_t entries[CTUNE_TRIGGER_HISTORY_CAPACITY + 1]{};
    CHECK(ctune_get_trigger_history(engine, entries, 1) == 4);
    CHECK(entries[0].bar_index == 0 && entries[0].kind == CTUNE_TRIGGER_ZONE_ENTER);
    CHECK(entries[0].flags == (CTUNE_TRIGGER_REVERB | CTUNE_TRIGGER_SEGMENT_REQUEST | CTUNE_TRIGGER_WEATHER));
    CHECK(entries[1].kind == 0); // A one-entry destination only receives the first event.
    CHECK(ctune_get_trigger_history(engine, entries, 4) == 4);
    CHECK(entries[1].kind == CTUNE_TRIGGER_ZONE_ENTER);
    CHECK(entries[1].flags == CTUNE_TRIGGER_REVERB); // Duplicate pending switch rejected.
    CHECK(entries[2].kind == CTUNE_TRIGGER_RENDEZVOUS);
    CHECK(entries[3].kind == CTUNE_TRIGGER_ZONE_EXIT && entries[3].bar_index == 1);
    // Each exit rearms the per-trigger visit state, so the next entry may
    // fire both discrete enter triggers again. Rendezvous remains one-shot;
    // continuous RTPC never adds a discrete entry.
    constexpr int visits = 70;
    for (int i = 0; i < visits; ++i) {
        visit(0);
        visit(0.001);
    }
    CHECK(ctune_get_trigger_history(engine, entries, CTUNE_TRIGGER_HISTORY_CAPACITY + 1) == 4 + 3 * visits);
    CHECK(entries[CTUNE_TRIGGER_HISTORY_CAPACITY - 1].kind == CTUNE_TRIGGER_ZONE_EXIT);
    CHECK(entries[CTUNE_TRIGGER_HISTORY_CAPACITY].kind == 0);
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == 0);
    ctune_destroy(engine);
}

void checkSimulatedRouteSpan() {
    constexpr const char* score = R"({
      "meta":{"bpm":120,"time_signature":[1,4]},
      "route_graph":{"nodes":[{"id":"a","lat":0,"lng":0},
        {"id":"b","lat":0,"lng":0.002},{"id":"c","lat":0,"lng":0.002}],
        "edges":[{"from":"a","to":"a"},
                 {"from":"a","to":"b","distance_m":200},
                 {"from":"a","to":"c","distance_m":600,
                  "polyline":[[0,0.002],[0,0]]}]},
      "music_graph":{"initial_segment":"start","segments":{"start":{},"direct":{},"late":{}},
        "transitions":[{"from":"start","to":"direct","quantize":"immediate"},
                       {"from":"start","to":"late","quantize":"immediate"}]},
      "triggers":[{"id":"direct","type":"route_progress",
        "conditions":{"edge":{"from":"a","to":"b"},"progress_m":[99,101]},
        "actions":[{"cmd":"goto_segment","segment":"direct"}]},
        {"id":"late","type":"route_progress",
        "conditions":{"edge":{"from":"a","to":"c"},"progress_m":[499,501]},
        "actions":[{"cmd":"goto_segment","segment":"late"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    ctune_env_state_t fix{};
    fix.timestamp_utc_ms = 1710000000000LL;
    fix.lng_wgs84 = 0.001;
    auto render = [&]() {
        float sample = 0.0f;
        ctune_render(engine, &sample, 1);
        ctune_playback_state_t playback{};
        ctune_get_playback_state(engine, &playback);
        return std::string(playback.segment_id);
    };
    auto enqueue = [&](uint32_t edge, uint32_t span) {
        fix.timestamp_utc_ms += 1000;
        ctune_update_simulated_environment(engine, &fix, edge, span);
    };
    enqueue(0, 0);  // Skipped self-edge must not renumber the two branches.
    enqueue(1, 5);
    enqueue(9, 0);
    CHECK(render() == "start");
    fix.lat_wgs84 = 0.001;
    enqueue(2, 2);  // Correct span but far outside the corridor.
    CHECK(render() == "start");
    fix.lat_wgs84 = 0;
    enqueue(2, 0);
    CHECK(render() == "start");  // First pass, 100 m into the longer edge.
    enqueue(2, 2);
    enqueue(2, 0);  // Hints travel with each queued fix, including within a batch.
    CHECK(render() == "late");
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    enqueue(1, 0);
    CHECK(render() == "direct");
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    enqueue(2, 0);
    CHECK(render() == "start");
    fix.lat_wgs84 = 0.001;
    ctune_update_environment(engine, &fix);  // Leave both corridors.
    fix.lat_wgs84 = 0;
    ctune_update_environment(engine, &fix);  // Ambiguous ordinary fix: no guessed branch.
    CHECK(render() == "start");
    ctune_destroy(engine);
}

void checkAmbiguousGpsRoute() {
    // Both edges approach the same junction from different directions.
    // No course at the junction: require a plausible approach to choose one.
    constexpr const char* score = R"({
      "meta":{"bpm":120,"time_signature":[1,4]},
      "route_graph":{"nodes":[{"id":"west","lat":0,"lng":-0.001},
        {"id":"south","lat":-0.001,"lng":0},{"id":"join","lat":0,"lng":0}],
        "edges":[{"from":"west","to":"join","distance_m":100},
                 {"from":"south","to":"join","distance_m":100}]},
      "music_graph":{"initial_segment":"start","segments":{"start":{},"found":{}},
        "transitions":[{"from":"start","to":"found","quantize":"immediate"}]},
      "triggers":[{"id":"west","type":"route_progress",
        "conditions":{"edge":{"from":"west","to":"join"},"progress_m":[99,101]},
        "actions":[{"cmd":"goto_segment","segment":"found"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    ctune_env_state_t fix{};
    fix.timestamp_utc_ms = 1710000000000LL;
    fix.speed_mps = 1.2f;
    fix.heading_deg = -1.0f;
    auto step = [&](double lng, int64_t delta_ms) {
        fix.lng_wgs84 = lng;
        fix.timestamp_utc_ms += delta_ms;
        ctune_update_environment(engine, &fix);
        float sample = 0;
        ctune_render(engine, &sample, 1);
        ctune_playback_state_t playback{};
        ctune_get_playback_state(engine, &playback);
        return std::string(playback.segment_id);
    };
    CHECK(step(0, 1000) == "start"); // No basis for preferring the first edge.
    CHECK(step(-0.00008, 1000) == "start");
    CHECK(step(0, 15001) == "start"); // Stale approach cannot resolve the tie.
    CHECK(step(-0.00080, 1000) == "start");
    CHECK(step(0, 1000) == "start"); // Nor can a jump of nearly 90 metres.
    CHECK(step(-0.00008, 1000) == "start");
    CHECK(step(0, 6000) == "found");
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    fix.heading_deg = 90.0f;
    CHECK(step(0, 1000) == "found"); // A clear course also resolves the fork.
    ctune_destroy(engine);
}

void checkRouteAndOutro() {
    constexpr const char* score = R"({
        "meta":{"bpm":120,"time_signature":[1,4]},
        "route_graph":{"nodes":[{"id":"fork","lat":0,"lng":0},
          {"id":"east","lat":0,"lng":0.002},{"id":"north","lat":0.002,"lng":0}],
          "edges":[{"from":"fork","to":"north","distance_m":200},
                   {"from":"fork","to":"east","distance_m":200,
                    "polyline":"??gEgEfEgE"}]},
        "music_graph":{"initial_segment":"loop","segments":{
          "loop":{},"once":{"bars":1,"loop_mode":"play_once_then_outro",
                            "outro_segment":"release"},"release":{},"other":{}},
          "transitions":[{"from":"loop","to":"once","quantize":"immediate"},
                           {"from":"once","to":"release"},
                           {"from":"once","to":"other"}]},
        "triggers":[{"id":"east_progress","type":"route_progress",
          "conditions":{"edge":{"from":"fork","to":"east"},"progress_m":[80,120],
                         "direction":"forward","weather":["clear"]},
          "actions":[{"cmd":"goto_segment","segment":"once"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, "") == CTUNE_OK);
    ctune_env_state_t fix{};
    fix.timestamp_utc_ms = 1710000000000LL;
    fix.weather_code = CTUNE_WEATHER_CLEAR;
    fix.speed_mps = 1.0f;
    auto step = [&](double lat, double lng, float heading) {
        fix.lat_wgs84 = lat;
        fix.lng_wgs84 = lng;
        fix.heading_deg = heading;
        fix.timestamp_utc_ms += 1000;
        ctune_update_environment(engine, &fix);
        float sample;
        ctune_render(engine, &sample, 1);
    };
    auto segment = [&]() {
        ctune_playback_state_t state{};
        ctune_get_playback_state(engine, &state);
        return std::string(state.segment_id);
    };
    step(0.001, 0, 0);
    CHECK(segment() == "loop"); // other branch, same edge-local progress
    // The polyline midpoint is north of the endpoint chord, outside its corridor.
    step(0.001, 0.001, 270);
    CHECK(segment() == "loop"); // matching branch, reverse
    fix.weather_code = CTUNE_WEATHER_RAIN;
    step(0.001, 0.001, 90);
    CHECK(segment() == "loop"); // matching branch and direction, wrong weather
    fix.weather_code = CTUNE_WEATHER_CLEAR;
    step(0.001, 0.001, 90);
    CHECK(segment() == "once");
    std::vector<float> beat(24000);
    ctune_render(engine, beat.data(), 23999);
    CHECK(segment() == "once");
    ctune_render(engine, beat.data(), 1);
    CHECK(segment() == "release");
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    CHECK(segment() == "loop");
    step(0.001, 0.001, 90);
    CHECK(segment() == "once");
    ctune_destroy(engine);
}

} // namespace

void run_scene_tests() {
    checkEnvironmentConditionParsing();
    checkStationaryZoneTrigger();
    checkTriggerHistory();
    checkRouteProgressCrossing();
    checkSimulatedRouteSpan();
    checkAmbiguousGpsRoute();
    checkRouteAndOutro();
    const std::string json = R"({
      "schema_version": "1.0.0",
      "meta": {"id": "ct_test", "title": "在中间见", "mode": "site_specific",
               "total_distance_m": 1600, "bpm": 108,
               "time_signature": [4, 4], "key": "D_major"},
      "route_graph": {
        "nodes": [
          {"id": "n_west_gate", "name": "公园西门", "lat": 30.2431,
           "lng": 120.1412, "radius_m": 25, "role": "west_piano"},
          {"id": "n_pavilion", "name": "湖心亭", "lat": 30.2460,
           "lng": 120.1490, "radius_m": 30, "role": "shared"}
        ],
        "edges": [{"from": "n_west_gate", "to": "n_pavilion",
                   "distance_m": 800, "polyline": "..."}]
      },
      "music_graph": {
        "segments": {
          "seg_intro": {"bars": 8, "loop_mode": "random_variation",
                        "pool": ["piano_a.ogg", "piano_b.ogg"]},
          "seg_chorus": {"bars": 16, "loop_mode": "play_once_then_outro",
                         "stems": ["piano_chorus.ogg", "cello_chorus.ogg"]}
        },
        "transitions": [{"from": "seg_intro", "to": "seg_chorus",
                         "quantize": "next_bar", "crossfade_ms": 150}]
      },
      "triggers": [
        {"id": "trg_reunion", "type": "multiplayer_rendezvous",
         "target_node": "n_pavilion", "max_peer_distance_m": 25,
         "actions": [{"cmd": "goto_segment", "segment": "seg_chorus"}]},
        {"id": "trg_blend", "type": "rtpc_continuous",
         "source": "peer_distance_m", "range": [300, 30],
         "action": {"cmd": "set_stem_gain", "stem": "cello_chorus.ogg",
                    "target_db": [-60, -6]}}
      ],
      "echo_slots": [{"node_id": "n_pavilion", "max_duration_s": 8,
                      "dsp_preset": "ethereal_memory_v1",
                      "probability": 0.6, "max_concurrent": 1,
                      "key_lock": "D_major"}]
    })";
    ctune::Scene scene;
    std::string error;
    CHECK(ctune::parseSceneJson(json, scene, error));
    CHECK(scene.bpm == 108.0);
    CHECK(scene.beats_per_bar == 4);
    CHECK(scene.nodes.size() == 2);
    CHECK(scene.segments.size() == 2);
    CHECK(scene.segments[0].id == "seg_intro");
    CHECK(scene.segments[0].pool.size() == 2);
    CHECK(scene.triggers.size() == 2);
    CHECK(scene.triggers[1].range_far_m == 300.0);
    CHECK(scene.triggers[1].rtpc_db_near == -6.0);
    CHECK(scene.echo_slots.size() == 1);
    CHECK(scene.findNode("n_pavilion") != nullptr);
    CHECK(scene.findSegment("seg_chorus") != nullptr);
    CHECK(scene.findTransition("seg_intro", "seg_chorus") != nullptr);

    ctune::Scene bad;
    CHECK(!ctune::parseSceneJson("{not json", bad, error));
    CHECK(!ctune::parseSceneJson("{\"meta\": {}}", bad, error));

    ctune::json::Value value;
    CHECK(!ctune::json::parse(std::string(65, '[') + "0" + std::string(65, ']'),
                             value, error));
    CHECK(!ctune::json::parse("1e999", value, error));
    ctune::Scene invalid_outro;
    CHECK(!ctune::parseSceneJson(R"({"music_graph":{"segments":{
      "once":{"loop_mode":"loop","outro_segment":"missing"}}}})",
      invalid_outro, error));

    // Transition matching uses the full ID even though the ABI snapshot
    // exposes a fixed-size string field.
    const std::string intro = "intro_" + std::string(70, 'a');
    const std::string score =
        R"({"route_graph":{"nodes":[{"id":"gate","lat":30,"lng":120}]},
          "music_graph":{"segments":{")" + intro +
        R"(":{},"outro":{}},"transitions":[{"from":")" + intro +
        R"(","to":"outro","quantize":"immediate"}]},
          "triggers":[{"id":"enter","type":"zone_enter","target_node":"gate",
                       "actions":[{"cmd":"goto_segment","segment":"outro"}]}]})";
    auto* engine = ctune_create(48000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score.c_str(), "") == CTUNE_OK);
    ctune_env_state_t environment{};
    environment.lat_wgs84 = 30;
    environment.lng_wgs84 = 120;
    environment.timestamp_utc_ms = 1710000000000LL;
    ctune_update_environment(engine, &environment);
    float sample = 0;
    ctune_render(engine, &sample, 1);
    ctune_playback_state_t snapshot{};
    ctune_get_playback_state(engine, &snapshot);
    CHECK(std::string(snapshot.segment_id) == "outro");
    CHECK(std::string(snapshot.nearest_node_id) == "gate");
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(std::string(snapshot.segment_id) == intro.substr(0, 63));
    CHECK(std::string(snapshot.nearest_node_id).empty());

    // Loading a scene with a missing stem must leave the previous scene intact.
    constexpr int32_t kFramesPerBeat = 24000; // 48 kHz at 120 BPM
    std::vector<float> beat(kFramesPerBeat);
    ctune_update_environment(engine, &environment);
    ctune_render(engine, beat.data(), kFramesPerBeat);
    constexpr const char* kMissingStemScore = R"({"music_graph":{"segments":{
        "missing":{"stems":["chartune_missing_stem_regression/audio.wav"]}}}})";
    CHECK(ctune_load_scene_json(engine, kMissingStemScore, "") ==
          CTUNE_ERR_ASSET_NOT_FOUND);
    CHECK(ctune_load_scene_json_with_resolver(engine, kMissingStemScore, nullptr, nullptr) ==
          CTUNE_ERR_INVALID_ARGUMENT);
    std::string unresolved;
    const auto reject_asset = [](const char* reference, void* user_data) -> const char* {
        *static_cast<std::string*>(user_data) = reference;
        return nullptr;
    };
    CHECK(ctune_load_scene_json_with_resolver(engine, kMissingStemScore,
                                             reject_asset, &unresolved) ==
          CTUNE_ERR_ASSET_NOT_FOUND);
    CHECK(unresolved == "chartune_missing_stem_regression/audio.wav");
    ctune_get_playback_state(engine, &snapshot);
    CHECK(std::string(snapshot.segment_id) == "outro");
    CHECK(snapshot.beat_in_bar == 1);
    ctune_render(engine, beat.data(), kFramesPerBeat);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(std::string(snapshot.segment_id) == "outro");
    CHECK(snapshot.beat_in_bar == 2);

    // A successful reload discards both old telemetry and queued fixes.
    ctune_update_environment(engine, &environment);
    CHECK(ctune_load_scene_json(engine, score.c_str(), "") == CTUNE_OK);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(snapshot.beat_in_bar == 0);
    ctune_render(engine, &sample, 1);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(std::string(snapshot.segment_id) == intro.substr(0, 63));
    CHECK(std::string(snapshot.nearest_node_id).empty());

    // Dropping a connection invalidates its last fix and any queued fixes,
    // even if the queue fills while playback is paused.
    ctune_update_environment(engine, &environment);
    ctune_update_peer(engine, 30, 120, environment.timestamp_utc_ms);
    ctune_render(engine, &sample, 1);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(snapshot.peer_distance_m == 0.0);
    for (int i = 0; i < 64; ++i) {
        ctune_update_peer(engine, 30, 120, environment.timestamp_utc_ms);
    }
    ctune_clear_peer(engine);
    ctune_render(engine, &sample, 1);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(snapshot.peer_distance_m < 0.0);

    // A fix from the new connection is accepted after invalidation.
    ctune_update_peer(engine, 30, 120, environment.timestamp_utc_ms);
    ctune_render(engine, &sample, 1);
    ctune_get_playback_state(engine, &snapshot);
    CHECK(snapshot.peer_distance_m == 0.0);
    ctune_destroy(engine);
}
