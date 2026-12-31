#include <algorithm>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <string>
#include <utility>
#include <vector>

#include "ctune_api.h"
#include "scheduler/package.h"
#include "test_harness.h"

namespace {

struct TestEntry {
    std::string name;
    std::string data;
    uint16_t method = 0; /* 0 stored, 8 deflate */
    std::string compressed; /* when method == 8 */
};

void append16(std::string& out, uint16_t value) {
    out.push_back(static_cast<char>(value));
    out.push_back(static_cast<char>(value >> 8));
}
void append32(std::string& out, uint32_t value) {
    out.push_back(static_cast<char>(value));
    out.push_back(static_cast<char>(value >> 8));
    out.push_back(static_cast<char>(value >> 16));
    out.push_back(static_cast<char>(value >> 24));
}

/* Literal-only fixed-Huffman DEFLATE stream (RFC 1951 3.2.6), enough
 * to exercise the package reader's Huffman path without a compressor
 * dependency in the tests. */
std::string deflateFixed(const std::string& input) {
    std::string out;
    uint32_t bit_buffer = 0;
    int bit_count = 0;
    auto put_bit = [&](int bit) {
        bit_buffer |= static_cast<uint32_t>(bit) << bit_count;
        if (++bit_count == 8) {
            out.push_back(static_cast<char>(bit_buffer));
            bit_buffer = 0;
            bit_count = 0;
        }
    };
    auto put_bits_lsb = [&](uint32_t value, int count) {
        for (int i = 0; i < count; ++i) put_bit((value >> i) & 1);
    };
    auto put_code_msb = [&](uint32_t code, int count) {
        for (int i = count - 1; i >= 0; --i) put_bit((code >> i) & 1);
    };
    auto put_literal = [&](uint32_t symbol) {
        if (symbol < 144) {
            put_code_msb(0x30 + symbol, 8);
        } else if (symbol < 256) {
            put_code_msb(0x190 + (symbol - 144), 9);
        } else if (symbol < 280) {
            put_code_msb(symbol - 256, 7);
        } else {
            put_code_msb(0xC0 + (symbol - 280), 8);
        }
    };
    put_bits_lsb(1, 1); /* final block */
    put_bits_lsb(1, 2); /* fixed Huffman */
    for (unsigned char c : input) put_literal(c);
    put_literal(256); /* end of block */
    if (bit_count > 0) out.push_back(static_cast<char>(bit_buffer));
    return out;
}

/* zlib 1.3 raw DEFLATE (wbits=-15) of 4096 'a' bytes: one dynamic
 * Huffman block using a length/distance back-reference. */
const char* kDynamicDeflateHex =
    "edc1010d000000c2a0acef5fc21e0e28000000e0dd00";

std::string hexToBytes(const std::string& hex) {
    auto nibble = [](char c) {
        return c >= '0' && c <= '9' ? c - '0' : c - 'a' + 10;
    };
    std::string out;
    out.reserve(hex.size() / 2);
    for (size_t i = 0; i + 1 < hex.size(); i += 2) {
        out.push_back(static_cast<char>((nibble(hex[i]) << 4) |
                                        nibble(hex[i + 1])));
    }
    return out;
}

std::string buildZip(const std::vector<TestEntry>& entries) {
    std::string zip;
    std::string central;
    for (const TestEntry& entry : entries) {
        const std::string& payload =
            entry.method == 8 ? entry.compressed : entry.data;
        const uint32_t crc = ctune::package::crc32(
            reinterpret_cast<const uint8_t*>(entry.data.data()),
            entry.data.size());
        const size_t local_offset = zip.size();
        append32(zip, 0x04034b50);
        append16(zip, 20);
        append16(zip, 0); /* flags */
        append16(zip, entry.method);
        append16(zip, 0); /* mod time */
        append16(zip, 0); /* mod date */
        append32(zip, crc);
        append32(zip, static_cast<uint32_t>(payload.size()));
        append32(zip, static_cast<uint32_t>(entry.data.size()));
        append16(zip, static_cast<uint16_t>(entry.name.size()));
        append16(zip, 0); /* extra */
        zip += entry.name;
        zip += payload;

        append32(central, 0x02014b50);
        append16(central, 20); /* version made by */
        append16(central, 20);
        append16(central, 0);
        append16(central, entry.method);
        append16(central, 0);
        append16(central, 0);
        append32(central, crc);
        append32(central, static_cast<uint32_t>(payload.size()));
        append32(central, static_cast<uint32_t>(entry.data.size()));
        append16(central, static_cast<uint16_t>(entry.name.size()));
        append16(central, 0); /* extra */
        append16(central, 0); /* comment */
        append16(central, 0); /* disk start */
        append16(central, 0); /* internal attrs */
        append32(central, 0); /* external attrs */
        append32(central, static_cast<uint32_t>(local_offset));
        central += entry.name;
    }
    const size_t central_offset = zip.size();
    zip += central;
    append32(zip, 0x06054b50);
    append16(zip, 0);
    append16(zip, 0);
    append16(zip, static_cast<uint16_t>(entries.size()));
    append16(zip, static_cast<uint16_t>(entries.size()));
    append32(zip, static_cast<uint32_t>(central.size()));
    append32(zip, static_cast<uint32_t>(central_offset));
    append16(zip, 0); /* comment */
    return zip;
}

const char* kManifest = R"({
  "id": "ct_test",
  "title": "在中间见",
  "version": "1.0.0",
  "author": "chartune test",
  "coord_system": "WGS84",
  "score": "score.json"
})";

