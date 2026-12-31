#pragma once

#include <QJsonArray>
#include <QJsonObject>
#include <QJsonValue>
#include <QString>

#include "scheduler/route_geometry.h"

namespace score_route {

// Translate Qt JSON into the shared edge representation used by preview and lint.
inline std::vector<ctune::route_geometry::RoutePoint> edgeGeometry(
    ctune::route_geometry::RoutePoint from, ctune::route_geometry::RoutePoint to,
    const QJsonValue& geometry) {
    std::vector<std::pair<double, double>> points;
    if (geometry.isArray()) {
        const auto array = geometry.toArray();
        points.reserve(static_cast<std::size_t>(array.size()));
        for (const QJsonValue& value : array) {
            QJsonValue lat, lng;
            if (value.isArray()) {
                const auto pair = value.toArray();
                if (pair.size() < 2) continue;
                lat = pair.at(0);
                lng = pair.at(1);
            } else if (value.isObject()) {
                const auto point = value.toObject();
                lat = point.value(QStringLiteral("lat"));
                lng = point.value(QStringLiteral("lng"));
            }
            if (lat.isDouble() && lng.isDouble()) {
                points.emplace_back(lat.toDouble(), lng.toDouble());
            }
        }
    }
    return ctune::route_geometry::buildEdgeGeometry(
        from, to, points, geometry.toString().toStdString());
}

} // namespace score_route
