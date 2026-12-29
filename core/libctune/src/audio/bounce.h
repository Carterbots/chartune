#pragma once

#include <cstdint>
#include <string>

#include "ctune_api.h"
#include "../scheduler/scheduler.h"

namespace ctune {

/* Offline bounce (docs/architecture.md §6.2): replay a playback event log through
 * the scheduler faster than real time and stream a WAV file. Runs on
 * the main thread with playback stopped; file I/O and allocation are
 * fine here, unlike the real-time render callback it drives. */
int32_t bounceToWav(Scheduler& scheduler,
                    const ctune_bounce_options_t& options,
                    ctune_bounce_result_t& out, std::string& error);

} // namespace ctune
