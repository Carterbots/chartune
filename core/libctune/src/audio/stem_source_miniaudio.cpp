/* Stem decoding via miniaudio (.ogg Vorbis/Opus and .wav). Stems are
 * decoded fully into memory at scene-load time so the audio thread
 * only ever reads a flat float buffer. */
#include <vector>

#include "miniaudio.h"

#include "../scheduler/stem_source.h"

namespace ctune {
namespace {

class MemoryStemSource : public StemSource {
public:
    MemoryStemSource(std::vector<float> samples, int32_t channels)
        : samples_(std::move(samples)), channels_(channels) {}

    void mixInto(float* dst, uint32_t frames, float gain) override {
        const size_t total_frames = samples_.size() / channels_;
        if (total_frames == 0) return;
        for (uint32_t frame = 0; frame < frames; ++frame) {
            const float* src = &samples_[position_ * channels_];
            for (int32_t ch = 0; ch < channels_; ++ch) {
                dst[frame * channels_ + ch] += src[ch] * gain;
            }
            position_ = (position_ + 1) % total_frames;
        }
    }
    void restart() override { position_ = 0; }

private:
    std::vector<float> samples_;
    int32_t channels_;
    size_t position_ = 0;
};

} // namespace

std::unique_ptr<StemSource> loadStemSource(const std::string& path,
                                           int32_t sample_rate,
                                           int32_t channels) {
    ma_decoder_config config = ma_decoder_config_init(
        ma_format_f32, static_cast<ma_uint32>(channels),
        static_cast<ma_uint32>(sample_rate));
    ma_decoder decoder;
    if (ma_decoder_init_file(path.c_str(), &config, &decoder) != MA_SUCCESS) {
        return nullptr;
    }
    ma_uint64 frame_count = 0;
    if (ma_decoder_get_length_in_pcm_frames(&decoder, &frame_count) !=
            MA_SUCCESS ||
        frame_count == 0) {
        ma_decoder_uninit(&decoder);
        return nullptr;
    }
    std::vector<float> samples(
        static_cast<size_t>(frame_count) * static_cast<size_t>(channels));
    ma_uint64 frames_read = 0;
    const ma_result result = ma_decoder_read_pcm_frames(
        &decoder, samples.data(), frame_count, &frames_read);
    ma_decoder_uninit(&decoder);
    if (result != MA_SUCCESS && result != MA_AT_END) return nullptr;
    samples.resize(static_cast<size_t>(frames_read) *
                   static_cast<size_t>(channels));
    if (samples.empty()) return nullptr;
    return std::make_unique<MemoryStemSource>(std::move(samples), channels);
}

} // namespace ctune
