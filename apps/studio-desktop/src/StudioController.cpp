#include "StudioController.h"

#include <QDateTime>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QtMath>

#include "PackageExporter.h"
#include "ScoreLint.h"

namespace {

double haversineMeters(GeoPoint a, GeoPoint b) {
    constexpr double kEarthRadiusM = 6371008.8;
    const double d_lat = qDegreesToRadians(b.lat_wgs84 - a.lat_wgs84);
    const double d_lng = qDegreesToRadians(b.lng_wgs84 - a.lng_wgs84);
    const double h =
        std::sin(d_lat / 2.0) * std::sin(d_lat / 2.0) +
        std::cos(qDegreesToRadians(a.lat_wgs84)) *
            std::cos(qDegreesToRadians(b.lat_wgs84)) *
            std::sin(d_lng / 2.0) * std::sin(d_lng / 2.0);
    return 2.0 * kEarthRadiusM * std::asin(std::sqrt(h));
}

double bearingDeg(GeoPoint a, GeoPoint b) {
    const double d_lng = qDegreesToRadians(b.lng_wgs84 - a.lng_wgs84);
    const double y = std::sin(d_lng) * std::cos(qDegreesToRadians(b.lat_wgs84));
    const double x =
        std::cos(qDegreesToRadians(a.lat_wgs84)) *
            std::sin(qDegreesToRadians(b.lat_wgs84)) -
        std::sin(qDegreesToRadians(a.lat_wgs84)) *
            std::cos(qDegreesToRadians(b.lat_wgs84)) * std::cos(d_lng);
    double deg = qRadiansToDegrees(std::atan2(y, x));
    return deg < 0.0 ? deg + 360.0 : deg;
}

QStringList jsonStringList(const QJsonValue& value) {
    QStringList out;
    for (const QJsonValue& element : value.toArray()) {
        if (element.isString()) out.push_back(element.toString());
    }
    return out;
}

QString sunPhaseText(int32_t phase) {
    switch (phase) {
        case CTUNE_SUN_DAWN: return QStringLiteral("晨昏蒙影 · 黎明");
        case CTUNE_SUN_DAY: return QStringLiteral("白昼");
        case CTUNE_SUN_DUSK: return QStringLiteral("晨昏蒙影 · 黄昏");
        default: return QStringLiteral("夜晚");
    }
}

struct ScoreAudioResolver {
    QString score_dir;
    QByteArray resolved_path;
};

const char* resolveScoreAudio(const char* reference, void* user_data) {
    auto& resolver = *static_cast<ScoreAudioResolver*>(user_data);
    const QString path = ScoreLint::resolveAudioFile(
        resolver.score_dir, QString::fromUtf8(reference));
    if (path.isEmpty()) return nullptr;
    resolver.resolved_path = path.toUtf8();
    return resolver.resolved_path.constData();
}

} // namespace

StudioController::StudioController(QObject* parent) : QObject(parent) {
    engine_ = ctune_create(48000, 2);
    simulation_timer_.setInterval(100);
    connect(&simulation_timer_, &QTimer::timeout, this,
            &StudioController::onSimulationTick);
    poll_timer_.setInterval(200);
    connect(&poll_timer_, &QTimer::timeout, this,
            &StudioController::onPollTick);
}

StudioController::~StudioController() {
    if (engine_) {
        ctune_stop(engine_);
        ctune_destroy(engine_);
    }
}

void StudioController::attachMap(QObject* map_item) {
    map_ = dynamic_cast<MapAdapter*>(map_item);
    if (!map_) {
        setStatus(QStringLiteral("地图组件未实现 MapAdapter 接口"));
    }
}

void StudioController::setStatus(const QString& status) {
    if (engine_status_ == status) return;
    engine_status_ = status;
    emit statusChanged();
}

