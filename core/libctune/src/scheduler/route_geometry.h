#pragma once

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <span>
#include <string_view>
#include <utility>
#include <vector>

#include "geo.h"

namespace ctune::route_geometry {

struct RoutePoint {
    double lat;
    double lng;
};

inline bool validPoint(RoutePoint point) {
    return std::isfinite(point.lat) && std::isfinite(point.lng) &&
           std::abs(point.lat) <= 90.0 && std::abs(point.lng) <= 180.0;
}

// Conventional Google E5 encoded polyline. Return no points for malformed
// input so callers can consistently fall back to the edge's endpoint chord.
inline std::vector<RoutePoint> decodePolyline(std::string_view text) {
    std::vector<RoutePoint> points;
    std::size_t offset = 0;
    auto readDelta = [&](std::int64_t& value) {
        std::uint64_t bits = 0;
        for (int shift = 0; shift <= 30 && offset < text.size(); shift += 5) {
            const int c = static_cast<unsigned char>(text[offset++]) - 63;
            if (c < 0 || c > 63) return false;
            bits |= static_cast<std::uint64_t>(c & 31) << shift;
            if (c < 32) {
                const auto magnitude = static_cast<std::int64_t>(bits >> 1);
                value += bits & 1 ? -magnitude - 1 : magnitude;
                return true;
            }
        }
        return false;
    };

    std::int64_t lat = 0;
    std::int64_t lng = 0;
    while (offset < text.size()) {
        if (!readDelta(lat) || !readDelta(lng)) return {};
        const RoutePoint point{lat / 100000.0, lng / 100000.0};
        if (!validPoint(point)) return {};
        points.push_back(point);
    }
    return points;
}

// Normalize a directed edge for both route matching and Studio preview.
// Encoded shapes must already follow from -> to; snap nearby endpoints to
// the nodes rather than adding extra segments between them.
inline std::vector<RoutePoint> buildEdgeGeometry(
    RoutePoint first, RoutePoint last,
    std::span<const std::pair<double, double>> explicit_points,
    std::string_view encoded) {
    if (!validPoint(first) || !validPoint(last)) return {};

    auto distance = [](RoutePoint a, RoutePoint b) {
        return geo::haversineMeters(a.lat, a.lng, b.lat, b.lng);
    };
    if (!encoded.empty()) {
        auto decoded = decodePolyline(encoded);
        if (decoded.size() >= 2) {
            constexpr double kEndpointToleranceM = 25.0;
            if (!(distance(first, decoded.front()) <= kEndpointToleranceM &&
                  distance(last, decoded.back()) <= kEndpointToleranceM)) {
                return {first, last};
            }
            decoded.front() = first;
            decoded.back() = last;
            return decoded;
        }
    }

    // Array points may be interior-only. Ignore invalid and near-duplicate
    // points, and always use the nodes as the start and end of the edge.
    std::vector<RoutePoint> points;
    points.reserve(explicit_points.size() + 2);
    points.push_back(first);
    for (const auto& [lat, lng] : explicit_points) {
        const RoutePoint point{lat, lng};
        if (validPoint(point) && distance(points.back(), point) > 0.01)
            points.push_back(point);
    }
    points.push_back(last);
    return points;
}

} // namespace ctune::route_geometry
