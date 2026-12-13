#pragma once

#include <cmath>

namespace ctune::geo {

/* All coordinates WGS-84, distances in meters. */

inline double haversineMeters(double lat1, double lng1, double lat2,
                              double lng2) {
    constexpr double kEarthRadiusM = 6371008.8;
    constexpr double kRad = 3.14159265358979323846 / 180.0;
    const double d_lat = (lat2 - lat1) * kRad;
    const double d_lng = (lng2 - lng1) * kRad;
    const double a = std::sin(d_lat / 2.0) * std::sin(d_lat / 2.0) +
                     std::cos(lat1 * kRad) * std::cos(lat2 * kRad) *
                         std::sin(d_lng / 2.0) * std::sin(d_lng / 2.0);
    return 2.0 * kEarthRadiusM * std::asin(std::sqrt(a));
}

/* Initial bearing from point 1 to point 2, degrees clockwise from north. */
inline double bearingDeg(double lat1, double lng1, double lat2, double lng2) {
    constexpr double kRad = 3.14159265358979323846 / 180.0;
    const double d_lng = (lng2 - lng1) * kRad;
    const double y = std::sin(d_lng) * std::cos(lat2 * kRad);
    const double x = std::cos(lat1 * kRad) * std::sin(lat2 * kRad) -
                     std::sin(lat1 * kRad) * std::cos(lat2 * kRad) *
                         std::cos(d_lng);
    double deg = std::atan2(y, x) / kRad;
    return deg < 0.0 ? deg + 360.0 : deg;
}

} // namespace ctune::geo
