#include "DemoStems.h"

#include <QByteArray>
#include <QDir>
#include <QSaveFile>
#include <QtEndian>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <initializer_list>
#include <numbers>
#include <vector>

namespace {

constexpr int kSampleRate = 24000;
constexpr int kSamplesPerBeat = kSampleRate * 60 / 120;
constexpr int kSamplesPerEighth = kSamplesPerBeat / 2;
constexpr int kEighthsPerBar = 8; // 4/4
constexpr int kLoopSamples = 4 * kEighthsPerBar * kSamplesPerEighth;
constexpr int kOutroSamples = 2 * kEighthsPerBar * kSamplesPerEighth;
constexpr int kTableSize = 1024;
constexpr int kSampleBytes = 2; // mono PCM16

using Mix = std::vector<float>;
using Wave = std::array<float, kTableSize + 1>;

struct Envelope {
    int attack_ms;
    int release_ms;
    float drop;
};

struct Note {
    int eighth;
    int midi;
    int length_ms;
    float level;
};

Wave makeWave(float second, float third) {
    Wave wave{};
    for (int i = 0; i < kTableSize; ++i) {
        const double phase = 2.0 * std::numbers::pi * i / kTableSize;
        wave[i] = static_cast<float>((std::sin(phase) + second * std::sin(2 * phase)
                                      + third * std::sin(3 * phase))
                                     / (1.0 + second + third));
    }
    wave.back() = wave.front(); // interpolation across the wrap
    return wave;
}

float smooth(float x) {
    return x * x * (3.0f - 2.0f * x);
}

void addNote(Mix& mix, const Wave& wave, Envelope env, const Note& note) {
    const int start = note.eighth * kSamplesPerEighth;
    const int count = std::min(note.length_ms * kSampleRate / 1000,
                               static_cast<int>(mix.size()) - start);
    if (count < 2) return;

    const float attack = 1.0f / (env.attack_ms * kSampleRate / 1000);
    const float release = 1.0f / (env.release_ms * kSampleRate / 1000);
    const float drop = env.drop / (count - 1);
    const double hz = 440.0 * std::exp2((note.midi - 69) / 12.0);
    const double step = hz * kTableSize / kSampleRate;
    double phase = 0.0;
    for (int i = 0; i < count; ++i) {
        const int index = static_cast<int>(phase);
        const float frac = static_cast<float>(phase - index);
        const float signal = wave[index] + frac * (wave[index + 1] - wave[index]);
        const float edge_in = smooth(std::min(1.0f, i * attack));
        const float edge_out = smooth(std::min(1.0f, (count - 1 - i) * release));
        mix[start + i] += note.level * signal * edge_in * edge_out * (1.0f - i * drop);
        phase += step;
        if (phase >= kTableSize) phase -= kTableSize;
    }
}

Mix walk(const Wave& soft, const Wave& pluck) {
    struct Bar {
        int bass;
        int fifth;
        std::array<int, 4> voicing;
    };
    constexpr std::array bars{
        Bar{38, 45, {54, 57, 61, 64}},
        Bar{35, 42, {54, 57, 62, 64}},
        Bar{43, 50, {55, 59, 62, 66}},
        Bar{33, 40, {52, 59, 61, 66}},
    };
    constexpr std::array motif{
        Note{ 0, 69, 370, 0.140f}, Note{ 2, 73, 185, 0.095f},
        Note{ 3, 76, 550, 0.125f}, Note{ 6, 73, 310, 0.110f},
        Note{ 9, 71, 430, 0.130f}, Note{11, 66, 420, 0.105f},
        Note{14, 69, 190, 0.115f}, Note{15, 64, 230, 0.090f},
        Note{16, 67, 550, 0.130f}, Note{19, 71, 365, 0.110f},
        Note{21, 74, 210, 0.125f}, Note{22, 78, 410, 0.110f},
        Note{24, 76, 355, 0.125f}, Note{26, 71, 320, 0.100f},
        Note{28, 73, 530, 0.115f}, Note{31, 64, 248, 0.080f},
    };
    Mix mix(kLoopSamples);
    for (int i = 0; i < static_cast<int>(bars.size()); ++i) {
        const int start = i * kEighthsPerBar;
        const auto& bar = bars[i];
        for (const int midi : bar.voicing) {
            addNote(mix, soft, {65, 285, 0.25f}, {start, midi, 1998, 0.038f});
        }
        addNote(mix, soft, {12, 105, 0.50f}, {start, bar.bass, 470, 0.170f});
        addNote(mix, soft, {10,  95, 0.55f}, {start + 3, bar.fifth, 290, 0.115f});
        addNote(mix, soft, {10, 115, 0.60f}, {start + 6, bar.bass + 12, 370, 0.125f});
    }
    for (const auto& note : motif) addNote(mix, pluck, {8, 110, 0.80f}, note);
    return mix;
}

Mix texture(const Wave& glass) {
    // Sparse swells offset from the lead; their own pitches and rhythm.
    constexpr std::array swells{
        Note{ 0, 81, 1020, 0.063f}, Note{ 3, 88, 710, 0.050f},
        Note{ 5, 85,  748, 0.060f}, Note{ 8, 83, 930, 0.063f},
        Note{10, 78,  940, 0.048f}, Note{13, 88, 748, 0.052f},
        Note{16, 86,  950, 0.059f}, Note{18, 83, 950, 0.057f},
        Note{21, 90,  748, 0.050f}, Note{24, 81, 975, 0.062f},
        Note{27, 83,  810, 0.054f}, Note{29, 88, 748, 0.052f},
    };
    Mix mix(kLoopSamples);
    for (const auto& note : swells) addNote(mix, glass, {190, 440, 0.38f}, note);
    return mix;
}

Mix outro(const Wave& soft, const Wave& pluck) {
    Mix mix(kOutroSamples);
    for (const int midi : {43, 50, 59, 62, 66}) {
        addNote(mix, soft, {55, 610, 0.48f}, {0, midi, 2040, 0.048f});
    }
    for (const int midi : {38, 45, 50, 54, 57, 64}) {
        addNote(mix, soft, {48, 1500, 0.72f}, {8, midi, 2000, 0.052f});
    }
    addNote(mix, pluck, {12, 350, 0.72f}, {2, 74, 620, 0.104f});
    addNote(mix, pluck, {12, 465, 0.76f}, {5, 71, 740, 0.092f});
    addNote(mix, pluck, {16, 950, 0.82f}, {8, 69, 1700, 0.096f});
    addNote(mix, pluck, {20, 1180, 0.86f}, {10, 62, 1500, 0.070f});
    return mix;
}

void appendU16(QByteArray& out, quint16 value) {
    char bytes[2];
    qToLittleEndian(value, bytes);
    out.append(bytes, sizeof(bytes));
}

void appendU32(QByteArray& out, quint32 value) {
    char bytes[4];
    qToLittleEndian(value, bytes);
    out.append(bytes, sizeof(bytes));
}

bool writeBytes(QSaveFile& file, const char* data, qint64 size, QString& error) {
    const qint64 written = file.write(data, size);
    if (written == size) return true;
    error = QStringLiteral("写入 WAV 失败：%1（%2；写入 %3 / %4 字节）")
                .arg(file.fileName(), file.errorString()).arg(written).arg(size);
    file.cancelWriting();
    return false;
}

bool writeWav(const QString& path, const Mix& mix, float peak_limit, QString& error) {
    const auto data_bytes = static_cast<quint32>(mix.size() * kSampleBytes);
    QByteArray header;
    header.reserve(44);
    header.append("RIFF", 4);
    appendU32(header, 36 + data_bytes);
    header.append("WAVEfmt ", 8);
    appendU32(header, 16); // PCM fmt chunk size
    appendU16(header, 1);  // integer PCM
    appendU16(header, 1);  // mono
    appendU32(header, kSampleRate);
    appendU32(header, kSampleRate * kSampleBytes);
    appendU16(header, kSampleBytes); // block alignment
    appendU16(header, 16);
    header.append("data", 4);
    appendU32(header, data_bytes);

    QSaveFile file(path);
    file.setDirectWriteFallback(false);
    if (!file.open(QIODevice::WriteOnly)) {
        error = QStringLiteral("无法打开 WAV 文件：%1（%2）").arg(path, file.errorString());
        return false;
    }
    if (!writeBytes(file, header.constData(), header.size(), error)) return false;

    // Only attenuate. The per-stem ceilings sum to less than full scale.
    float peak = 0.0f;
    for (const float sample : mix) peak = std::max(peak, std::abs(sample));
    const float scale = 32767.0f * (peak > peak_limit ? peak_limit / peak : 1.0f);
    constexpr std::size_t kBlockSamples = 2048;
    std::array<char, kBlockSamples * kSampleBytes> block;
    for (std::size_t offset = 0; offset < mix.size(); offset += kBlockSamples) {
        const std::size_t count = std::min(kBlockSamples, mix.size() - offset);
        for (std::size_t i = 0; i < count; ++i) {
            const auto sample = static_cast<qint16>(std::lround(mix[offset + i] * scale));
            qToLittleEndian(static_cast<quint16>(sample), block.data() + i * kSampleBytes);
        }
        if (!writeBytes(file, block.data(), static_cast<qint64>(count * kSampleBytes), error)) {
            return false;
        }
    }
    if (!file.commit()) {
        error = QStringLiteral("提交 WAV 文件失败：%1（%2）").arg(path, file.errorString());
        return false;
    }
    return true;
}

} // namespace

namespace demo_stems {

bool write(const QString& audio_dir, QString& error) {
    error.clear();
    if (audio_dir.isEmpty()) {
        error = QStringLiteral("音频暂存目录不能为空");
        return false;
    }
    const QDir dir(audio_dir);
    const auto soft = makeWave(0.10f, 0.05f);
    const auto pluck = makeWave(0.33f, 0.16f);
    if (!writeWav(dir.filePath(QStringLiteral("walk.wav")), walk(soft, pluck), 0.44f, error)) {
        return false;
    }
    const auto glass = makeWave(0.06f, 0.31f);
    if (!writeWav(dir.filePath(QStringLiteral("texture.wav")), texture(glass), 0.17f, error)) {
        return false;
    }
    return writeWav(dir.filePath(QStringLiteral("outro.wav")), outro(soft, pluck), 0.36f, error);
}

} // namespace demo_stems