const char* kScore = R"({
  "schema_version": "1.0.0",
  "meta": {"id": "ct_test", "title": "在中间见", "mode": "site_specific",
           "coord_system": "WGS84", "total_distance_m": 800, "bpm": 108,
           "time_signature": [4, 4], "key": "D_major"},
  "route_graph": {"nodes": [
      {"id": "n_gate", "lat": 30.2431, "lng": 120.1412, "radius_m": 25}],
    "edges": []},
  "music_graph": {"segments": {
      "seg_intro": {"bars": 8, "loop_mode": "loop", "stems": []}},
    "transitions": []},
  "triggers": [],
  "echo_slots": []
})";

std::vector<TestEntry> packageEntries(bool deflate_score,
                                      bool corrupt_checksum) {
    const std::string audio = "not really ogg, never decoded in tests";
    std::string score_digest = ctune::package::sha256Hex(kScore);
    if (corrupt_checksum) score_digest[0] = score_digest[0] == '0' ? '1' : '0';
    const std::string checksums =
        ctune::package::sha256Hex(kManifest) + "  manifest.json\n" +
        score_digest + "  score.json\n" +
        ctune::package::sha256Hex(audio) + "  audio/piano_a.ogg\n";
    TestEntry score{"score.json", kScore, 0, ""};
    if (deflate_score) {
        score.method = 8;
        score.compressed = deflateFixed(kScore);
    }
    return {
        {"manifest.json", kManifest, 0, ""},
        score,
        {"checksum.sha256", checksums, 0, ""},
        {"audio/piano_a.ogg", audio, 0, ""},
    };
}

void writeFile(const std::filesystem::path& path, const std::string& data) {
    std::ofstream out(path, std::ios::binary | std::ios::trunc);
    out << data;
}

std::string scorePackage(const std::string& score, const std::string& audio) {
    const std::string sums =
        ctune::package::sha256Hex(kManifest) + "  manifest.json\n" +
        ctune::package::sha256Hex(score) + "  score.json\n" +
        ctune::package::sha256Hex(audio) + "  audio/piano.ogg\n";
    return buildZip({
        {"work/manifest.json", kManifest, 0, ""},
        {"work/score.json", score, 0, ""},
        {"work/checksum.sha256", sums, 0, ""},
        {"work/audio/piano.ogg", audio, 0, ""},
    });
}

