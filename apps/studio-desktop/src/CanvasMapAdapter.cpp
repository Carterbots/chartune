#include "CanvasMapAdapter.h"

#include <QMouseEvent>
#include <QPainter>
#include <QWheelEvent>
#include <QtMath>

namespace {
/* Visual identity (docs/architecture.md §5.1). */
const QColor kAbyss(0x0B, 0x0D, 0x12);
const QColor kContour(0x23, 0x2A, 0x38);
const QColor kAmber(0xF5, 0xB9, 0x71);
const QColor kCyan(0x64, 0xE3, 0xD4);
const QColor kText(0xF2, 0xEF, 0xE9);
constexpr double kMetersPerDegLat = 111320.0;
} // namespace

CanvasMapAdapter::CanvasMapAdapter(QQuickItem* parent)
    : QQuickPaintedItem(parent) {
    setAcceptedMouseButtons(Qt::LeftButton);
    setAcceptHoverEvents(true);
    /* Breathing pulse around the walker, in the spirit of the
     * "respiration and wave damping" motion principle (docs/architecture.md §5.1). */
    pulse_timer_.setInterval(50);
    connect(&pulse_timer_, &QTimer::timeout, this, [this] {
        pulse_phase_ = std::fmod(pulse_phase_ + 0.05, 1.0);
        if (has_walker_ || has_peer_) update();
    });
    pulse_timer_.start();
}

void CanvasMapAdapter::setMetersPerPixel(double value) {
    auto_fit_ = false;
    applyMetersPerPixel(value);
}

void CanvasMapAdapter::applyMetersPerPixel(double value) {
    value = qBound(0.05, value, 200.0);
    if (qFuzzyCompare(meters_per_pixel_, value)) return;
    meters_per_pixel_ = value;
    emit metersPerPixelChanged();
    update();
}

void CanvasMapAdapter::setCenter(GeoPoint center_wgs84) {
    auto_fit_ = false;
    center_ = center_wgs84;
    update();
}

void CanvasMapAdapter::addNode(const MapNode& node) {
    nodes_.push_back(node);
    update();
}

void CanvasMapAdapter::addRoute(const MapRoute& route) {
    if (route.points.isEmpty()) return;
    routes_.push_back(route);
    auto_fit_ = true;
    fitToScene();
    update();
}

void CanvasMapAdapter::setWalkerPosition(GeoPoint position_wgs84,
                                         double heading_deg) {
    walker_ = position_wgs84;
    walker_heading_deg_ = heading_deg;
    has_walker_ = true;
    update();
}

void CanvasMapAdapter::setPeerPosition(GeoPoint position_wgs84,
                                       double heading_deg) {
    peer_ = position_wgs84;
    peer_heading_deg_ = heading_deg;
    has_peer_ = true;
    update();
}

void CanvasMapAdapter::clearScene() {
    nodes_.clear();
    routes_.clear();
    auto_fit_ = false;
    has_walker_ = false;
    has_peer_ = false;
    update();
}

QPointF CanvasMapAdapter::geoToScreen(GeoPoint point) const {
    const GeoPoint display = toDisplayCoordinate(point);
    const double meters_per_deg_lng =
        kMetersPerDegLat * std::cos(qDegreesToRadians(center_.lat_wgs84));
    const double dx_m = (display.lng_wgs84 - center_.lng_wgs84) *
                        meters_per_deg_lng;
    const double dy_m = (display.lat_wgs84 - center_.lat_wgs84) *
                        kMetersPerDegLat;
    return QPointF(width() / 2.0 + dx_m / meters_per_pixel_,
                   height() / 2.0 - dy_m / meters_per_pixel_);
}

GeoPoint CanvasMapAdapter::screenToGeo(QPointF screen) const {
    const double meters_per_deg_lng =
        kMetersPerDegLat * std::cos(qDegreesToRadians(center_.lat_wgs84));
    GeoPoint display;
    display.lng_wgs84 = center_.lng_wgs84 +
                        (screen.x() - width() / 2.0) * meters_per_pixel_ /
                            meters_per_deg_lng;
    display.lat_wgs84 = center_.lat_wgs84 -
                        (screen.y() - height() / 2.0) * meters_per_pixel_ /
                            kMetersPerDegLat;
    return fromDisplayCoordinate(display);
}

void CanvasMapAdapter::fitToScene() {
    if (routes_.isEmpty() || width() <= 0 || height() <= 0) return;
    double min_lat = 90.0, max_lat = -90.0, min_lng = 180.0, max_lng = -180.0;
    for (const MapRoute& route : routes_) {
        for (const GeoPoint& point : route.points) {
            min_lat = qMin(min_lat, point.lat_wgs84);
            max_lat = qMax(max_lat, point.lat_wgs84);
            min_lng = qMin(min_lng, point.lng_wgs84);
            max_lng = qMax(max_lng, point.lng_wgs84);
        }
    }
    center_ = {(min_lat + max_lat) / 2.0, (min_lng + max_lng) / 2.0};
    const double span_y_m = qMax(50.0, (max_lat - min_lat) * kMetersPerDegLat);
    const double span_x_m =
        qMax(50.0, (max_lng - min_lng) * kMetersPerDegLat *
                       std::cos(qDegreesToRadians(center_.lat_wgs84)));
    applyMetersPerPixel(qMax(span_x_m / (width() * 0.8),
                             span_y_m / (height() * 0.8)));
}

