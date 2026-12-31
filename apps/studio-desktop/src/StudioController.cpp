#include "StudioController.h"

#include <cmath>
#include <utility>

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QSet>
#include <QStringList>
#include <QUuid>
#include <QtMath>

#include "PackageExporter.h"
#include "ScoreLint.h"
#include "scheduler/json.h"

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
    return 2.0 * kEarthRadiusM * std::asin(std::sqrt(qBound(0.0, h, 1.0)));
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

const QStringList kEditorSections{
    QStringLiteral("meta"), QStringLiteral("route_graph"),
    QStringLiteral("music_graph"), QStringLiteral("triggers")};

QString scoreEntrySegment(const QByteArray& bytes) {
    // QJsonObject does not promise declaration order; older scores rely on it.
    ctune::json::Value source;
    std::string error;
    if (!ctune::json::parse(bytes.toStdString(), source, error)) return {};
    const auto* music = source.find("music_graph");
    if (!music) return {};
    if (const auto* initial = music->find("initial_segment");
        initial && initial->isString() && !initial->str.empty()) {
        return QString::fromUtf8(initial->str.data(), initial->str.size());
    }
    const auto* segments = music->find("segments");
    if (!segments || !segments->isObject() || segments->object.empty()) return {};
    const auto& id = segments->object.front().first;
    return QString::fromUtf8(id.data(), id.size());
}

struct ScoreAudioResolver {
    QString score_dir;
    QByteArray resolved_path;
};

const char* resolveScoreAudio(const char* reference, void* user_data) {
    auto& resolver = *static_cast<ScoreAudioResolver*>(user_data);
    const QString path = ScoreLint::resolveAudioFile(
        resolver.score_dir, QString::fromUtf8(reference));
    if (path.isEmpty()) {
        resolver.resolved_path.clear();
        return nullptr;
    }
    // The scheduler consumes the returned path synchronously, but retain the
    // last value in the resolver so the C string remains valid until the next
    // resolver call.
    resolver.resolved_path = QDir::cleanPath(path).toUtf8();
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
    if (file.error() != QFileDevice::NoError) {
        setStatus(QStringLiteral("无法读取文件：%1").arg(file.errorString()));
        return false;
    }
    QJsonParseError parse_error;
    const QJsonDocument document = QJsonDocument::fromJson(bytes, &parse_error);
    if (!document.isObject()) {
        setStatus(parse_error.error == QJsonParseError::NoError
                      ? QStringLiteral("score.json 的根必须是 JSON 对象")
                      : QStringLiteral("score.json 解析失败：%1")
                            .arg(parse_error.errorString()));
        return false;
    }
    activateScore(QFileInfo(path).absoluteFilePath(), document.object(), bytes);
    return true;
}

QVariantMap StudioController::scoreEditorSections(bool new_score) const {
    const QJsonObject root = new_score ? QJsonObject{
        {"meta", QJsonObject{
            {"id", QStringLiteral("ct_") + QUuid::createUuid().toString(QUuid::WithoutBraces)},
            {"title", QStringLiteral("未命名乐谱")},
            {"mode", "site_specific"}, {"coord_system", "WGS84"},
            {"players", QJsonObject{{"min", 1}, {"max", 1}}},
            {"bpm", 120}, {"time_signature", QJsonArray{4, 4}}}},
        {"route_graph", QJsonObject{{"nodes", QJsonArray{}}, {"edges", QJsonArray{}}}},
        {"music_graph", QJsonObject{
            {"initial_segment", "intro"},
            {"segments", QJsonObject{{"intro", QJsonObject{
                {"bars", 8}, {"loop_mode", "loop"}, {"stems", QJsonArray{}}}}}},
            {"transitions", QJsonArray{}}}},
        {"triggers", QJsonArray{}}
    } : score_document_;

    QVariantMap sections;
    for (const QString& name : kEditorSections) {
        const QJsonValue value = root.value(name);
        if (value.isObject() || value.isArray()) {
            const QJsonDocument doc = value.isObject() ? QJsonDocument(value.toObject())
                                                       : QJsonDocument(value.toArray());
            sections.insert(name, QString::fromUtf8(doc.toJson()));
        } else if (value.isUndefined()) {
            sections.insert(name, name == QStringLiteral("triggers")
                                      ? QStringLiteral("[]") : QStringLiteral("{}"));
        } else {
            // Show invalid existing values rather than silently discarding them.
            const QByteArray wrapped = QJsonDocument(QJsonArray{value})
                                           .toJson(QJsonDocument::Compact);
            sections.insert(name, QString::fromUtf8(wrapped.mid(1, wrapped.size() - 2)));
        }
    }
    return sections;
}

