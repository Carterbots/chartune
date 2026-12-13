/* Built when CTUNE_WITH_MINIAUDIO=OFF (e.g. headless CI or offline
 * bounce tooling): no decoder and no device, the host drives
 * ctune_render itself and scenes must reference no stems. */
#include "../scheduler/stem_source.h"
#include "audio_device.h"

namespace ctune {

std::unique_ptr<StemSource> loadStemSource(const std::string& /*path*/,
                                           int32_t /*sample_rate*/,
                                           int32_t /*channels*/) {
    return nullptr;
}

std::unique_ptr<AudioDevice> makeAudioDevice(int32_t /*sample_rate*/,
                                             int32_t /*channels*/) {
    return nullptr;
}

} // namespace ctune