bool StudioController::openScore(const QUrl& file_url) {
    const QString path = file_url.toLocalFile();
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) {
        setStatus(QStringLiteral("无法打开文件：%1").arg(path));
        return false;
    }
    const QByteArray bytes = file.readAll();
    QJsonParseError parse_error;
    const QJsonDocument document =
        QJsonDocument::fromJson(bytes, &parse_error);
    if (!document.isObject()) {
        setStatus(QStringLiteral("score.json 解析失败：%1")
                      .arg(parse_error.errorString()));
        return false;
    }
    // A readable JSON object becomes the new editor score even if the
    // engine cannot load it. Never let the previous scene play under it.
    ctune_stop(engine_);
    playing_ = false;
    simulation_timer_.stop();
    simulating_ = false;
    poll_timer_.stop();
    playback_ready_ = false;

    const QJsonObject root = document.object();
    const QJsonObject meta = root.value("meta").toObject();
    score_title_ = meta.value("title").toString(
        QFileInfo(path).completeBaseName());
    score_path_ = path;
    bpm_ = meta.value("bpm").toDouble(120.0);
    const QJsonArray time_signature = meta.value("time_signature").toArray();
    beats_per_bar_ = time_signature.isEmpty()
                         ? 4.0
                         : time_signature.first().toDouble(4.0);
    total_distance_m_ = meta.value("total_distance_m").toDouble(0.0);

    /* Nodes, with hysteresis taken from matching zone triggers. */
    const QJsonArray trigger_array = root.value("triggers").toArray();
    QHash<QString, double> hysteresis_by_node;
    triggers_.clear();
    for (const QJsonValue& value : trigger_array) {
        const QJsonObject trigger = value.toObject();
        const QString target = trigger.value("target_node").toString();
        if (!target.isEmpty()) {
            hysteresis_by_node[target] =
                trigger.value("hysteresis_m").toDouble(8.0);
        }
        QStringList action_cmds;
        for (const QJsonValue& action :
             trigger.value("actions").toArray()) {
            action_cmds.push_back(
                action.toObject().value("cmd").toString());
        }
        QVariantMap row;
        row["id"] = trigger.value("id").toString();
        row["type"] = trigger.value("type").toString();
        row["targetNode"] = target;
        row["hysteresisM"] = trigger.value("hysteresis_m").toDouble(8.0);
        row["detail"] = action_cmds.join(QStringLiteral(", "));
        triggers_.push_back(row);
    }

    QVector<MapNode> map_nodes;
    nodes_.clear();
    const QJsonObject route_graph = root.value("route_graph").toObject();
    for (const QJsonValue& value : route_graph.value("nodes").toArray()) {
        const QJsonObject node = value.toObject();
        MapNode map_node;
        map_node.id = node.value("id").toString();
        map_node.name = node.value("name").toString();
        map_node.center = {node.value("lat").toDouble(),
                           node.value("lng").toDouble()};
        map_node.radius_m = node.value("radius_m").toDouble(25.0);
        map_node.hysteresis_m = hysteresis_by_node.value(map_node.id, 8.0);
        map_nodes.push_back(map_node);
        QVariantMap row;
        row["id"] = map_node.id;
        row["name"] = map_node.name;
        row["lat"] = map_node.center.lat_wgs84;
        row["lng"] = map_node.center.lng_wgs84;
        row["radiusM"] = map_node.radius_m;
        row["hysteresisM"] = map_node.hysteresis_m;
        row["role"] = node.value("role").toString();
        nodes_.push_back(row);
    }
    QVector<QPair<QString, QString>> edges;
    for (const QJsonValue& value : route_graph.value("edges").toArray()) {
        const QJsonObject edge = value.toObject();
        edges.push_back({edge.value("from").toString(),
                         edge.value("to").toString()});
    }
    buildRoute(map_nodes, edges);

    /* Segments for the meter-axis arranger; estimates are derived
     * from bars/BPM/reference speed in rebuildSegmentEstimates(). */
    segment_rows_.clear();
    const QJsonObject segments_object = root.value("music_graph")
                                            .toObject()
                                            .value("segments")
                                            .toObject();
    for (auto it = segments_object.begin(); it != segments_object.end();
         ++it) {
        const QJsonObject segment = it.value().toObject();
        QVariantMap row;
        row["id"] = it.key();
        row["bars"] = segment.value("bars").toInt(8);
        row["loopMode"] = segment.value("loop_mode").toString("loop");
        row["stems"] = jsonStringList(segment.value("stems"))
                           .join(QStringLiteral("\n"));
        row["pool"] = jsonStringList(segment.value("pool"))
                          .join(QStringLiteral("\n"));
        row["tailMs"] = segment.value("tail_ms").toInt(0);
        segment_rows_.push_back(row);
    }
    rebuildSegmentEstimates();

    if (map_) {
        map_->clearScene();
        MapRoute route;
        route.id = score_title_;
        for (const RouteSample& sample : route_) {
            route.points.push_back(sample.point);
        }
        if (!route.points.isEmpty()) {
            // Seed the camera before the adapter fits the complete route.
            map_->setCenter(route.points.first());
            map_->addRoute(route);
        }
        for (const MapNode& node : map_nodes) map_->addNode(node);
    }
    const QString playback_status = loadPlaybackScene(bytes);
    resetWalker();
    onPollTick();
    refreshLint();
    emit scoreChanged();
    setStatus(playback_status);
    return true;
}

