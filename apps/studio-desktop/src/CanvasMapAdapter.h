#pragma once

#include <QPointF>
#include <QQuickPaintedItem>
#include <QTimer>

#include "MapAdapter.h"

/* Built-in vector map canvas: deep-abyss background, fine contour
 * grid, glowing amber route, node fences with hysteresis outer ring,
 * amber walker and cyan companion. Used whenever MapLibre Native is not linked
 * (CTUNE_STUDIO_WITH_MAPLIBRE=OFF), so Studio always builds. All
 * coordinates are WGS-84; display conversion hooks stay identity. */
class CanvasMapAdapter : public QQuickPaintedItem, public MapAdapter {
    Q_OBJECT
    Q_PROPERTY(double metersPerPixel READ metersPerPixel WRITE
                   setMetersPerPixel NOTIFY metersPerPixelChanged)

public:
    explicit CanvasMapAdapter(QQuickItem* parent = nullptr);

    void paint(QPainter* painter) override;

    /* MapAdapter */
    void setCenter(GeoPoint center_wgs84) override;
    void addNode(const MapNode& node) override;
    void addRoute(const MapRoute& route) override;
    void setWalkerPosition(GeoPoint position_wgs84,
                           double heading_deg) override;
    void setPeerPosition(GeoPoint position_wgs84,
                         double heading_deg) override;
    void clearScene() override;

    double metersPerPixel() const { return meters_per_pixel_; }
    void setMetersPerPixel(double value);

signals:
    void metersPerPixelChanged();

protected:
    void geometryChange(const QRectF& new_geometry,
                        const QRectF& old_geometry) override;
    void mousePressEvent(QMouseEvent* event) override;
    void mouseMoveEvent(QMouseEvent* event) override;
    void wheelEvent(QWheelEvent* event) override;

private:
    QPointF geoToScreen(GeoPoint point) const;
    GeoPoint screenToGeo(QPointF screen) const;
    void fitToScene();
    void applyMetersPerPixel(double value);
    void drawContours(QPainter* painter) const;
    void drawRoute(QPainter* painter) const;
    void drawNodes(QPainter* painter) const;
    void drawWalker(QPainter* painter, GeoPoint position, double heading_deg,
                    const QColor& color) const;

    GeoPoint center_{30.2431, 120.1412};
    double meters_per_pixel_ = 2.0;
    bool auto_fit_ = false;
    QVector<MapNode> nodes_;
    QVector<MapRoute> routes_;
    bool has_walker_ = false;
    GeoPoint walker_{};
    double walker_heading_deg_ = 0.0;
    bool has_peer_ = false;
    GeoPoint peer_{};
    double peer_heading_deg_ = 0.0;
    double pulse_phase_ = 0.0;
    QTimer pulse_timer_;
    QPointF last_drag_pos_;
    bool dragging_ = false;
};