void CanvasMapAdapter::drawContours(QPainter* painter) const {
    painter->setPen(QPen(kContour, 1.0));
    /* Concentric contour ellipses around the view center plus a fine
     * graticule, echoing the contour-line map texture (docs/architecture.md §5.1). */
    const QPointF center(width() / 2.0, height() / 2.0);
    const double max_radius = std::hypot(width(), height());
    for (double r = 60.0; r < max_radius; r += 60.0) {
        painter->drawEllipse(center, r, r * 0.72);
    }
    const double step_px = 100.0 / meters_per_pixel_; /* 100 m grid */
    if (step_px > 24.0) {
        for (double x = std::fmod(center.x(), step_px); x < width();
             x += step_px) {
            painter->drawLine(QPointF(x, 0), QPointF(x, height()));
        }
        for (double y = std::fmod(center.y(), step_px); y < height();
             y += step_px) {
            painter->drawLine(QPointF(0, y), QPointF(width(), y));
        }
    }
}

void CanvasMapAdapter::drawRoute(QPainter* painter) const {
    for (const MapRoute& route : routes_) {
        if (route.points.size() < 2) continue;
        QPolygonF polyline;
        for (const GeoPoint& point : route.points) {
            polyline.push_back(geoToScreen(point));
        }
        painter->setBrush(Qt::NoBrush);
        QColor glow = kAmber;
        glow.setAlpha(48);
        painter->setPen(QPen(glow, 9.0, Qt::SolidLine, Qt::RoundCap,
                             Qt::RoundJoin));
        painter->drawPolyline(polyline);
        painter->setPen(QPen(kAmber, 2.5, Qt::SolidLine, Qt::RoundCap,
                             Qt::RoundJoin));
        painter->drawPolyline(polyline);
    }
}

void CanvasMapAdapter::drawNodes(QPainter* painter) const {
    QFont font = painter->font();
    font.setPixelSize(12);
    painter->setFont(font);
    for (const MapNode& node : nodes_) {
        const QPointF center = geoToScreen(node.center);
        const double inner_px = node.radius_m / meters_per_pixel_;
        const double outer_px =
            (node.radius_m + node.hysteresis_m) / meters_per_pixel_;
        /* Hysteresis band: dashed outer ring (leave radius), solid
         * inner fence (enter radius) — docs/architecture.md §4.2 zone editing. */
        QColor band = kCyan;
        band.setAlpha(110);
        painter->setPen(QPen(band, 1.0, Qt::DashLine));
        painter->setBrush(Qt::NoBrush);
        painter->drawEllipse(center, outer_px, outer_px);
        QColor fill = kAmber;
        fill.setAlpha(28);
        painter->setPen(QPen(kAmber, 1.5));
        painter->setBrush(fill);
        painter->drawEllipse(center, inner_px, inner_px);
        painter->setBrush(kAmber);
        painter->setPen(Qt::NoPen);
        painter->drawEllipse(center, 3.5, 3.5);
        painter->setPen(kText);
        painter->drawText(center + QPointF(inner_px + 6.0, 4.0),
                          node.name.isEmpty() ? node.id : node.name);
    }
}

void CanvasMapAdapter::drawWalker(QPainter* painter, GeoPoint position,
                                  double heading_deg,
                                  const QColor& color) const {
    const QPointF center = geoToScreen(position);
    QColor pulse = color;
    pulse.setAlpha(static_cast<int>(140.0 * (1.0 - pulse_phase_)));
    painter->setPen(QPen(pulse, 1.5));
    painter->setBrush(Qt::NoBrush);
    const double pulse_radius = 8.0 + pulse_phase_ * 22.0;
    painter->drawEllipse(center, pulse_radius, pulse_radius);
    /* Heading wedge. */
    const double heading_rad = qDegreesToRadians(heading_deg);
    const QPointF tip(center.x() + std::sin(heading_rad) * 16.0,
                      center.y() - std::cos(heading_rad) * 16.0);
    painter->setPen(QPen(color, 2.0, Qt::SolidLine, Qt::RoundCap));
    painter->drawLine(center, tip);
    painter->setBrush(color);
    painter->setPen(QPen(kAbyss, 1.5));
    painter->drawEllipse(center, 6.0, 6.0);
}

void CanvasMapAdapter::paint(QPainter* painter) {
    painter->setRenderHint(QPainter::Antialiasing, true);
    painter->fillRect(boundingRect(), kAbyss);
    drawContours(painter);
    drawRoute(painter);
    drawNodes(painter);
    if (has_peer_) drawWalker(painter, peer_, peer_heading_deg_, kCyan);
    if (has_walker_) drawWalker(painter, walker_, walker_heading_deg_, kAmber);
    if (routes_.isEmpty()) {
        painter->setPen(kText);
        painter->drawText(boundingRect(), Qt::AlignCenter,
                          QStringLiteral("打开 score.json 开始编排"));
    }
}

void CanvasMapAdapter::geometryChange(const QRectF& new_geometry,
                                      const QRectF& old_geometry) {
    QQuickPaintedItem::geometryChange(new_geometry, old_geometry);
    if (auto_fit_ && new_geometry.size() != old_geometry.size()) {
        fitToScene();
    }
}

void CanvasMapAdapter::mousePressEvent(QMouseEvent* event) {
    dragging_ = true;
    last_drag_pos_ = event->position();
    event->accept();
}

void CanvasMapAdapter::mouseMoveEvent(QMouseEvent* event) {
    if (!dragging_) return;
    const QPointF delta = event->position() - last_drag_pos_;
    last_drag_pos_ = event->position();
    setCenter(screenToGeo(QPointF(width() / 2.0 - delta.x(),
                                  height() / 2.0 - delta.y())));
    event->accept();
}

void CanvasMapAdapter::wheelEvent(QWheelEvent* event) {
    const double factor = event->angleDelta().y() > 0 ? 0.85 : 1.18;
    setMetersPerPixel(meters_per_pixel_ * factor);
    event->accept();
}