QString StudioController::loadPlaybackScene(const QByteArray& score) {
    if (!engine_) {
        return QStringLiteral("乐谱已打开，但无法初始化引擎，仅可模拟地图行走");
    }
    ScoreAudioResolver resolver{QFileInfo(score_path_).absolutePath(), {}};
    const int32_t result = ctune_load_scene_json_with_resolver(
        engine_, score.constData(), resolveScoreAudio, &resolver);
    if (result == CTUNE_OK) {
        playback_ready_ = true;
        poll_timer_.start();
        return QStringLiteral("乐谱已载入引擎：%1").arg(score_title_);
    }
    if (result == CTUNE_ERR_ASSET_NOT_FOUND) {
        return QStringLiteral("乐谱已打开，但分轨音频缺失或无法解码，"
                              "仅可模拟地图行走");
    }
    if (result == CTUNE_ERR_INVALID_SCENE) {
        return QStringLiteral("乐谱已打开，但引擎拒绝了不合法的乐谱结构");
    }
    return QStringLiteral("乐谱已打开，但引擎载入失败，错误码 %1").arg(result);
}

void StudioController::applyLintReport(const LintReport& report) {
    lint_issues_.clear();
    for (const LintIssue& issue : report.issues) {
        QVariantMap row;
        row["severity"] = ScoreLint::severityName(issue.severity);
        row["code"] = issue.code;
        row["subject"] = issue.subject;
        row["message"] = issue.message;
        lint_issues_.push_back(row);
    }
    lint_error_count_ = report.errorCount();
    lint_warning_count_ = report.warningCount();
    emit lintChanged();
}

bool StudioController::refreshLint() {
    if (score_path_.isEmpty()) {
        applyLintReport(LintReport{});
        return false;
    }
    const LintReport report = ScoreLint::lintScoreFile(score_path_);
    applyLintReport(report);
    return !report.hasErrors();
}

bool StudioController::runLint() {
    if (score_path_.isEmpty()) {
        setStatus(QStringLiteral("先打开 score.json 再体检"));
        return false;
    }
    const bool clean = refreshLint();
    if (clean) {
        setStatus(lint_warning_count_ > 0
                      ? QStringLiteral("体检通过：0 错误，%1 个警告")
                            .arg(lint_warning_count_)
                      : QStringLiteral("体检通过：无错误无警告"));
    } else {
        setStatus(QStringLiteral("体检发现 %1 个错误、%2 个警告，"
                                 "导出已被阻止")
                      .arg(lint_error_count_)
                      .arg(lint_warning_count_));
    }
    return clean;
}

bool StudioController::exportPackage(const QUrl& file_url) {
    if (score_path_.isEmpty()) {
        setStatus(QStringLiteral("先打开 score.json 再导出 .ctune"));
        return false;
    }
    QString output_path = file_url.toLocalFile();
    if (!output_path.endsWith(QStringLiteral(".ctune"),
                              Qt::CaseInsensitive)) {
        output_path += QStringLiteral(".ctune");
    }
    const ExportResult result =
        PackageExporter::exportPackage(score_path_, output_path);
    applyLintReport(result.lint);
    if (!result.ok) {
        setStatus(result.error);
        return false;
    }
    last_export_path_ = result.package_path;
    emit exportChanged();
    setStatus(QStringLiteral("已导出 %1（%2 个文件，含 %3 条分轨，"
                             "%4 KiB，已通过 libctune 校验）")
                  .arg(QFileInfo(result.package_path).fileName())
                  .arg(result.file_count)
                  .arg(result.audio_file_count)
                  .arg(result.package_bytes / 1024));
    return true;
}

