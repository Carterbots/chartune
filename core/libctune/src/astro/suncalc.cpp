#include "suncalc.h"

#include <cmath>

namespace ctune::astro {
namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr double kRad = kPi / 180.0;
constexpr double kDayMs = 86400000.0;
constexpr double kJ1970 = 2440588.0; /* Julian day of the Unix epoch */
constexpr double kJ2000 = 2451545.0;
constexpr double kObliquity = kRad * 23.4397; /* ecliptic obliquity */
constexpr double kSunriseAltitude = -0.833;   /* refraction + solar disc */

double toJulian(int64_t timestamp_utc_ms) {
    return static_cast<double>(timestamp_utc_ms) / kDayMs - 0.5 + kJ1970;
}
double toDays(int64_t timestamp_utc_ms) {
    return toJulian(timestamp_utc_ms) - kJ2000;
}
int64_t fromJulian(double julian) {
    return static_cast<int64_t>(std::llround((julian + 0.5 - kJ1970) * kDayMs));
}

double solarMeanAnomaly(double days) {
    return kRad * (357.5291 + 0.98560028 * days);
}
double eclipticLongitude(double mean_anomaly) {
    const double center = kRad * (1.9148 * std::sin(mean_anomaly) +
                                  0.02 * std::sin(2.0 * mean_anomaly) +
                                  0.0003 * std::sin(3.0 * mean_anomaly));
    const double perihelion = kRad * 102.9372;
    return mean_anomaly + center + perihelion + kPi;
}
double declination(double ecliptic_longitude) {
    return std::asin(std::sin(ecliptic_longitude) * std::sin(kObliquity));
}
double rightAscension(double ecliptic_longitude) {
    return std::atan2(std::sin(ecliptic_longitude) * std::cos(kObliquity),
                      std::cos(ecliptic_longitude));
}
double siderealTime(double days, double lng_rad) {
    return kRad * (280.16 + 360.9856235 * days) - lng_rad;
}
double hourAngle(double altitude_rad, double lat_rad, double decl_rad) {
    const double cos_h = (std::sin(altitude_rad) -
                          std::sin(lat_rad) * std::sin(decl_rad)) /
                         (std::cos(lat_rad) * std::cos(decl_rad));
    if (cos_h < -1.0 || cos_h > 1.0) return -1.0; /* never crosses */
    return std::acos(cos_h);
}
double normalizeDeg(double deg) {
    deg = std::fmod(deg, 360.0);
    return deg < 0.0 ? deg + 360.0 : deg;
}

} // namespace

SunState computeSunState(double lat_wgs84, double lng_wgs84,
                         int64_t timestamp_utc_ms) {
    const double lat_rad = kRad * lat_wgs84;
    const double lng_rad = kRad * -lng_wgs84; /* SunCalc west-positive */
    const double days = toDays(timestamp_utc_ms);
    const double anomaly = solarMeanAnomaly(days);
    const double longitude = eclipticLongitude(anomaly);
    const double decl = declination(longitude);
    const double ra = rightAscension(longitude);
    // Sidereal time includes all rotations since J2000. Twilight needs
    // the signed angle relative to the current local solar transit.
    const double hour_angle = std::remainder(siderealTime(days, lng_rad) - ra, 2.0 * kPi);

    SunState out;
    const double altitude = std::asin(
        std::sin(lat_rad) * std::sin(decl) +
        std::cos(lat_rad) * std::cos(decl) * std::cos(hour_angle));
    const double azimuth = std::atan2(
        std::sin(hour_angle),
        std::cos(hour_angle) * std::sin(lat_rad) -
            std::tan(decl) * std::cos(lat_rad));
    out.altitude_deg = altitude / kRad;
    /* atan2 form yields azimuth measured from south; rotate to north. */
    out.azimuth_deg = normalizeDeg(azimuth / kRad + 180.0);

    const bool morning = hour_angle < 0.0;
    if (out.altitude_deg > kSunriseAltitude) {
        out.phase = SunPhase::Day;
    } else if (out.altitude_deg > -6.0) {
        out.phase = morning ? SunPhase::Dawn : SunPhase::Dusk;
    } else {
        out.phase = SunPhase::Night;
    }

    /* Sunrise/sunset for the UTC day containing the timestamp, using
     * the standard solar-transit approximation. */
    const double julian_cycle =
        std::round(days - 0.0009 - lng_rad / (2.0 * kPi));
    const double approx_transit =
        0.0009 + lng_rad / (2.0 * kPi) + julian_cycle;
    const double transit_anomaly = solarMeanAnomaly(approx_transit);
    const double transit_longitude = eclipticLongitude(transit_anomaly);
    const double transit_decl = declination(transit_longitude);
    const double solar_noon_julian =
        kJ2000 + approx_transit +
        0.0053 * std::sin(transit_anomaly) -
        0.0069 * std::sin(2.0 * transit_longitude);
    const double h = hourAngle(kRad * kSunriseAltitude, lat_rad, transit_decl);
    if (h >= 0.0) {
        const double set_julian =
            kJ2000 + (0.0009 + (h + lng_rad) / (2.0 * kPi) + julian_cycle) +
            0.0053 * std::sin(transit_anomaly) -
            0.0069 * std::sin(2.0 * transit_longitude);
        const double rise_julian = solar_noon_julian - (set_julian - solar_noon_julian);
        out.sunrise_utc_ms = fromJulian(rise_julian);
        out.sunset_utc_ms = fromJulian(set_julian);
    }
    return out;
}

} // namespace ctune::astro