void checkAudioReferences(const std::filesystem::path& dir) {
    const auto path = (dir / "stems.ctune").string();
    const auto target = (dir / "stems").string();
    const std::string score = R"({
        "music_graph": {
            "segments":{"intro":{"stems":["piano.ogg"],"pool":["audio/piano.ogg"]}},
            "transitions":[{"bridge_clip":"audio/piano.ogg"}]
        },
        "triggers":[{"action":{"stem":"audio/piano.ogg"},
                     "actions":[{"cmd":"set_stem_gain","stem":"audio/piano.ogg"}]}]
    })";
    writeFile(path, scorePackage(score, "test"));
    ctune::package::ExtractedPackage package;
    std::string error;
    CHECK(ctune::package::extractPackage(path, target, package, error) == CTUNE_OK);
    if (!package.scene.segments.empty()) {
        CHECK(package.scene.segments.front().pool.at(0) == "piano.ogg");
        CHECK(package.scene.transitions.at(0).bridge_clip == "piano.ogg");
        CHECK(package.scene.triggers.at(0).rtpc_stem == "piano.ogg");
        CHECK(package.scene.triggers.at(0).actions.at(0).stem == "piano.ogg");
    }
    for (const auto* name : {"../outside.ogg", "/outside.ogg", "missing.ogg"}) {
        auto invalid = score;
        invalid.replace(invalid.find("piano.ogg"), 9, name);
        writeFile(path, scorePackage(invalid, "test"));
        CHECK(ctune_inspect_package(path.c_str(), nullptr) == CTUNE_ERR_INVALID_PACKAGE);
    }
    writeFile(path, scorePackage(score, "not audio"));
    auto* invalid_audio_engine = ctune_create(48000, 2);
    CHECK(ctune_load_package(invalid_audio_engine, path.c_str(), target.c_str(),
                             nullptr) == CTUNE_ERR_ASSET_NOT_FOUND);
    char error_detail[256]{};
    ctune_get_last_error(error_detail, static_cast<int32_t>(sizeof(error_detail)));
    CHECK(std::string(error_detail).find("audio/piano.ogg") != std::string::npos);
    ctune_destroy(invalid_audio_engine);
#ifdef CTUNE_TEST_VORBIS_FILE
    std::ifstream input(CTUNE_TEST_VORBIS_FILE, std::ios::binary);
    const std::string ogg{std::istreambuf_iterator<char>(input), {}};
    CHECK(!ogg.empty());
    writeFile(path, scorePackage(score, ogg));
    auto* engine = ctune_create(44100, 2);
    CHECK(ctune_load_package(engine, path.c_str(), target.c_str(), nullptr) == CTUNE_OK);
    std::filesystem::remove_all(target);
    std::vector<float> samples(44100 * 2);
    ctune_render(engine, samples.data(), 44100);
    float peak = 0;
    for (float sample : samples) peak = std::max(peak, std::abs(sample));
    CHECK(peak > 0.001f);
    ctune_destroy(engine);
#endif
}

#ifdef CTUNE_TEST_VORBIS_FILE
// Constant PCM levels distinguish pickup/body/tail without bundled music.
void writeTestWav(const std::filesystem::path& path, const std::vector<int16_t>& pcm) {
    const auto bytes = static_cast<uint32_t>(2 * pcm.size());
    std::string wav = "RIFF";
    append32(wav, 36 + bytes);
    wav += "WAVEfmt ";
    append32(wav, 16);
    append16(wav, 1); // integer PCM
    append16(wav, 1); // mono
    append32(wav, 8000);
    append32(wav, 16000);
    append16(wav, 2);
    append16(wav, 16);
    wav += "data";
    append32(wav, bytes);
    for (const auto value : pcm) append16(wav, static_cast<uint16_t>(value));
    writeFile(path, wav);
}

