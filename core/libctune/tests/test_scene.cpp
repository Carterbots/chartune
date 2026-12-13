#include <string>

#include "scheduler/scene.h"
#include "test_harness.h"

void run_scene_tests() {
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
}