QString StudioController::saveScoreSections(const QVariantMap& sections,
                                            bool new_score, const QUrl& file_url) {
    const QString target = new_score ? file_url.toLocalFile() : score_path_;
    if (target.isEmpty()) return QStringLiteral("请选择一个本地乐谱文件");
    const QString path = QFileInfo(target).absoluteFilePath();
    QJsonObject root = new_score ? QJsonObject{{"schema_version", "1.0.0"}}
                                 : score_document_;
    const QString initial_segment = new_score ? QString{} : loaded_initial_segment_;
    for (const QString& name : kEditorSections) {
        const bool array = name == QStringLiteral("triggers");
        QJsonParseError error;
        const QJsonDocument doc = QJsonDocument::fromJson(sections.value(name).toString().toUtf8(),
                                                          &error);
        if (error.error != QJsonParseError::NoError) {
            return QStringLiteral("%1：JSON 解析失败（字节 %2）：%3")
                .arg(name).arg(error.offset + 1).arg(error.errorString());
        }
        if (array ? !doc.isArray() : !doc.isObject()) {
            return QStringLiteral("%1 必须是 JSON %2")
                .arg(name, array ? QStringLiteral("数组") : QStringLiteral("对象"));
        }
        if (name == QStringLiteral("music_graph")) {
            QJsonObject music = doc.object();
            if (!music.contains(QStringLiteral("initial_segment")) &&
                !initial_segment.isEmpty()) {
                music.insert(QStringLiteral("initial_segment"), initial_segment);
            }
            const QJsonObject segments = music.value("segments").toObject();
            if (!segments.isEmpty() &&
                music.value("initial_segment").toString().isEmpty()) {
                return QStringLiteral("无法确定旧乐谱的开场乐段；请在 music_graph 中明确填写 initial_segment");
            }
            root.insert(name, music);
        } else {
            root.insert(name, array ? QJsonValue(doc.array()) : QJsonValue(doc.object()));
        }
    }
    if (!new_score) {
        QFile previous(path);
        if (!previous.open(QIODevice::ReadOnly)) {
            return QStringLiteral("无法读取原乐谱：%1").arg(previous.errorString());
        }
        if (previous.readAll() != score_file_bytes_ || previous.error() != QFileDevice::NoError) {
            return QStringLiteral("原文件已更改或无法读取；请保留当前编辑内容，重新打开文件后再合并");
        }
    }
    const QByteArray bytes = QJsonDocument(root).toJson();
    QSaveFile file(path);
    if (!file.open(QIODevice::WriteOnly) || file.write(bytes) != bytes.size() || !file.commit()) {
        return QStringLiteral("保存失败：%1").arg(file.errorString());
    }
    activateScore(path, root, bytes);
    return {};
}