void checkPausedAudio(const std::filesystem::path& dir) {
    // The sign flips 250 ms into playback, independent of output time.
    std::vector<int16_t> pcm(8000, 8192);
    std::fill(pcm.begin() + 2000, pcm.end(), -8192);
    writeTestWav(dir / "levels.wav", pcm);
    const auto assets = dir.string();
    constexpr const char* score = R"({
        "meta":{"bpm":120,"time_signature":[1,4]},
        "route_graph":{"nodes":[],"edges":[]},
        "music_graph":{"segments":{"loop":{"stems":["levels.wav"]}}}})";
    auto* engine = ctune_create(8000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, assets.c_str()) == CTUNE_OK);
    const auto path = (dir / "paused.wav").string();
    ctune_bounce_event_t log[4]{};
    log[0].offset_ms = 150;
    log[0].type = CTUNE_BOUNCE_EVENT_PAUSE;
    log[1].offset_ms = 400;
    log[1].type = CTUNE_BOUNCE_EVENT_MASTER_GAIN;
    log[1].master_gain = 0.5f;
    log[2].offset_ms = 850;
    log[2].type = CTUNE_BOUNCE_EVENT_RESUME;
    log[3].offset_ms = 1050;
    log[3].type = CTUNE_BOUNCE_EVENT_PAUSE;
    ctune_bounce_options_t options{};
    options.output_wav_path = path.c_str();
    options.duration_ms = 1200;
    options.bits_per_sample = 16;
    options.master_gain = 1.0f;
    options.events = log;
    options.event_count = 4;
    ctune_bounce_result_t result{};
    CHECK(ctune_bounce_to_wav(engine, &options, &result) == CTUNE_OK);
    CHECK(result.frames_written == 9600);
    ctune_playback_state_t state{};
    ctune_get_playback_state(engine, &state);
    CHECK(state.bar_index == 0); // Only 350 ms of musical time.
    ctune_destroy(engine);
    std::ifstream input(path, std::ios::binary);
    const std::vector<unsigned char> wav{std::istreambuf_iterator<char>(input), {}};
    CHECK(wav.size() == 44 + 9600 * 2);
    if (wav.size() != 44 + 9600 * 2) return;
    auto at = [&](size_t frame) {
        const auto i = 44 + frame * 2;
        return static_cast<int16_t>(wav[i] | (wav[i + 1] << 8));
    };
    CHECK(at(1199) > 0);
    auto silent = [](unsigned char byte) { return byte == 0; };
    CHECK(std::all_of(wav.begin() + 44 + 1200 * 2, wav.begin() + 44 + 6800 * 2, silent));
    CHECK(at(6800) > 0);
    CHECK(at(7599) > 0);
    CHECK(at(7600) < 0);
    CHECK(std::all_of(wav.begin() + 44 + 8400 * 2, wav.end(), silent));
}

void checkTransitionAudio(const std::filesystem::path& dir) {
    writeTestWav(dir / "fill.wav", std::vector<int16_t>(160, 8192));
    std::vector<int16_t> once(8000, 8192);
    std::fill(once.begin(), once.begin() + 4000, 4096);
    once.resize(8160, 16384);
    writeTestWav(dir / "once.wav", once);
    const auto assets = dir.string();
    constexpr const char* score = R"({
        "meta":{"bpm":120,"time_signature":[1,4]},
        "route_graph":{"nodes":[{"id":"gate","lat":0,"lng":0}]},
        "music_graph":{"segments":{"intro":{},"once":{
          "bars":1,"loop_mode":"play_once_then_outro","stems":["once.wav"],
          "pickup_beats":1,"tail_ms":20}},"transitions":[
          {"from":"intro","to":"once","quantize":"next_bar",
           "crossfade_ms":0,"bridge_clip":"fill.wav"}]},
        "triggers":[{"id":"gate","type":"zone_enter","target_node":"gate",
                     "actions":[{"cmd":"goto_segment","segment":"once"}]}]})";
    auto* engine = ctune_create(8000, 1);
    CHECK(engine != nullptr);
    if (!engine) return;
    CHECK(ctune_load_scene_json(engine, score, assets.c_str()) == CTUNE_OK);
    float first = 0;
    ctune_render(engine, &first, 1);
    ctune_env_state_t fix{};
    fix.timestamp_utc_ms = 1710000000000LL;
    ctune_update_environment(engine, &fix);
    std::vector<float> samples(12200);
    ctune_render(engine, samples.data(), static_cast<uint32_t>(samples.size()));
    auto at = [&](size_t frame) { return samples.at(frame - 1); };
    CHECK(at(3839) == 0.0f);
    CHECK(at(3840) > 0.24f); // bridge before the pickup, played once
    CHECK(at(4000) > 0.12f && at(4000) < 0.13f);
    CHECK(at(7999) < 0.13f);
    CHECK(at(8000) > 0.24f && at(8000) < 0.26f);
    CHECK(at(12000) > 0.49f); // authored tail, not a restart of the pickup
    CHECK(at(12159) > 0.0f && at(12159) < 0.01f);
    CHECK(at(12160) == 0.0f);
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == 1);

    // Bounce replays the same gate but must not replace the live snapshot
    // with a second, offline performance history.
    const auto path = (dir / "gate-replay.wav").string();
    ctune_bounce_event_t event{};
    event.type = CTUNE_BOUNCE_EVENT_ENVIRONMENT;
    event.env = fix;
    ctune_bounce_options_t options{};
    options.output_wav_path = path.c_str();
    options.duration_ms = 2500;
    options.bits_per_sample = 16;
    options.master_gain = 1.0f;
    options.events = &event;
    options.event_count = 1;
    CHECK(ctune_bounce_to_wav(engine, &options, nullptr) == CTUNE_OK);
    ctune_playback_state_t replay{};
    ctune_get_playback_state(engine, &replay);
    CHECK(std::string(replay.segment_id) == "once");
    CHECK(ctune_get_trigger_history(engine, nullptr, 0) == 0);
    ctune_destroy(engine);
}
#endif

