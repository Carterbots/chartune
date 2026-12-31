#include "bounce.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <vector>

namespace ctune {
namespace {

constexpr int64_t kMaxDurationMs = 4LL * 60 * 60 * 1000; /* 4 hours */
constexpr uint32_t kBlockFrames = 4096;

void append16(std::vector<uint8_t>& out, uint16_t value) {
    out.push_back(static_cast<uint8_t>(value));
    out.push_back(static_cast<uint8_t>(value >> 8));
}
void append32(std::vector<uint8_t>& out, uint32_t value) {
    out.push_back(static_cast<uint8_t>(value));
    out.push_back(static_cast<uint8_t>(value >> 8));
    out.push_back(static_cast<uint8_t>(value >> 16));
    out.push_back(static_cast<uint8_t>(value >> 24));
}
void appendTag(std::vector<uint8_t>& out, const char* tag) {
    out.insert(out.end(), tag, tag + 4);
}

/* Canonical WAV header (44 bytes, 56 for float); sizes are known before rendering
 * because the bounce duration is fixed up front. */
std::vector<uint8_t> wavHeader(int32_t sample_rate, int32_t channels,
                               int32_t bits_per_sample, int64_t frames) {
    const bool is_float = bits_per_sample == 32;
    const uint16_t block_align =
        static_cast<uint16_t>(channels * (bits_per_sample / 8));
    const uint32_t data_bytes =
        static_cast<uint32_t>(frames * block_align);
    std::vector<uint8_t> header;
    appendTag(header, "RIFF");
    append32(header, (is_float ? 48 : 36) + data_bytes);
    appendTag(header, "WAVE");
    appendTag(header, "fmt ");
    append32(header, 16);
    append16(header, is_float ? 3 : 1); /* IEEE float / PCM */
    append16(header, static_cast<uint16_t>(channels));
    append32(header, static_cast<uint32_t>(sample_rate));
    append32(header, static_cast<uint32_t>(sample_rate) * block_align);
    append16(header, block_align);
    append16(header, static_cast<uint16_t>(bits_per_sample));
    if (is_float) {
        /* The fact chunk is required for IEEE-float WAV. */
        appendTag(header, "fact");
        append32(header, 4);
        append32(header, static_cast<uint32_t>(frames));
    }
    appendTag(header, "data");
    append32(header, data_bytes);
    return header;
}

void encodeBlock(const float* samples, size_t count,
                 int32_t bits_per_sample, std::vector<uint8_t>& out) {
    out.clear();
    out.reserve(count * static_cast<size_t>(bits_per_sample / 8));
    for (size_t i = 0; i < count; ++i) {
        const float clamped = std::clamp(samples[i], -1.0f, 1.0f);
        if (bits_per_sample == 16) {
            const auto value = static_cast<int16_t>(
                std::lrint(clamped * 32767.0f));
            append16(out, static_cast<uint16_t>(value));
        } else if (bits_per_sample == 24) {
            const int32_t value =
                static_cast<int32_t>(std::lrint(clamped * 8388607.0f));
            out.push_back(static_cast<uint8_t>(value));
            out.push_back(static_cast<uint8_t>(value >> 8));
            out.push_back(static_cast<uint8_t>(value >> 16));
        } else {
            uint32_t bits = 0;
            const float value = samples[i]; /* float WAV keeps headroom */
            std::memcpy(&bits, &value, sizeof(bits));
            append32(out, bits);
        }
    }
}

bool cancelled(const ctune_bounce_options_t& options) {
    return options.cancel_flag != nullptr && *options.cancel_flag != 0;
}

} // namespace

int32_t bounceToWav(Scheduler& scheduler,
                    const ctune_bounce_options_t& options,
                    ctune_bounce_result_t& out, std::string& error) {
    out = ctune_bounce_result_t{};
    if (options.output_wav_path == nullptr ||
        options.output_wav_path[0] == '\0' || options.duration_ms <= 0 ||
        options.duration_ms > kMaxDurationMs ||
        (options.bits_per_sample != 16 && options.bits_per_sample != 24 &&
         options.bits_per_sample != 32) ||
        !std::isfinite(options.master_gain) || options.fade_out_ms < 0 ||
        options.fade_out_ms > options.duration_ms ||
        options.event_count < 0 ||
        (options.event_count > 0 && options.events == nullptr)) {
        error = "invalid bounce options";
        return CTUNE_ERR_INVALID_ARGUMENT;
    }
    if (!scheduler.sceneLoaded()) {
        error = "no scene is loaded; load a score or .ctune package first";
        return CTUNE_ERR_NO_SCENE;
    }
    const int32_t sample_rate = scheduler.sampleRate();
    const int32_t channels = scheduler.channels();
    const int64_t total_frames =
        options.duration_ms * sample_rate / 1000;
    if (total_frames <= 0) {
        error = "bounce duration is shorter than one frame";
        return CTUNE_ERR_INVALID_ARGUMENT;
    }
    const uint32_t block_align =
        static_cast<uint32_t>(channels * (options.bits_per_sample / 8));
    const uint32_t riff_overhead = options.bits_per_sample == 32 ? 48u : 36u;
    if (total_frames > static_cast<int64_t>((0xFFFFFFFFu - riff_overhead) / block_align)) {
        error = "bounce would exceed the 4 GiB WAV limit";
        return CTUNE_ERR_INVALID_ARGUMENT;
    }
    int64_t previous_offset_ms = 0;
    int64_t previous_frame = -1;
    size_t environment_count = 0, peer_count = 0;
    bool log_paused = false;
    for (int32_t i = 0; i < options.event_count; ++i) {
        const ctune_bounce_event_t& event = options.events[i];
        if (event.offset_ms < 0 || event.offset_ms < previous_offset_ms ||
            event.offset_ms > options.duration_ms) {
            error = "bounce events must be sorted by offset_ms within "
                    "the bounce duration";
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        // Equal-frame inputs queue before the next render. Reject overflow
        // before truncating the output or resetting the stopped scheduler.
        const int64_t frame = event.offset_ms * sample_rate / 1000;
        if (frame != previous_frame) {
            previous_frame = frame;
            environment_count = peer_count = 0;
        }
        switch (event.type) {
            case CTUNE_BOUNCE_EVENT_PAUSE:
            case CTUNE_BOUNCE_EVENT_RESUME: {
                const bool pause = event.type == CTUNE_BOUNCE_EVENT_PAUSE;
                if (log_paused == pause) {
                    error = "bounce pause and resume must alternate, starting with pause";
                    return CTUNE_ERR_INVALID_ARGUMENT;
                }
                log_paused = pause;
                break;
            }
            case CTUNE_BOUNCE_EVENT_ENVIRONMENT:
            case CTUNE_BOUNCE_EVENT_PEER:
                if (log_paused) {
                    error = "bounce cannot submit positions during a pause";
                    return CTUNE_ERR_INVALID_ARGUMENT;
                }
                if (event.type == CTUNE_BOUNCE_EVENT_ENVIRONMENT) ++environment_count;
                else ++peer_count;
                break;
            case CTUNE_BOUNCE_EVENT_MASTER_GAIN:
            case CTUNE_BOUNCE_EVENT_CLEAR_PEER:
                break;
            default:
                error = "unknown bounce event type";
                return CTUNE_ERR_INVALID_ARGUMENT;
        }
        if (environment_count > Scheduler::kInputCapacity || peer_count > Scheduler::kInputCapacity) {
            error = "too many environment or peer positions in one bounce frame";
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        const auto& env = event.env;
        if (event.type == CTUNE_BOUNCE_EVENT_ENVIRONMENT &&
            (!std::isfinite(env.lat_wgs84) || !std::isfinite(env.lng_wgs84) ||
             std::abs(env.lat_wgs84) > 90.0 || std::abs(env.lng_wgs84) > 180.0 ||
             !std::isfinite(env.temperature_c) || !std::isfinite(env.wind_speed_mps) ||
             !std::isfinite(env.speed_mps) || !std::isfinite(env.heading_deg))) {
            error = "invalid environment in bounce";
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        if (event.type == CTUNE_BOUNCE_EVENT_PEER &&
            (!std::isfinite(event.peer_lat_wgs84) || !std::isfinite(event.peer_lng_wgs84) ||
             std::abs(event.peer_lat_wgs84) > 90.0 || std::abs(event.peer_lng_wgs84) > 180.0)) {
            error = "invalid WGS-84 peer position in bounce";
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        if (event.type == CTUNE_BOUNCE_EVENT_MASTER_GAIN &&
            (!std::isfinite(event.master_gain) || event.master_gain < 0.0f)) {
            error = "invalid master gain in bounce";
            return CTUNE_ERR_INVALID_ARGUMENT;
        }
        previous_offset_ms = event.offset_ms;
    }
    if (cancelled(options)) {
        error = "bounce cancelled before it started";
        return CTUNE_ERR_CANCELLED;
    }

    const float previous_gain = scheduler.masterGain();
    int32_t result = scheduler.resetPlayback();
    if (result != CTUNE_OK) {
        error = "cannot reset playback for the bounce";
        return result;
    }
    if (options.master_gain >= 0.0f) {
        scheduler.setMasterGain(options.master_gain);
    }

    std::ofstream file(options.output_wav_path,
                       std::ios::binary | std::ios::trunc);
    if (!file) {
        scheduler.setMasterGain(previous_gain);
        error = std::string("cannot open WAV output: ") +
                options.output_wav_path;
        return CTUNE_ERR_IO;
    }
    const std::vector<uint8_t> header = wavHeader(
        sample_rate, channels, options.bits_per_sample, total_frames);
    file.write(reinterpret_cast<const char*>(header.data()),
               static_cast<std::streamsize>(header.size()));

    const int64_t fade_frames =
        static_cast<int64_t>(options.fade_out_ms) * sample_rate / 1000;
    const int64_t fade_start = total_frames - fade_frames;
    const int64_t progress_interval =
        std::max<int64_t>(sample_rate / 10, 1); /* ~100 ms of audio */

    std::vector<float> block(
        static_cast<size_t>(kBlockFrames) * channels);
    std::vector<uint8_t> encoded;
    int64_t frames_done = 0;
    int64_t next_progress = progress_interval;
    int32_t next_event = 0;
    float peak = 0.0f;
    int32_t clipped = 0;
    result = CTUNE_OK;

    bool paused = false;
    auto apply_event = [&](const ctune_bounce_event_t& event) {
        switch (event.type) {
            case CTUNE_BOUNCE_EVENT_ENVIRONMENT:
                scheduler.updateEnvironment(event.env);
                break;
            case CTUNE_BOUNCE_EVENT_PEER:
                scheduler.updatePeer(event.peer_lat_wgs84,
                                     event.peer_lng_wgs84,
                                     event.peer_timestamp_utc_ms);
                break;
            case CTUNE_BOUNCE_EVENT_MASTER_GAIN:
                scheduler.setMasterGain(event.master_gain);
                break;
            case CTUNE_BOUNCE_EVENT_CLEAR_PEER:
                scheduler.clearPeer();
                break;
            case CTUNE_BOUNCE_EVENT_PAUSE:
                scheduler.pausePlayback();
                paused = true;
                break;
            case CTUNE_BOUNCE_EVENT_RESUME:
                paused = false;
                break;
            default:
                break;
        }
    };

    while (frames_done < total_frames && result == CTUNE_OK) {
        if (cancelled(options)) {
            result = CTUNE_ERR_CANCELLED;
            break;
        }
        /* Apply every event scheduled at or before the next frame,
         * then render up to the following event so environment and
         * peer changes land on their recorded sample offset. */
        while (next_event < options.event_count &&
               options.events[next_event].offset_ms * sample_rate / 1000 <=
                   frames_done) {
            apply_event(options.events[next_event]);
            next_event++;
        }
        int64_t chunk = std::min<int64_t>(kBlockFrames,
                                          total_frames - frames_done);
        if (next_event < options.event_count) {
            const int64_t event_frame =
                options.events[next_event].offset_ms * sample_rate / 1000;
            chunk = std::min(chunk, event_frame - frames_done);
        }
        if (chunk <= 0) continue; /* event exactly at frames_done */
        // Output time includes pauses. Musical time (including scheduled
        // changes, envelopes and reverb) advances only on active frames.
        if (paused) {
            std::fill_n(block.data(), static_cast<size_t>(chunk) * channels, 0.0f);
        } else {
            scheduler.render(block.data(), static_cast<uint32_t>(chunk), /*offline=*/true);
        }
        for (int64_t frame = 0; frame < chunk; ++frame) {
            float fade = 1.0f;
            const int64_t absolute = frames_done + frame;
            if (fade_frames > 0 && absolute >= fade_start) {
                fade = static_cast<float>(total_frames - absolute) /
                       static_cast<float>(fade_frames);
            }
            for (int32_t ch = 0; ch < channels; ++ch) {
                float& sample =
                    block[static_cast<size_t>(frame) * channels + ch];
                sample *= fade;
                peak = std::max(peak, std::fabs(sample));
                if (std::fabs(sample) >= 1.0f) clipped++;
            }
        }
        encodeBlock(block.data(),
                    static_cast<size_t>(chunk) * channels,
                    options.bits_per_sample, encoded);
        if (!file.write(reinterpret_cast<const char*>(encoded.data()),
                        static_cast<std::streamsize>(encoded.size()))) {
            result = CTUNE_ERR_IO;
            break;
        }
        frames_done += chunk;
        if (options.progress != nullptr && frames_done >= next_progress) {
            next_progress = frames_done + progress_interval;
            if (options.progress(options.progress_user_data, frames_done,
                                 total_frames) != 0) {
                result = CTUNE_ERR_CANCELLED;
            }
        }
    }
    /* Events past the final frame were validated but never applied;
     * an event exactly at duration_ms is a no-op by construction. */
    file.close();
    scheduler.setMasterGain(previous_gain);

    if (result != CTUNE_OK || !file) {
        std::remove(options.output_wav_path); /* no partial exports */
        if (result == CTUNE_OK) result = CTUNE_ERR_IO;
        error = result == CTUNE_ERR_CANCELLED
                    ? "bounce cancelled; partial WAV deleted"
                    : std::string("cannot write WAV output: ") +
                          options.output_wav_path;
        return result;
    }
    if (options.progress != nullptr) {
        options.progress(options.progress_user_data, total_frames,
                         total_frames);
    }
    out.frames_written = frames_done;
    out.duration_ms = frames_done * 1000 / sample_rate;
    out.peak_linear = peak;
    out.clipped_samples = clipped;
    return CTUNE_OK;
}

} // namespace ctune
