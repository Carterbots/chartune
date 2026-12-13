#pragma once

#include <cstdint>

namespace ctune::astro {

enum class SunPhase : int32_t { Night = 0, Dawn = 1, Day = 2, Dusk = 3 };

struct SunState {
    double altitude_deg = 0.0;
    double azimuth_deg = 0.0; /* 0 = north, clockwise */
    SunPhase phase = SunPhase::Night;
    int64_t sunrise_utc_ms = 0;
    int64_t sunset_utc_ms = 0;
};

/* Local SunCalc: pure <cmath>, no network. Coordinates are WGS-84,
 * timestamp is UTC Unix milliseconds. */
SunState computeSunState(double lat_wgs84, double lng_wgs84,
                         int64_t timestamp_utc_ms);

} // namespace ctune::astro
