#pragma once

#include <QString>

namespace demo_stems {

/* Render walk.wav, texture.wav and outro.wav into an existing staging
 * directory. Each file is committed separately. On failure, discard the
 * staging directory, including any stems already written. */
bool write(const QString& audio_dir, QString& error);

} // namespace demo_stems