void StudioController::buildRoute(
    const QVector<MapNode>& nodes,
    const QVector<QPair<QString, QString>>& edges) {
    route_.clear();
    route_length_m_ = 0.0;
    if (nodes.isEmpty()) return;
    /* Follow the edge chain from the first node; fall back to node
     * declaration order for scores without a simple chain. */
    QHash<QString, GeoPoint> by_id;
    for (const MapNode& node : nodes) by_id[node.id] = node.center;
    QHash<QString, QString> next_of;
    for (const auto& edge : edges) next_of[edge.first] = edge.second;
    QVector<GeoPoint> ordered;
    QString current = nodes.first().id;
    QSet<QString> visited;
    while (by_id.contains(current) && !visited.contains(current)) {
        visited.insert(current);
        ordered.push_back(by_id[current]);
        current = next_of.value(current);
    }
    if (ordered.size() < nodes.size()) {
        ordered.clear();
        for (const MapNode& node : nodes) ordered.push_back(node.center);
    }
    double cumulative = 0.0;
    for (qsizetype i = 0; i < ordered.size(); ++i) {
        if (i > 0) cumulative += haversineMeters(ordered[i - 1], ordered[i]);
        route_.push_back({ordered[i], cumulative});
    }
    route_length_m_ = cumulative;
}

void StudioController::rebuildSegmentEstimates() {
    segments_.clear();
    const double beats_per_bar = beats_per_bar_;
    const double reference_mps = reference_speed_kmh_ / 3.6;
    for (QVariantMap row : segment_rows_) {
        const double bars = row["bars"].toDouble();
        const double seconds = bpm_ > 0.0
                                   ? bars * beats_per_bar * 60.0 / bpm_
                                   : 0.0;
        row["estSeconds"] = seconds;
        row["estMeters"] = seconds * reference_mps;
        segments_.push_back(row);
    }
    emit segmentsChanged();
}

void StudioController::setReferenceSpeedKmh(double kmh) {
    reference_speed_kmh_ = qBound(0.5, kmh, 12.0);
    rebuildSegmentEstimates();
}

GeoPoint StudioController::positionAtDistance(double distance_m,
                                              double* heading_deg) const {
    if (route_.isEmpty()) return {};
    if (distance_m <= 0.0) {
        if (heading_deg && route_.size() > 1) {
            *heading_deg = bearingDeg(route_[0].point, route_[1].point);
        }
        return route_.first().point;
    }
    if (distance_m >= route_length_m_) {
        if (heading_deg && route_.size() > 1) {
            *heading_deg = bearingDeg(route_[route_.size() - 2].point,
                                      route_.last().point);
        }
        return route_.last().point;
    }
    for (qsizetype i = 1; i < route_.size(); ++i) {
        if (distance_m <= route_[i].cumulative_m) {
            const double segment_m =
                route_[i].cumulative_m - route_[i - 1].cumulative_m;
            const double t = segment_m > 0.0
                                 ? (distance_m - route_[i - 1].cumulative_m) /
                                       segment_m
                                 : 0.0;
            GeoPoint point;
            point.lat_wgs84 = route_[i - 1].point.lat_wgs84 +
                              (route_[i].point.lat_wgs84 -
                               route_[i - 1].point.lat_wgs84) * t;
            point.lng_wgs84 = route_[i - 1].point.lng_wgs84 +
                              (route_[i].point.lng_wgs84 -
                               route_[i - 1].point.lng_wgs84) * t;
            if (heading_deg) {
                *heading_deg =
                    bearingDeg(route_[i - 1].point, route_[i].point);
            }
            return point;
        }
    }
    return route_.last().point;
}

qint64 StudioController::simulatedTimestampUtcMs() const {
    QDateTime day = QDateTime::currentDateTimeUtc();
    day.setTime(QTime(0, 0));
    return day.toMSecsSinceEpoch() +
           static_cast<qint64>(simulated_hour_utc_ * 3600.0 * 1000.0);
}

void StudioController::pushEnvironment(bool seed_playback) {
    if (route_.isEmpty()) return;
    const GeoPoint walker =
        positionAtDistance(walker_distance_m_, &walker_heading_deg_);
    /* Peer walker walks the same route in reverse (duet scores such
     * as 《在中间见》): distance RTPC and rendezvous triggers in
     * libctune react to the closing gap. */
    double peer_heading = 0.0;
    const GeoPoint peer = positionAtDistance(
        qMax(0.0, route_length_m_ - walker_distance_m_), &peer_heading);
    if (playback_ready_ && (playing_ || seed_playback)) {
        queueEnvironment(walker, walker_heading_deg_, peer);
    }
    if (map_ && !seed_playback) {
        map_->setWalkerPosition(walker, walker_heading_deg_);
        map_->setPeerPosition(peer, peer_heading + 180.0);
    }
}

