#pragma once

#include <QByteArray>
#include <QJsonObject>
#include <QObject>
#include <QTimer>
#include <QUrl>
#include <QVariantList>
#include <QVariantMap>
#include <QVector>

#include "MapAdapter.h"
#include "ctune_api.h"

/* Studio business logic exposed to QML as the `studio` context
 * property. Owns the libctune engine (pure C API), parses score.json
 * for the editor lists, drives the virtual-walker simulator along
 * the route (plus a peer walker walking it in reverse, for duet
 * scores), and polls playback/sun state for the inspector panels.
 * All coordinates are WGS-84; the map is reached only through the
 * MapAdapter interface. */
class StudioController : public QObject {
    Q_OBJECT
    Q_PROPERTY(QString scoreTitle READ scoreTitle NOTIFY scoreChanged)
    Q_PROPERTY(QString scorePath READ scorePath NOTIFY scoreChanged)
    Q_PROPERTY(double bpm READ bpm NOTIFY scoreChanged)
    Q_PROPERTY(double totalDistanceM READ totalDistanceM NOTIFY scoreChanged)
    Q_PROPERTY(bool scoreOpen READ scoreOpen NOTIFY scoreChanged)
    Q_PROPERTY(bool playbackReady READ playbackReady NOTIFY scoreChanged)
    Q_PROPERTY(QVariantList nodes READ nodes NOTIFY scoreChanged)
    Q_PROPERTY(QVariantList segments READ segments NOTIFY segmentsChanged)
    Q_PROPERTY(QVariantList triggers READ triggers NOTIFY scoreChanged)
    Q_PROPERTY(double referenceSpeedKmh READ referenceSpeedKmh WRITE
                   setReferenceSpeedKmh NOTIFY segmentsChanged)
    Q_PROPERTY(bool simulating READ simulating NOTIFY simulationChanged)
    Q_PROPERTY(bool playing READ playing NOTIFY simulationChanged)
    Q_PROPERTY(double walkerSpeedKmh READ walkerSpeedKmh WRITE
                   setWalkerSpeedKmh NOTIFY simulationChanged)
    Q_PROPERTY(double walkerDistanceM READ walkerDistanceM NOTIFY
                   simulationChanged)
    Q_PROPERTY(double routeLengthM READ routeLengthM NOTIFY scoreChanged)
    Q_PROPERTY(QVariantList routeChoices READ routeChoices NOTIFY scoreChanged)
    Q_PROPERTY(int routeChoiceIndex READ routeChoiceIndex NOTIFY scoreChanged)
    Q_PROPERTY(int weatherCode READ weatherCode WRITE setWeatherCode NOTIFY
                   simulationChanged)
    Q_PROPERTY(double simulatedHourUtc READ simulatedHourUtc WRITE
                   setSimulatedHourUtc NOTIFY simulationChanged)
    Q_PROPERTY(QString engineStatus READ engineStatus NOTIFY statusChanged)
    Q_PROPERTY(QString currentSegment READ currentSegment NOTIFY
                   playbackChanged)
    Q_PROPERTY(QString nearestNode READ nearestNode NOTIFY playbackChanged)
    Q_PROPERTY(double distanceToNearestM READ distanceToNearestM NOTIFY
                   playbackChanged)
    Q_PROPERTY(double peerDistanceM READ peerDistanceM NOTIFY playbackChanged)
    Q_PROPERTY(qint64 barIndex READ barIndex NOTIFY playbackChanged)
    Q_PROPERTY(int beatInBar READ beatInBar NOTIFY playbackChanged)
    Q_PROPERTY(double reverbWet READ reverbWet NOTIFY playbackChanged)
    Q_PROPERTY(double sunAltitudeDeg READ sunAltitudeDeg NOTIFY
                   playbackChanged)
    Q_PROPERTY(double sunAzimuthDeg READ sunAzimuthDeg NOTIFY playbackChanged)
    Q_PROPERTY(QString sunPhase READ sunPhase NOTIFY playbackChanged)
    Q_PROPERTY(QVariantList lintIssues READ lintIssues NOTIFY lintChanged)
    Q_PROPERTY(int lintErrorCount READ lintErrorCount NOTIFY lintChanged)
    Q_PROPERTY(int lintWarningCount READ lintWarningCount NOTIFY lintChanged)
    Q_PROPERTY(QString lastExportPath READ lastExportPath NOTIFY
                   exportChanged)

public:
    explicit StudioController(QObject* parent = nullptr);
    ~StudioController() override;

