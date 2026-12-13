/* miniaudio playback device (desktop + iOS). This translation unit
 * also carries the miniaudio implementation for the whole library. */
#define MINIAUDIO_IMPLEMENTATION
#include "miniaudio.h"

#include "../scheduler/scheduler.h"
#include "audio_device.h"

namespace ctune {
namespace {

class MiniaudioDevice : public AudioDevice {
public:
    MiniaudioDevice(int32_t sample_rate, int32_t channels)
        : sample_rate_(sample_rate), channels_(channels) {}
    ~MiniaudioDevice() override { stop(); }

    bool start(Scheduler& scheduler) override {
        if (running_) return true;
        scheduler_ = &scheduler;
        ma_device_config config = ma_device_config_init(ma_device_type_playback);
        config.playback.format = ma_format_f32;
        config.playback.channels = static_cast<ma_uint32>(channels_);
        config.sampleRate = static_cast<ma_uint32>(sample_rate_);
        config.dataCallback = &MiniaudioDevice::dataCallback;
        config.pUserData = this;
        if (ma_device_init(nullptr, &config, &device_) != MA_SUCCESS) {
            return false;
        }
        if (ma_device_start(&device_) != MA_SUCCESS) {
            ma_device_uninit(&device_);
            return false;
        }
        running_ = true;
        return true;
    }

    void stop() override {
        if (!running_) return;
        ma_device_stop(&device_);
        ma_device_uninit(&device_);
        running_ = false;
        scheduler_ = nullptr;
    }

private:
    static void dataCallback(ma_device* device, void* output,
                             const void* /*input*/, ma_uint32 frame_count) {
        auto* self = static_cast<MiniaudioDevice*>(device->pUserData);
        if (self && self->scheduler_) {
            self->scheduler_->render(static_cast<float*>(output), frame_count);
        }
    }

    int32_t sample_rate_;
    int32_t channels_;
    ma_device device_{};
    Scheduler* scheduler_ = nullptr;
    bool running_ = false;
};

} // namespace

std::unique_ptr<AudioDevice> makeAudioDevice(int32_t sample_rate,
                                             int32_t channels) {
    return std::make_unique<MiniaudioDevice>(sample_rate, channels);
}

} // namespace ctune