void StudioController::queueEnvironment(GeoPoint walker, double heading_deg,
                                        GeoPoint peer) {
    ctune_env_state_t state{};
    state.lat_wgs84 = walker.lat_wgs84;
    state.lng_wgs84 = walker.lng_wgs84;
    state.timestamp_utc_ms = simulatedTimestampUtcMs();
    state.weather_code = weather_code_;
    state.temperature_c = 20.0f;
    state.wind_speed_mps = 2.0f;
    state.speed_mps = static_cast<float>(walker_speed_kmh_ / 3.6);
    state.heading_deg = static_cast<float>(heading_deg);
    ctune_update_environment(engine_, &state);
    ctune_update_peer(engine_, peer.lat_wgs84, peer.lng_wgs84,
                      state.timestamp_utc_ms);
}

void StudioController::onSimulationTick() {
    if (route_.isEmpty()) return;
    walker_distance_m_ += walker_speed_kmh_ / 3.6 * 0.1; /* 100 ms tick */
    if (walker_distance_m_ >= route_length_m_) {
        walker_distance_m_ = route_length_m_;
        pauseSimulation();
        setStatus(QStringLiteral("虚拟行人已走完全程"));
    }
    pushEnvironment();
    emit simulationChanged();
}

void StudioController::onPollTick() {
    ctune_playback_state_t playback{};
    playback.peer_distance_m = -1.0;
    ctune_sun_state_t sun{};
    if (playback_ready_) {
        ctune_get_playback_state(engine_, &playback);
        ctune_get_sun_state(engine_, &sun);
    }
    current_segment_ = QString::fromUtf8(playback.segment_id);
    nearest_node_ = QString::fromUtf8(playback.nearest_node_id);
    distance_to_nearest_m_ = playback.distance_to_nearest_node_m;
    peer_distance_m_ = playback.peer_distance_m;
    bar_index_ = playback.bar_index;
    beat_in_bar_ = playback.beat_in_bar;
    reverb_wet_ = playback.reverb_wet;
    sun_altitude_deg_ = sun.altitude_deg;
    sun_azimuth_deg_ = sun.azimuth_deg;
    sun_phase_ = playback_ready_ ? sunPhaseText(sun.phase) : QString{};
    emit playbackChanged();
}

void StudioController::startSimulation() {
    if (route_.isEmpty()) {
        setStatus(QStringLiteral("先打开 score.json 再开始模拟"));
        return;
    }
    if (walker_distance_m_ >= route_length_m_) resetWalker();
    simulating_ = true;
    simulation_timer_.start();
    pushEnvironment();
    emit simulationChanged();
}

void StudioController::pauseSimulation() {
    simulating_ = false;
    simulation_timer_.stop();
    emit simulationChanged();
}

void StudioController::resetWalker() {
    walker_distance_m_ = 0.0;
    pushEnvironment();
    emit simulationChanged();
}

void StudioController::togglePlayback() {
    if (!playback_ready_) return;
    if (playing_) {
        ctune_stop(engine_);
        playing_ = false;
        setStatus(QStringLiteral("引擎播放已停止"));
    } else {
        if (audio_device_supported_) pushEnvironment(/*seed_playback=*/true);
        const int32_t result = ctune_start(engine_);
        if (result == CTUNE_OK) {
            playing_ = true;
            setStatus(QStringLiteral("引擎播放中（miniaudio 设备）"));
        } else if (result == CTUNE_ERR_NOT_SUPPORTED) {
            audio_device_supported_ = false;
            setStatus(QStringLiteral("此构建无音频设备后端，仅可模拟地图行走"));
        } else {
            setStatus(QStringLiteral("音频设备启动失败，错误码 %1")
                          .arg(result));
        }
    }
    emit simulationChanged();
}

void StudioController::setMasterGain(double gain_linear) {
    if (engine_) {
        ctune_set_master_gain(engine_, static_cast<float>(gain_linear));
    }
}

void StudioController::setWalkerSpeedKmh(double kmh) {
    walker_speed_kmh_ = qBound(0.0, kmh, 12.0);
    emit simulationChanged();
}

void StudioController::setWeatherCode(int code) {
    weather_code_ = qBound<int>(CTUNE_WEATHER_UNKNOWN,
                                code, CTUNE_WEATHER_THUNDERSTORM);
    pushEnvironment();
    emit simulationChanged();
}

void StudioController::setSimulatedHourUtc(double hour) {
    simulated_hour_utc_ = qBound(0.0, hour, 24.0);
    pushEnvironment();
    emit simulationChanged();
}
