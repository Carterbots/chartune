#pragma once

#include <cstdint>
#include <memory>

namespace ctune {

class Scheduler;

/* Platform playback device. The device callback forwards straight to
 * Scheduler::render and must stay allocation/lock/IO free. */
class AudioDevice {
public:
    virtual ~AudioDevice() = default;
    virtual bool start(Scheduler& scheduler) = 0;
    virtual void stop() = 0;
};

/* miniaudio on desktop/iOS, Oboe on Android, nullptr when built
 * without a device backend (host drives ctune_render itself). */
std::unique_ptr<AudioDevice> makeAudioDevice(int32_t sample_rate,
                                             int32_t channels);

} // namespace ctune
