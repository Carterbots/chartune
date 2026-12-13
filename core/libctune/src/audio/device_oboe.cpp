/* Oboe playback device (Android). miniaudio is still linked for stem
 * decoding; only the output stream goes through Oboe/AAudio. */
#include <oboe/Oboe.h>

#include "../scheduler/scheduler.h"
#include "audio_device.h"

namespace ctune {
namespace {

class OboeDevice : public AudioDevice, public oboe::AudioStreamDataCallback {
public:
    OboeDevice(int32_t sample_rate, int32_t channels)
        : sample_rate_(sample_rate), channels_(channels) {}
    ~OboeDevice() override { stop(); }

    bool start(Scheduler& scheduler) override {
        if (stream_) return true;
        scheduler_ = &scheduler;
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(channels_)
            ->setSampleRate(sample_rate_)
            ->setDataCallback(this);
        if (builder.openStream(stream_) != oboe::Result::OK) {
            stream_.reset();
            return false;
        }
        if (stream_->requestStart() != oboe::Result::OK) {
            stop();
            return false;
        }
        return true;
    }

    void stop() override {
        if (stream_) {
            stream_->requestStop();
            stream_->close();
            stream_.reset();
        }
        scheduler_ = nullptr;
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* /*stream*/,
                                          void* audio_data,
                                          int32_t num_frames) override {
        if (scheduler_) {
            scheduler_->render(static_cast<float*>(audio_data),
                               static_cast<uint32_t>(num_frames));
        }
        return oboe::DataCallbackResult::Continue;
    }

private:
    int32_t sample_rate_;
    int32_t channels_;
    std::shared_ptr<oboe::AudioStream> stream_;
    Scheduler* scheduler_ = nullptr;
};

} // namespace

std::unique_ptr<AudioDevice> makeAudioDevice(int32_t sample_rate,
                                             int32_t channels) {
    return std::make_unique<OboeDevice>(sample_rate, channels);
}

} // namespace ctune
