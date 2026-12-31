#include "astro/suncalc.h"
#include "scheduler/geo.h"
#include "test_harness.h"

using ctune::astro::computeSunState;
using ctune::astro::SunPhase;

void run_suncalc_tests() {
    /* Hangzhou West Lake, 2026-06-21 12:00 CST = 04:00 UTC: near solar
     * noon on the solstice, the sun must be high and phase Day. */
    const int64_t solstice_noon_utc_ms = 1782014400000LL;
    const auto noon = computeSunState(30.2431, 120.1412, solstice_noon_utc_ms);
    CHECK(noon.phase == SunPhase::Day);
    CHECK(noon.altitude_deg > 70.0);
    CHECK(noon.sunrise_utc_ms > 0);
    CHECK(noon.sunset_utc_ms > noon.sunrise_utc_ms);
    const auto dusk = computeSunState(30.2431, 120.1412, noon.sunset_utc_ms + 15 * 60 * 1000LL);
    CHECK(dusk.phase == SunPhase::Dusk);
    const auto dawn = computeSunState(30.2431, 120.1412, noon.sunrise_utc_ms - 15 * 60 * 1000LL);
    CHECK(dawn.phase == SunPhase::Dawn);

    /* Same place, 2026-06-21 00:00 CST = 2026-06-20 16:00 UTC: night. */
    const int64_t midnight_utc_ms = 1781971200000LL;
    const auto night = computeSunState(30.2431, 120.1412, midnight_utc_ms);
    CHECK(night.phase == SunPhase::Night);
    CHECK(night.altitude_deg < -6.0);

    /* Haversine: West Lake west gate to pavilion is roughly 800 m. */
    const double d = ctune::geo::haversineMeters(30.2431, 120.1412, 30.2460,
                                                 120.1490);
    CHECK(d > 700.0 && d < 900.0);
    CHECK_NEAR(ctune::geo::haversineMeters(30.0, 120.0, 30.0, 120.0), 0.0,
               0.001);
}