void StudioController::activateScore(const QString& path, const QJsonObject& root,
                                     const QByteArray& bytes) {
    // A readable JSON object becomes the new editor score even if the
    // engine cannot load it. Never let the previous scene play under it.
    ctune_stop(engine_);
    playing_ = false;
    simulation_timer_.stop();
    simulating_ = false;
    simulated_elapsed_ms_ = 0;
    poll_timer_.stop();
    playback_ready_ = false;

    score_document_ = root;
    score_file_bytes_ = bytes;
    loaded_initial_segment_ = scoreEntrySegment(bytes);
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
    buildRoute(map_nodes, route_graph);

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
    if (!last_export_path_.isEmpty()) {
        last_export_path_.clear();
        emit exportChanged();
    }
    emit scoreChanged();
    setStatus(playback_status);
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
    const LintReport report = ScoreLint::lintScore(
        score_document_, QFileInfo(score_path_).absolutePath());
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
    if (output_path.isEmpty()) {
        setStatus(QStringLiteral("请选择本地导出路径"));
        return false;
    }
    if (!output_path.endsWith(QStringLiteral(".ctune"),
                              Qt::CaseInsensitive)) {
        output_path += QStringLiteral(".ctune");
    }
    if (QFileInfo(output_path).absoluteFilePath() == score_path_) {
        setStatus(QStringLiteral("导出包不能覆盖当前乐谱文件"));
        return false;
    }
    const ExportResult result =
        PackageExporter::exportPackage(score_path_, output_path, score_file_bytes_);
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

void StudioController::buildRoute(const QVector<MapNode>& nodes,
                                  const QJsonObject& route_graph) {
    route_.clear();
    route_paths_.clear();
    route_choices_.clear();
    route_choice_index_ = 0;
    route_length_m_ = 0.0;
    if (nodes.isEmpty()) return;

    QHash<QString, GeoPoint> by_id;
    QHash<QString, QString> names;
    for (const MapNode& node : nodes) {
        const auto [lat, lng] = node.center;
        if (node.id.isEmpty() || !std::isfinite(lat) || !std::isfinite(lng) ||
            qAbs(lat) > 90.0 || qAbs(lng) > 180.0) continue;
        by_id.insert(node.id, node.center);
        names.insert(node.id, node.name.isEmpty() ? node.id : node.name);
    }
    struct Edge {
        QString from;
        QString to;
        QVector<GeoPoint> shape;
    };
    QVector<Edge> edges;
    for (const QJsonValue& value : route_graph.value("edges").toArray()) {
        const QJsonObject object = value.toObject();
        const QString from = object.value("from").toString();
        const QString to = object.value("to").toString();
        if (!by_id.contains(from) || !by_id.contains(to) || from == to) {
            continue;
        }
        Edge edge{from, to, {}};
        edge.shape.push_back(by_id.value(from));
        const QJsonValue geometry = object.value("polyline");
        // Accept an explicit array of [lat, lng] pairs or {lat, lng}
        // objects. Opaque legacy strings are intentionally not guessed.
        if (geometry.isArray()) {
            for (const QJsonValue& point_value : geometry.toArray()) {
                GeoPoint point;
                if (point_value.isArray()) {
                    const QJsonArray pair = point_value.toArray();
                    if (pair.size() < 2 || !pair[0].isDouble() ||
                        !pair[1].isDouble()) continue;
                    point = {pair[0].toDouble(), pair[1].toDouble()};
                } else if (point_value.isObject()) {
                    const QJsonObject pair = point_value.toObject();
                    if (!pair.value("lat").isDouble() ||
                        !pair.value("lng").isDouble()) continue;
                    point = {pair.value("lat").toDouble(),
                             pair.value("lng").toDouble()};
                } else {
                    continue;
                }
                if (std::isfinite(point.lat_wgs84) &&
                    std::isfinite(point.lng_wgs84) &&
                    point.lat_wgs84 >= -90.0 && point.lat_wgs84 <= 90.0 &&
                    point.lng_wgs84 >= -180.0 && point.lng_wgs84 <= 180.0) {
                    edge.shape.push_back(point);
                }
            }
        }
        edge.shape.push_back(by_id.value(to));
        edges.push_back(std::move(edge));
    }
    if (edges.isEmpty()) return; // Never fabricate a route by node order.

    QHash<QString, QVector<qsizetype>> outgoing;
    QSet<QString> incoming;
    for (qsizetype i = 0; i < edges.size(); ++i) {
        outgoing[edges[i].from].push_back(i);
        incoming.insert(edges[i].to);
    }
    QString start;
    for (const QJsonValue& value : route_graph.value("nodes").toArray()) {
        const QJsonObject node = value.toObject();
        if (node.value("role").toString() == "start" ||
            node.value("role").toString() == "entry") {
            const QString id = node.value("id").toString();
            if (outgoing.contains(id)) { start = id; break; }
        }
    }
    if (start.isEmpty()) {
        for (const Edge& edge : edges) {
            if (!incoming.contains(edge.from)) { start = edge.from; break; }
        }
    }
    if (start.isEmpty() || !by_id.contains(start) ||
        outgoing.value(start).isEmpty()) return;

    struct Frame {
        QString node;
        qsizetype next = 0;
        qsizetype restore_size = 0;
        bool advanced = false;
    };
    QVector<Frame> stack{{start, 0, 1, false}};
    QVector<GeoPoint> path{by_id.value(start)};
    QSet<QString> visited;
    visited.insert(start);
    // Use an explicit stack for long chains. Bound work even for graphs
    // whose many branches all wind up with unusable (zero-length) paths.
    constexpr int kMaxPaths = 64;
    qsizetype leaves = 0;
    const QVector<qsizetype> empty;
    while (!stack.isEmpty() && leaves < kMaxPaths) {
        auto& frame = stack.last();
        const auto it = outgoing.constFind(frame.node);
        const auto& next = it == outgoing.cend() ? empty : it.value();
        if (frame.next < next.size()) {
            const Edge& edge = edges[next[frame.next++]];
            if (visited.contains(edge.to)) continue;
            frame.advanced = true;
            const qsizetype before = path.size();
            for (qsizetype p = 1; p < edge.shape.size(); ++p)
                path.push_back(edge.shape[p]);
            visited.insert(edge.to);
            stack.push_back({edge.to, 0, before, false});
            continue;
        }
        if (!frame.advanced && stack.size() > 1) {
            ++leaves;
            double length = 0.0;
            for (qsizetype p = 1; p < path.size(); ++p)
                length += haversineMeters(path[p - 1], path[p]);
            if (length > 0.0) {
                route_paths_.push_back(path);
                const QString first = stack.first().node;
                const QString last = frame.node;
                route_choices_.push_back(
                    QStringLiteral("路线 %1 · %2 → %3 · %4 m")
                        .arg(route_paths_.size())
                        .arg(names.value(first), names.value(last))
                        .arg(qRound64(length)));
            }
        }
        path.resize(frame.restore_size);
        visited.remove(frame.node);
        stack.pop_back();
    }
    setRoutePath(0);
}

void StudioController::selectRouteChoice(int index) {
    if (index < 0 || index >= route_paths_.size() ||
        index == route_choice_index_) return;
    route_choice_index_ = index;
    setRoutePath(index);
    walker_distance_m_ = 0.0;
    if (map_) {
        MapRoute route;
        route.id = score_title_;
        for (const RouteSample& sample : route_)
            route.points.push_back(sample.point);
        map_->clearScene();
        if (!route.points.isEmpty()) {
            map_->setCenter(route.points.first());
            map_->addRoute(route);
        }
        for (const QVariant& row : nodes_) {
            const QVariantMap node = row.toMap();
            MapNode item;
            item.id = node.value(QStringLiteral("id")).toString();
            item.name = node.value(QStringLiteral("name")).toString();
            item.center = {node.value(QStringLiteral("lat")).toDouble(),
                           node.value(QStringLiteral("lng")).toDouble()};
            item.radius_m = node.value(QStringLiteral("radiusM"), 25.0).toDouble();
            item.hysteresis_m = node.value(QStringLiteral("hysteresisM"), 8.0).toDouble();
            map_->addNode(item);
        }
    }
    pushEnvironment();
    emit scoreChanged();
    emit simulationChanged();
}

void StudioController::setRoutePath(int index) {
    route_.clear();
    route_length_m_ = 0.0;
    if (index < 0 || index >= route_paths_.size()) return;
    const auto& points = route_paths_[index];
    for (qsizetype i = 0; i < points.size(); ++i) {
        if (i > 0) route_length_m_ += haversineMeters(points[i - 1], points[i]);
        if (i == 0 || route_length_m_ > route_.last().cumulative_m)
            route_.push_back({points[i], route_length_m_});
    }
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
            const double start_lng = route_[i - 1].point.lng_wgs84;
            const double delta_lng = std::remainder(route_[i].point.lng_wgs84 - start_lng, 360.0);
            point.lng_wgs84 = std::remainder(start_lng + delta_lng * t, 360.0);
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
           static_cast<qint64>(simulated_hour_utc_ * 3600.0 * 1000.0) + simulated_elapsed_ms_;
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
    state.speed_mps = simulating_ ? static_cast<float>(walker_speed_kmh_ / 3.6) : 0.0f;
    state.heading_deg = static_cast<float>(heading_deg);
    ctune_update_environment(engine_, &state);
    ctune_update_peer(engine_, peer.lat_wgs84, peer.lng_wgs84,
                      state.timestamp_utc_ms);
}

void StudioController::onSimulationTick() {
    if (route_.isEmpty()) return;
    simulated_elapsed_ms_ += simulation_timer_.interval();
    walker_distance_m_ += walker_speed_kmh_ / 3.6 * simulation_timer_.interval() / 1000.0;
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
    if (route_length_m_ <= 0.0) {
        setStatus(QStringLiteral("当前乐谱没有可模拟的有向路线"));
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
    simulated_elapsed_ms_ = 0;
    pushEnvironment();
    emit simulationChanged();
}
