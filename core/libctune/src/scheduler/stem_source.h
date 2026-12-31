#pragma once

#include <cstdint>
#include <memory>
#include <string>

namespace ctune {

/* Immutable decoded PCM shared by segment, tail and bridge playheads.
 * Decoding is done during load; mixing never allocates or does I/O. */
class StemSource {
public:
    virtual ~StemSource() = default;
    virtual uint64_t frameCount() const = 0;
    /* Add samples into dst, advancing the caller's playhead. At end_frame
     * wrap to loop_start only if loop_start < end_frame, otherwise stop. */
    virtual void mixInto(float* dst, uint32_t frames, float gain,
                         uint64_t& position, uint64_t end_frame,
                         uint64_t loop_start, float gain_step = 0.0f) const = 0;
};

/* Implemented by the audio layer (miniaudio decoder for .ogg/.wav).
 * Returns nullptr when the file cannot be decoded or the library was
 * built without a decoder backend. */
std::unique_ptr<StemSource> loadStemSource(const std::string& path,
                                           int32_t sample_rate,
                                           int32_t channels);

} // namespace ctune