int32_t countingProgress(void* user_data, int64_t done, int64_t total) {
    int* calls = static_cast<int*>(user_data);
    (*calls)++;
    (void)done;
    (void)total;
    return 0;
}
int32_t cancellingProgress(void*, int64_t, int64_t) { return 1; }

} // namespace

void run_package_tests() {
    CHECK(ctune::package::sha256Hex("abc") ==
          "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    CHECK(ctune::package::crc32(
              reinterpret_cast<const uint8_t*>("123456789"), 9) ==
          0xCBF43926u);

    const std::filesystem::path dir =
        std::filesystem::temp_directory_path() / "ctune_test_package";
    std::error_code ec;
    std::filesystem::remove_all(dir, ec);
    std::filesystem::create_directories(dir);
    checkAudioReferences(dir);
#ifdef CTUNE_TEST_VORBIS_FILE
    checkTransitionAudio(dir);
    checkPausedAudio(dir);
#endif

    const std::filesystem::path package_path = dir / "test.ctune";
    writeFile(package_path, buildZip(packageEntries(false, false)));

    ctune_package_info_t info{};
    CHECK(ctune_inspect_package(package_path.string().c_str(), &info) ==
          CTUNE_OK);
    CHECK(std::string(info.id) == "ct_test");
    CHECK(info.entry_count == 4);
    CHECK(info.audio_file_count == 1);
    CHECK(info.checksum_verified == 1);
    CHECK(info.bpm == 108.0);
    CHECK(info.total_distance_m == 800.0);

    /* DEFLATE-compressed score.json inspects identically. */
    const std::filesystem::path deflated_path = dir / "deflated.ctune";
    writeFile(deflated_path, buildZip(packageEntries(true, false)));
    CHECK(ctune_inspect_package(deflated_path.string().c_str(), &info) ==
          CTUNE_OK);

    /* Dynamic Huffman with a back-reference (SPEC 5.6). */
    {
        const std::string repeated(4096, 'a');
        const std::string audio = "not really ogg, never decoded in tests";
        const std::string checksums =
            ctune::package::sha256Hex(kManifest) +
            "  manifest.json\n" +
            ctune::package::sha256Hex(kScore) + "  score.json\n" +
            ctune::package::sha256Hex(audio) +
            "  audio/piano_a.ogg\n" +
            ctune::package::sha256Hex(repeated) +
            "  audio/dynamic.ogg\n";
        std::vector<TestEntry> dynamic = {
            {"manifest.json", kManifest, 0, ""},
            {"score.json", kScore, 0, ""},
            {"checksum.sha256", checksums, 0, ""},
            {"audio/piano_a.ogg", audio, 0, ""},
            {"audio/dynamic.ogg", repeated, 8,
             hexToBytes(kDynamicDeflateHex)},
        };
        const std::filesystem::path dynamic_path = dir / "dynamic.ctune";
        writeFile(dynamic_path, buildZip(dynamic));
        CHECK(ctune_inspect_package(dynamic_path.string().c_str(), &info) ==
              CTUNE_OK);
        CHECK(info.entry_count == 5);
    }

    /* A wrong digest in checksum.sha256 is a checksum mismatch. */
    const std::filesystem::path corrupt_path = dir / "corrupt.ctune";
    writeFile(corrupt_path, buildZip(packageEntries(false, true)));
    CHECK(ctune_inspect_package(corrupt_path.string().c_str(), &info) ==
          CTUNE_ERR_CHECKSUM_MISMATCH);
    char error_text[256] = {};
    CHECK(ctune_get_last_error(error_text, sizeof(error_text)) > 0);
    CHECK(std::string(error_text).find("score.json") != std::string::npos);

    /* Extraction stops at the bad digest before writing that entry. */
    {
        ctune::package::ExtractedPackage bad;
        std::string bad_error;
        const std::filesystem::path bad_dir = dir / "bad_extracted";
        CHECK(ctune::package::extractPackage(
                  corrupt_path.string(), bad_dir.string(), bad,
                  bad_error) == CTUNE_ERR_CHECKSUM_MISMATCH);
        CHECK(!std::filesystem::exists(bad_dir / "score.json"));
    }

    /* Zip-slip entries are rejected before anything is extracted. */
    std::vector<TestEntry> evil = packageEntries(false, false);
    evil.push_back({"../evil.txt", "evil", 0, ""});
    const std::filesystem::path evil_path = dir / "evil.ctune";
    writeFile(evil_path, buildZip(evil));
    CHECK(ctune_inspect_package(evil_path.string().c_str(), &info) ==
          CTUNE_ERR_INVALID_PACKAGE);

    /* Load + offline bounce through the public C API. */
    ctune_engine_t* engine = ctune_create(48000, 2);
    CHECK(engine != nullptr);
    const std::string early_path = (dir / "early.wav").string();
    ctune_bounce_options_t early{};
    early.output_wav_path = early_path.c_str();
    early.duration_ms = 100;
    early.bits_per_sample = 16;
    early.master_gain = -1.0f;
    CHECK(ctune_bounce_to_wav(engine, &early, nullptr) ==
          CTUNE_ERR_NO_SCENE);

    const std::filesystem::path extract_dir = dir / "extracted";
    CHECK(ctune_load_package(engine, package_path.string().c_str(),
                             extract_dir.string().c_str(), &info) ==
          CTUNE_OK);
    CHECK(std::filesystem::exists(extract_dir / "audio" / "piano_a.ogg"));
    CHECK(ctune_reset_playback(engine) == CTUNE_OK);

    /* The package reader hands the engine its already-parsed score. */
    {
        ctune::package::ExtractedPackage probed;
        std::string probe_error;
        const std::filesystem::path probe_dir = dir / "probed";
        CHECK(ctune::package::extractPackage(
                  package_path.string(), probe_dir.string(), probed,
                  probe_error) == CTUNE_OK);
        CHECK(probed.scene.segments.size() == 1);
        CHECK(probed.scene.bpm == 108.0);
    }

    ctune_bounce_event_t events[4]{};
    events[0].offset_ms = 0;
    events[0].type = CTUNE_BOUNCE_EVENT_ENVIRONMENT;
    events[0].env.lat_wgs84 = 30.2431;
    events[0].env.lng_wgs84 = 120.1412;
    events[0].env.timestamp_utc_ms = 1710000000000LL;
    events[0].env.weather_code = CTUNE_WEATHER_CLEAR;
    events[1].offset_ms = 100;
    events[1].type = CTUNE_BOUNCE_EVENT_PEER;
    events[1].peer_lat_wgs84 = 30.2432;
    events[1].peer_lng_wgs84 = 120.1413;
    events[1].peer_timestamp_utc_ms = 1710000000100LL;
    events[2].offset_ms = 125;
    events[2].type = CTUNE_BOUNCE_EVENT_MASTER_GAIN;
    events[2].master_gain = 0.35f;
    events[3].offset_ms = 150;
    events[3].type = CTUNE_BOUNCE_EVENT_CLEAR_PEER;

    const std::string wav_path = (dir / "bounce.wav").string();
    int progress_calls = 0;
    ctune_bounce_options_t options{};
    options.output_wav_path = wav_path.c_str();
    options.duration_ms = 200;
    options.bits_per_sample = 16;
    options.master_gain = -1.0f;
    options.fade_out_ms = 10;
    options.events = events;
    options.event_count = 4;
    options.progress = countingProgress;
    options.progress_user_data = &progress_calls;
    ctune_bounce_result_t result{};
    CHECK(ctune_bounce_to_wav(engine, &options, &result) == CTUNE_OK);
    CHECK(result.frames_written == 9600);
    ctune_playback_state_t final_state{};
    ctune_get_playback_state(engine, &final_state);
    CHECK(final_state.peer_distance_m == -1.0);
    CHECK(result.peak_linear == 0.0f); /* segment carries no stems */
    CHECK(progress_calls >= 1);
    CHECK(std::filesystem::file_size(wav_path) ==
          44 + 9600 * 2 * 2); /* header + stereo 16-bit frames */
    {
        std::ifstream wav(wav_path, std::ios::binary);
        char riff[4] = {};
        wav.read(riff, 4);
        CHECK(std::string(riff, 4) == "RIFF");
    }

    // A full frame must fail before opening the existing output for writing.
    std::vector<ctune_bounce_event_t> crowded(65, events[1]);
    options.events = crowded.data();
    options.event_count = 65;
    CHECK(ctune_bounce_to_wav(engine, &options, &result) == CTUNE_ERR_INVALID_ARGUMENT);
    CHECK(std::filesystem::file_size(wav_path) == 44 + 9600 * 2 * 2);
    options.events = events;
    options.event_count = 4;

    // Validate pause boundaries before opening the file, including
    // equal-offset commands in their original submission order.
    ctune_bounce_event_t controls[2]{};
    options.events = controls;
    options.event_count = 2;
    controls[0].type = CTUNE_BOUNCE_EVENT_PAUSE;
    for (const auto invalid : {CTUNE_BOUNCE_EVENT_PAUSE, CTUNE_BOUNCE_EVENT_ENVIRONMENT,
                               CTUNE_BOUNCE_EVENT_PEER}) {
        controls[1].type = invalid;
        CHECK(ctune_bounce_to_wav(engine, &options, nullptr) == CTUNE_ERR_INVALID_ARGUMENT);
    }
    controls[0].type = CTUNE_BOUNCE_EVENT_RESUME;
    controls[1].type = CTUNE_BOUNCE_EVENT_PAUSE;
    CHECK(ctune_bounce_to_wav(engine, &options, nullptr) == CTUNE_ERR_INVALID_ARGUMENT);
    CHECK(std::filesystem::file_size(wav_path) == 44 + 9600 * 2 * 2);
    controls[0].type = CTUNE_BOUNCE_EVENT_PAUSE;
    controls[1].type = CTUNE_BOUNCE_EVENT_RESUME;
    CHECK(ctune_bounce_to_wav(engine, &options, nullptr) == CTUNE_OK);

    /* Cancelling through the progress callback deletes the partial even
     * if the whole output so far consists of paused frames. */
    options.event_count = 1;
    const std::string cancelled_path = (dir / "cancelled.wav").string();
    options.output_wav_path = cancelled_path.c_str();
    options.duration_ms = 1000;
    options.progress = cancellingProgress;
    options.progress_user_data = nullptr;
    CHECK(ctune_bounce_to_wav(engine, &options, &result) ==
          CTUNE_ERR_CANCELLED);
    CHECK(!std::filesystem::exists(cancelled_path));

    ctune_destroy(engine);
    std::filesystem::remove_all(dir, ec);
}
