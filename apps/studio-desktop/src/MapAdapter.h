#pragma once

#include <QString>
#include <QVector>

/* Unified map interface (SPEC section 2): business code must never
 * call a concrete map SDK class. Implementations: CanvasMapAdapter
 * (built-in vector canvas, default) and, in MapLibre builds, a
 * MapLibre Native adapter behind this same interface.
 *
 * Coordinate contract (SPEC rule 4.1): every coordinate crossing this
 * interface is WGS-84. GCJ-02 conversion, when a mainland-China map
 * provider requires it, happens only inside an adapter through the
 * toDisplayCoordinate/fromDisplayCoordinate hooks below and must
 * never leak back into business code, the server, or libctune. The
 * desktop overseas build performs no conversion. */

struct GeoPoint {
    double lat_wgs84 = 0.0;
    double lng_wgs84 = 0.0;
};

struct MapNode {
    QString id;
    QString name;
    GeoPoint center;
    double radius_m = 25.0;     /* trigger fence (inner circle) */
    double hysteresis_m = 8.0;  /* anti-jitter band (outer circle) */
};

struct MapRoute {
    QString id;
    QVector<GeoPoint> points; /* WGS-84 polyline, walk order */
};

class MapAdapter {
public:
    virtual ~MapAdapter() = default;

    virtual void setCenter(GeoPoint center_wgs84) = 0;
    virtual void addNode(const MapNode& node) = 0;
    virtual void addRoute(const MapRoute& route) = 0;
    virtual void setWalkerPosition(GeoPoint position_wgs84,
                                   double heading_deg) = 0;
    virtual void setPeerPosition(GeoPoint position_wgs84,
                                 double heading_deg) = 0;
    virtual void clearScene() = 0;

    /* Coordinate-conversion hooks. Default: identity (WGS-84 display,
     * overseas providers such as MapLibre + OSM). A mainland-China
     * adapter overrides these to convert WGS-84 <-> GCJ-02 internally
     * for rendering and picking only. */
    virtual GeoPoint toDisplayCoordinate(GeoPoint wgs84) const {
        return wgs84;
    }
    virtual GeoPoint fromDisplayCoordinate(GeoPoint display) const {
        return display;
    }
    /* Whether this adapter's provider expects GCJ-02 display
     * coordinates. Reserved for the China desktop build; the overseas
     * canvas/MapLibre adapters return false. */
    virtual bool usesGcj02Display() const { return false; }
};
