#pragma once

#include <cstdint>
#include <memory>
#include <string>

namespace ctune {

/* A decoded audio stem held in memory. Decoding happens at scene-load
 * time on the main thread; read() runs on the audio thread and must
 * not allocate, lock or perform I/O. Stems loop seamlessly: the score
 * guarantees integer-bar loop bodies. */
class StemSource {
public:
    virtual ~StemSource() = default;
    /* Add frames * channels interleaved samples into dst (not assign),
     * scaled by gain. Advances the playhead, wrapping at the loop end. */
    virtual void mixInto(float* dst, uint32_t frames, float gain) = 0;
    virtual void restart() = 0;
};

/* Implemented by the audio layer (miniaudio decoder for .ogg/.wav).
 * Returns nullptr when the file cannot be decoded or the library was
 * built without a decoder backend. */
std::unique_ptr<StemSource> loadStemSource(const std::string& path,
                                           int32_t sample_rate,
                                           int32_t channels);

} // namespace ctune