    QString scoreTitle() const { return score_title_; }
    QString scorePath() const { return score_path_; }
    double bpm() const { return bpm_; }
    double totalDistanceM() const { return total_distance_m_; }
    bool scoreOpen() const { return !score_path_.isEmpty(); }
    bool playbackReady() const { return playback_ready_; }
    QVariantList nodes() const { return nodes_; }
    QVariantList segments() const { return segments_; }
    QVariantList triggers() const { return triggers_; }
    double referenceSpeedKmh() const { return reference_speed_kmh_; }
    void setReferenceSpeedKmh(double kmh);
    bool simulating() const { return simulating_; }
    bool playing() const { return playing_; }
    double walkerSpeedKmh() const { return walker_speed_kmh_; }
    void setWalkerSpeedKmh(double kmh);
    double walkerDistanceM() const { return walker_distance_m_; }
    double routeLengthM() const { return route_length_m_; }
    QVariantList routeChoices() const { return route_choices_; }
    int routeChoiceIndex() const { return route_choice_index_; }
    Q_INVOKABLE void selectRouteChoice(int index);
    int weatherCode() const { return weather_code_; }
    void setWeatherCode(int code);
    double simulatedHourUtc() const { return simulated_hour_utc_; }
    void setSimulatedHourUtc(double hour);
    QString engineStatus() const { return engine_status_; }
    QString currentSegment() const { return current_segment_; }
    QString nearestNode() const { return nearest_node_; }
    double distanceToNearestM() const { return distance_to_nearest_m_; }
    double peerDistanceM() const { return peer_distance_m_; }
    qint64 barIndex() const { return bar_index_; }
    int beatInBar() const { return beat_in_bar_; }
    double reverbWet() const { return reverb_wet_; }
    double sunAltitudeDeg() const { return sun_altitude_deg_; }
    double sunAzimuthDeg() const { return sun_azimuth_deg_; }
    QString sunPhase() const { return sun_phase_; }
    QVariantList lintIssues() const { return lint_issues_; }
    int lintErrorCount() const { return lint_error_count_; }
    int lintWarningCount() const { return lint_warning_count_; }
    QString lastExportPath() const { return last_export_path_; }

    /* QML hands over the map item; it must implement MapAdapter. */
    Q_INVOKABLE void attachMap(QObject* map_item);
    Q_INVOKABLE bool openScore(const QUrl& file_url);
    Q_INVOKABLE bool createDemoProject(const QUrl& folder_url);
    Q_INVOKABLE QVariantMap scoreEditorSections(bool new_score) const;
    /* Empty result means the file was saved and is now the active score. */
    Q_INVOKABLE QString saveScoreSections(const QVariantMap& sections,
                                          bool new_score, const QUrl& file_url);
    Q_INVOKABLE void startSimulation();
    Q_INVOKABLE void pauseSimulation();
    Q_INVOKABLE void resetWalker();
    Q_INVOKABLE void togglePlayback();
    Q_INVOKABLE void setMasterGain(double gain_linear);
    /* Automatic health check (docs/architecture.md §4.2): runs on openScore and on
     * demand; returns true when there are no errors. */
    Q_INVOKABLE bool runLint();
    /* Lint-gated .ctune package export; see PackageExporter. */
    Q_INVOKABLE bool exportPackage(const QUrl& file_url);

signals:
    void scoreChanged();
    void segmentsChanged();
    void simulationChanged();
    void statusChanged();
    void playbackChanged();
    void lintChanged();
    void exportChanged();

private:
    struct RouteSpan {
        uint32_t edge_index = 0;
        uint32_t span_index = 0;
    };
    struct RouteSample {
        GeoPoint point;
        double cumulative_m = 0.0;
        RouteSpan incoming;
    };
    struct RoutePosition {
        GeoPoint point;
        double heading_deg;
        RouteSpan span;
    };

    void setStatus(const QString& status);
    bool refreshLint();
    void applyLintReport(const struct LintReport& report);
    void rebuildSegmentEstimates();
    void buildRoute(const QVector<MapNode>& nodes,
                    const QJsonObject& route_graph);
    void setRoutePath(int index);
    RoutePosition positionAtDistance(double distance_m) const;
    qint64 simulatedTimestampUtcMs() const;
    void pushEnvironment(bool seed_playback = false);
    void queueEnvironment(const RoutePosition& walker, GeoPoint peer);
    void onSimulationTick();
    void onPollTick();
    void activateScore(const QString& path, const QJsonObject& root,
                       const QByteArray& bytes);
    QString loadPlaybackScene(const QByteArray& score);

    ctune_engine_t* engine_ = nullptr;
    MapAdapter* map_ = nullptr;

    QString score_title_;
    QString score_path_;
    QJsonObject score_document_;
    QByteArray score_file_bytes_;
    QString loaded_initial_segment_;
    double bpm_ = 120.0;
    double beats_per_bar_ = 4.0;
    double total_distance_m_ = 0.0;
    bool playback_ready_ = false;
    QVariantList nodes_;
    QVariantList segments_;
    QVariantList triggers_;
    QVector<QVariantMap> segment_rows_; /* raw rows, estimates rebuilt */
    double reference_speed_kmh_ = 4.5;

    QVector<RouteSample> route_;
    QVector<QVector<RouteSample>> route_paths_;
    QVariantList route_choices_;
    int route_choice_index_ = 0;
    double route_length_m_ = 0.0;
    bool simulating_ = false;
    bool playing_ = false;
    bool audio_device_supported_ = true;
    double walker_speed_kmh_ = 4.5;
    double walker_distance_m_ = 0.0;
    int weather_code_ = CTUNE_WEATHER_CLEAR;
    double simulated_hour_utc_ = 10.0; /* 18:00 CST golden hour */
    qint64 simulated_elapsed_ms_ = 0;
    QTimer simulation_timer_;
    QTimer poll_timer_;

    QString engine_status_ = QStringLiteral("未打开乐谱");
    QString current_segment_;
    QString nearest_node_;
    double distance_to_nearest_m_ = 0.0;
    double peer_distance_m_ = -1.0;
    qint64 bar_index_ = 0;
    int beat_in_bar_ = 0;
    double reverb_wet_ = 0.0;
    double sun_altitude_deg_ = 0.0;
    double sun_azimuth_deg_ = 0.0;
    QString sun_phase_;

    QVariantList lint_issues_;
    int lint_error_count_ = 0;
    int lint_warning_count_ = 0;
    QString last_export_path_;
};
