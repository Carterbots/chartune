#include "ScoreLint.h"
#include "ScoreRouteGeometry.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QHash>
#include <QJsonArray>
#include <QJsonDocument>
#include <QQueue>
#include <QSet>
#include <QtMath>

#include <algorithm>
#include <utility>

namespace {

void addIssue(LintReport& report, LintSeverity severity, const QString& code,
              const QString& subject, const QString& message) {
    report.issues.push_back({severity, code, subject, message});
}

void addError(LintReport& report, const QString& code, const QString& subject,
              const QString& message) {
    addIssue(report, LintSeverity::Error, code, subject, message);
}

void addWarning(LintReport& report, const QString& code,
                const QString& subject, const QString& message) {
    addIssue(report, LintSeverity::Warning, code, subject, message);
}

QStringList stringList(const QJsonValue& value) {
    QStringList out;
    for (const QJsonValue& element : value.toArray()) {
        if (element.isString()) out.push_back(element.toString());
    }
    return out;
}

double haversineMeters(double lat_a, double lng_a, double lat_b,
                       double lng_b) {
    constexpr double kEarthRadiusM = 6371008.8;
    const double d_lat = qDegreesToRadians(lat_b - lat_a);
    const double d_lng = qDegreesToRadians(lng_b - lng_a);
    const double h = std::sin(d_lat / 2.0) * std::sin(d_lat / 2.0) +
                     std::cos(qDegreesToRadians(lat_a)) *
                         std::cos(qDegreesToRadians(lat_b)) *
                         std::sin(d_lng / 2.0) * std::sin(d_lng / 2.0);
    return 2.0 * kEarthRadiusM * std::asin(std::sqrt(std::clamp(h, 0.0, 1.0)));
}

bool isWgs84(const QString& value) {
    const QString normalized =
        value.trimmed().toUpper().remove('-').remove('_').remove(' ');
    return normalized == QStringLiteral("WGS84") ||
           normalized == QStringLiteral("EPSG4326");
}

struct NodeInfo {
    QString id;
    double lat_wgs84 = 0.0;
    double lng_wgs84 = 0.0;
    double radius_m = 25.0;
};

} // namespace

int LintReport::errorCount() const {
    int count = 0;
    for (const LintIssue& issue : issues) {
        if (issue.severity == LintSeverity::Error) ++count;
    }
    return count;
}

int LintReport::warningCount() const {
    int count = 0;
    for (const LintIssue& issue : issues) {
        if (issue.severity == LintSeverity::Warning) ++count;
    }
    return count;
}

int LintReport::infoCount() const {
    int count = 0;
    for (const LintIssue& issue : issues) {
        if (issue.severity == LintSeverity::Info) ++count;
    }
    return count;
}

QString LintReport::firstError() const {
    for (const LintIssue& issue : issues) {
        if (issue.severity == LintSeverity::Error) return issue.message;
    }
    return {};
}

QString ScoreLint::severityName(LintSeverity severity) {
    switch (severity) {
        case LintSeverity::Error: return QStringLiteral("error");
        case LintSeverity::Warning: return QStringLiteral("warning");
        case LintSeverity::Info: return QStringLiteral("info");
    }
    return QStringLiteral("info");
}

QStringList ScoreLint::referencedAudioFiles(const QJsonObject& root) {
    QStringList out;
    QSet<QString> seen;
    const auto add = [&out, &seen](const QString& name) {
        if (!name.isEmpty() && !seen.contains(name)) {
            seen.insert(name);
            out.push_back(name);
        }
    };
    const QJsonObject music = root.value("music_graph").toObject();
    const QJsonObject segments = music.value("segments").toObject();
    for (auto it = segments.begin(); it != segments.end(); ++it) {
        const QJsonObject segment = it.value().toObject();
        for (const QString& stem : stringList(segment.value("stems"))) {
            add(stem);
        }
        for (const QString& stem : stringList(segment.value("pool"))) {
            add(stem);
        }
    }
    for (const QJsonValue& value : music.value("transitions").toArray()) {
        add(value.toObject().value("bridge_clip").toString());
    }
    return out;
}

QString ScoreLint::packageAudioPath(const QString& stem_name) {
    const QString prefix = QStringLiteral("audio/");
    const QString name = stem_name.startsWith(prefix) ? stem_name.mid(prefix.size()) : stem_name;
    if (name.isEmpty() || name != name.trimmed() || name.contains('\\') ||
        name.contains(QChar::Null) || name.contains('\n') || name.contains('\r') ||
        QDir::isAbsolutePath(name) || (name.size() >= 2 && name.at(1) == ':')) {
        return {};
    }
    for (const QString& part : name.split('/')) {
        if (part.isEmpty() || part == QStringLiteral(".") || part == QStringLiteral("..")) {
            return {};
        }
    }
    return prefix + name;
}

QString ScoreLint::resolveAudioFile(const QString& score_dir,
                                    const QString& stem_name) {
    const QString package_path = packageAudioPath(stem_name);
    if (package_path.isEmpty()) return {};
    const QDir dir(score_dir);
    /* Canonical location inside a package / project folder. */
    const QString in_audio = dir.filePath(package_path);
    if (QFileInfo::exists(in_audio)) return in_audio;
    /* Bare names may also sit directly next to score.json. */
    const QString bare = package_path.mid(QStringLiteral("audio/").size());
    const QString beside_score = dir.filePath(bare);
    if (QFileInfo::exists(beside_score)) return beside_score;
    return {};
}

LintReport ScoreLint::lintScoreFile(const QString& score_path) {
    LintReport report;
    QFile file(score_path);
    if (!file.open(QIODevice::ReadOnly)) {
        addError(report, QStringLiteral("score.unreadable"), score_path,
                 QStringLiteral("无法读取乐谱文件：%1").arg(score_path));
        return report;
    }
    QJsonParseError parse_error;
    const QJsonDocument document =
        QJsonDocument::fromJson(file.readAll(), &parse_error);
    if (!document.isObject()) {
        addError(report, QStringLiteral("score.invalid_json"), score_path,
                 QStringLiteral("score.json 解析失败：%1")
                     .arg(parse_error.errorString()));
        return report;
    }
    return lintScore(document.object(),
                     QFileInfo(score_path).absolutePath());
}

LintReport ScoreLint::lintScore(const QJsonObject& root,
                                const QString& score_dir) {
    LintReport report;

    /* ---- Meta ------------------------------------------------------ */
    const QString schema_version =
        root.value("schema_version").toString();
    if (!schema_version.isEmpty() &&
        !schema_version.startsWith(QStringLiteral("1.")) &&
        schema_version != QStringLiteral("1")) {
        addError(report, QStringLiteral("meta.schema_version"),
                 schema_version,
                 QStringLiteral("不支持的 schema_version：%1（仅支持 1.x）")
                     .arg(schema_version));
    }
    const QJsonObject meta = root.value("meta").toObject();
    if (meta.value("id").toString().isEmpty()) {
        addError(report, QStringLiteral("meta.missing_id"),
                 QStringLiteral("meta"),
                 QStringLiteral("meta.id 为空：打包导出需要作品 id，"
                                "且须与 manifest.json 一致"));
    }
    if (meta.value("title").toString().isEmpty()) {
        addWarning(report, QStringLiteral("meta.missing_title"),
                   QStringLiteral("meta"),
                   QStringLiteral("meta.title 为空，听众端将无标题可显示"));
    }
    const QString coord_system = meta.value("coord_system").toString();
    if (!coord_system.isEmpty() && !isWgs84(coord_system)) {
        addError(report, QStringLiteral("meta.coord_system"), coord_system,
                 QStringLiteral("coord_system 必须是 WGS-84，当前为 %1；"
                                "GCJ-02 坐标严禁写入乐谱（SPEC 铁律 4.1）")
                     .arg(coord_system));
    }
    const double bpm = meta.value("bpm").toDouble(120.0);
    if (bpm <= 0.0) {
        addError(report, QStringLiteral("meta.bpm"), QStringLiteral("meta"),
                 QStringLiteral("meta.bpm 必须为正数，当前 %1").arg(bpm));
    }
    double beats_per_bar = 4.0;
    const QJsonArray time_signature = meta.value("time_signature").toArray();
    if (!time_signature.isEmpty()) {
        beats_per_bar = time_signature.first().toDouble(4.0);
        if (beats_per_bar <= 0.0) {
            addError(report, QStringLiteral("meta.time_signature"),
                     QStringLiteral("meta"),
                     QStringLiteral("time_signature 每小节拍数必须为正数"));
            beats_per_bar = 4.0;
        }
    }
    const double declared_distance_m =
        meta.value("total_distance_m").toDouble(0.0);

    /* ---- Route graph: nodes ---------------------------------------- */
    const QJsonObject route_graph = root.value("route_graph").toObject();
    QHash<QString, NodeInfo> nodes;
    QStringList node_order;
    for (const QJsonValue& value : route_graph.value("nodes").toArray()) {
        const QJsonObject node = value.toObject();
        NodeInfo info;
        info.id = node.value("id").toString();
        info.lat_wgs84 = node.value("lat").toDouble();
        info.lng_wgs84 = node.value("lng").toDouble();
        info.radius_m = node.value("radius_m").toDouble(25.0);
        if (info.id.trimmed().isEmpty()) {
            addError(report, QStringLiteral("route.node_missing_id"),
                     QStringLiteral("route_graph"),
                     QStringLiteral("存在 id 为空的路线节点"));
            continue;
        }
        if (nodes.contains(info.id)) {
            addError(report, QStringLiteral("route.duplicate_node"), info.id,
                     QStringLiteral("路线节点 id 重复：%1").arg(info.id));
            continue;
        }
        if (!node.value("lat").isDouble() || !node.value("lng").isDouble()) {
            addError(report, QStringLiteral("route.node_coord_type"), info.id,
                     QStringLiteral("节点 %1 必须提供数值型 lat 和 lng，不能留空或写成字符串")
                         .arg(info.id));
        } else if (info.lat_wgs84 < -90.0 || info.lat_wgs84 > 90.0 ||
            info.lng_wgs84 < -180.0 || info.lng_wgs84 > 180.0) {
            addError(report, QStringLiteral("route.node_coord_range"),
                     info.id,
                     QStringLiteral("节点 %1 坐标超出 WGS-84 范围"
                                    "（lat %2, lng %3）")
                         .arg(info.id)
                         .arg(info.lat_wgs84)
                         .arg(info.lng_wgs84));
        }
        if (node.contains("radius_m") && !node.value("radius_m").isDouble()) {
            addError(report, QStringLiteral("route.node_radius_type"), info.id,
                     QStringLiteral("节点 %1 的 radius_m 必须是数值").arg(info.id));
        } else if (info.radius_m <= 0.0) {
            addError(report, QStringLiteral("route.node_radius"), info.id,
                     QStringLiteral("节点 %1 触发半径必须为正数，当前 %2 m")
                         .arg(info.id)
                         .arg(info.radius_m));
        } else if (info.radius_m < kMinTriggerRadiusM) {
            addWarning(report, QStringLiteral("route.radius_too_small"),
                       info.id,
                       QStringLiteral("节点 %1 触发半径仅 %2 m（< %3 m），"
                                      "易受 GPS 漂移影响而漏触发")
                           .arg(info.id)
                           .arg(info.radius_m, 0, 'f', 0)
                           .arg(kMinTriggerRadiusM, 0, 'f', 0));
        }
        nodes.insert(info.id, info);
        node_order.push_back(info.id);
    }
    if (nodes.isEmpty()) {
        addError(report, QStringLiteral("route.no_nodes"),
                 QStringLiteral("route_graph"),
                 QStringLiteral("route_graph 没有任何节点，路线为空"));
    }

    /* ---- Route graph: edges, dead ends, reachability ---------------- */
    QHash<QString, QStringList> outgoing;
    QHash<QString, int> indegree;
    QHash<QString, int> outdegree;
    double route_length_m = 0.0;
    for (const QString& id : node_order) {
        indegree[id] = 0;
        outdegree[id] = 0;
    }
    // IDs may contain the arrow used in labels. Match exact endpoint pairs.
    using EdgeKey = std::pair<QString, QString>;
    QHash<EdgeKey, double> edge_lengths;
    double chord_sum_m = 0.0;
    bool repeated_edge = false;
    for (const QJsonValue& value : route_graph.value("edges").toArray()) {
        const QJsonObject edge = value.toObject();
        const QString from = edge.value("from").toString();
        const QString to = edge.value("to").toString();
        const QString subject = from + QStringLiteral(" -> ") + to;
        if (!nodes.contains(from) || !nodes.contains(to)) {
            addError(report, QStringLiteral("route.edge_unknown_node"),
                     subject,
                     QStringLiteral("路线边 %1 指向不存在的节点").arg(subject));
            continue;
        }
        if (from == to) {
            addError(report, QStringLiteral("route.edge_self_loop"), subject,
                     QStringLiteral("路线边 %1 是自环，行人无处可去")
                         .arg(subject));
            continue;
        }
        const EdgeKey key{from, to};
        if (edge_lengths.contains(key)) {
            repeated_edge = true;
            addWarning(report, QStringLiteral("route.edge_duplicate"), subject,
                       QStringLiteral("路线边 %1 重复定义，触发条件无法区分同起终点的边").arg(subject));
        } else {
            outgoing[from].push_back(to);
            indegree[to] += 1;
            outdegree[from] += 1;
        }
        const NodeInfo& a = nodes[from];
        const NodeInfo& b = nodes[to];
        const double straight_m =
            haversineMeters(a.lat_wgs84, a.lng_wgs84, b.lat_wgs84,
                            b.lng_wgs84);
        const auto points = score_route::edgeGeometry(
            {a.lat_wgs84, a.lng_wgs84}, {b.lat_wgs84, b.lng_wgs84},
            edge.value("polyline"));
        double geometry_m = 0.0;
        for (std::size_t i = 1; i < points.size(); ++i) {
            geometry_m += haversineMeters(points[i - 1].lat, points[i - 1].lng,
                                          points[i].lat, points[i].lng);
        }
        chord_sum_m += straight_m;
        const double declared_m = edge.value("distance_m").toDouble(0.0);
        if (edge.contains("distance_m") &&
            (!edge.value("distance_m").isDouble() || declared_m < 0.0)) {
            addError(report, QStringLiteral("route.edge_length_type"), subject,
                     QStringLiteral("边 %1 的 distance_m 必须是非负数；省略时按折线长度匹配").arg(subject));
        }
        if (geometry_m < 0.01) {
            addWarning(report, QStringLiteral("route.edge_degenerate"), subject,
                       QStringLiteral("边 %1 没有可匹配的折线段，无法触发路线进度").arg(subject));
        }
        const double length_m = declared_m > 0.0 ? declared_m : geometry_m;
        route_length_m += length_m;
        edge_lengths.insert(key, std::max(edge_lengths.value(key), length_m));
        if (declared_m > 0.0 && geometry_m > 0.0 &&
            qAbs(declared_m - geometry_m) / geometry_m > 0.35) {
            addWarning(report, QStringLiteral("route.edge_distance"),
                       subject,
                       QStringLiteral("边 %1 声明距离 %2 m 与预览路线长度 "
                                      "%3 m 相差过大，请核对 distance_m")
                           .arg(subject)
                           .arg(declared_m, 0, 'f', 0)
                           .arg(geometry_m, 0, 'f', 0));
        }
        if (straight_m > 0.0 && straight_m < a.radius_m + b.radius_m) {
            addWarning(report, QStringLiteral("route.fences_overlap"),
                       subject,
                       QStringLiteral("节点 %1 与 %2 的触发围栏重叠"
                                      "（相距 %3 m），触发顺序可能抖动")
                           .arg(from, to)
                           .arg(straight_m, 0, 'f', 0));
        }
    }
    if (nodes.size() > 1 && edge_lengths.isEmpty()) {
        addError(report, QStringLiteral("route.no_edges"),
                 QStringLiteral("route_graph"),
                 QStringLiteral("有 %1 个节点却没有任何路线边，"
                                "行人无法从起点走到终点")
                     .arg(nodes.size()));
    }

    QStringList entries;
    QStringList exits;
    for (const QString& id : node_order) {
        if (indegree[id] == 0 && outdegree[id] == 0 && nodes.size() > 1) {
            addError(report, QStringLiteral("route.isolated_node"), id,
                     QStringLiteral("节点 %1 是孤岛：没有任何边连接，"
                                    "行人永远走不到")
                         .arg(id));
        } else if (indegree[id] == 0) {
            entries.push_back(id);
        } else if (outdegree[id] == 0) {
            exits.push_back(id);
        }
        if (outdegree[id] > 1) {
            addIssue(report, LintSeverity::Info,
                     QStringLiteral("route.branch"), id,
                     QStringLiteral("节点 %1 是岔路口（%2 条出边），"
                                    "确认每条分支都有对应乐段/触发器")
                         .arg(id)
                         .arg(outdegree[id]));
        }
    }
    /* One entry and one exit is a walkable route; every extra exit
     * is a dead end a listener can be stranded in, every extra
     * entry a start the score never leads anyone to. */
    for (qsizetype i = 1; i < exits.size(); ++i) {
        addWarning(report, QStringLiteral("route.dead_end"), exits[i],
                   QStringLiteral("节点 %1 是死胡同：路线在此结束且无出边，"
                                  "走到这里的听众将无路可走")
                       .arg(exits[i]));
    }
    for (qsizetype i = 1; i < entries.size(); ++i) {
        addWarning(report, QStringLiteral("route.extra_entry"), entries[i],
                   QStringLiteral("节点 %1 是额外起点：没有任何边通向它，"
                                  "除非这是多角色分头路线")
                       .arg(entries[i]));
    }
    if (!entries.isEmpty() && nodes.size() > 1) {
        QSet<QString> reached;
        QQueue<QString> queue;
        for (const QString& entry : entries) {
            reached.insert(entry);
            queue.enqueue(entry);
        }
        while (!queue.isEmpty()) {
            const QString current = queue.dequeue();
            for (const QString& next : outgoing.value(current)) {
                if (!reached.contains(next)) {
                    reached.insert(next);
                    queue.enqueue(next);
                }
            }
        }
        for (const QString& id : node_order) {
            if (!reached.contains(id)) {
                addError(report, QStringLiteral("route.unreachable"), id,
                         QStringLiteral("节点 %1 从任何起点都走不到"
                                        "（路线断裂或成环孤岛）")
                             .arg(id));
            }
        }
    }
    // Mobile completion requires one directed chain, not merely a single
    // entry and exit. A detached cycle can also have zero entries/exits.
    bool linear = entries.size() == 1 && exits.size() == 1 && !repeated_edge &&
                  edge_lengths.size() == nodes.size() - 1;
    if (linear) {
        QString current = entries.first();
        for (qsizetype step = 0; step < edge_lengths.size(); ++step) {
            const auto next = outgoing.constFind(current);
            if (next == outgoing.cend() || next.value().size() != 1) {
                linear = false;
                break;
            }
            current = next.value().first();
        }
        linear = linear && current == exits.first();
    }
    if (!linear || chord_sum_m < 30.0) {
        addWarning(report, QStringLiteral("route.walk_unverified"), QStringLiteral("route_graph"),
                   !linear ? QStringLiteral("Walk 只能验证一条连通的单向链。此路线在结束时无法验证完走。")
                           : QStringLiteral("相邻节点直线距离之和不足 30 米，Walk 无法验证完走。请增加沿途节点或延长路线。"));
    }
    if (declared_distance_m > 0.0 && route_length_m > 0.0 &&
        qAbs(declared_distance_m - route_length_m) / route_length_m > 0.2) {
        addWarning(report, QStringLiteral("meta.total_distance"),
                   QStringLiteral("meta"),
                   QStringLiteral("meta.total_distance_m 为 %1 m，"
                                  "与路线边长之和 %2 m 相差过大")
                       .arg(declared_distance_m, 0, 'f', 0)
                       .arg(route_length_m, 0, 'f', 0));
    }

    /* ---- Music graph: segments -------------------------------------- */
    const QJsonObject music = root.value("music_graph").toObject();
    const QJsonObject segments = music.value("segments").toObject();
    if (segments.isEmpty()) {
        addError(report, QStringLiteral("music.no_segments"),
                 QStringLiteral("music_graph"),
                 QStringLiteral("music_graph.segments 为空，没有可播放乐段"));
    }
    QSet<QString> segment_ids;
    QHash<QString, QString> segment_loop_mode;
    const QJsonValue initial = music.value("initial_segment");
    const QString initial_segment = initial.toString();
    if (!initial.isUndefined() &&
        (initial_segment.isEmpty() || !segments.contains(initial_segment))) {
        addError(report, QStringLiteral("music.initial_segment"), initial_segment,
                 QStringLiteral("music_graph.initial_segment 必须精确指向一个已定义乐段"));
    }
    for (auto it = segments.begin(); it != segments.end(); ++it) {
        const QString id = it.key();
        const QJsonObject segment = it.value().toObject();
        segment_ids.insert(id);
        const QString loop_mode =
            segment.value("loop_mode").toString(QStringLiteral("loop"));
        segment_loop_mode[id] = loop_mode;
        const int bars = segment.value("bars").toInt(8);
        const QStringList stems = stringList(segment.value("stems"));
        const QStringList pool = stringList(segment.value("pool"));
        if (bars <= 0) {
            addError(report, QStringLiteral("music.segment_bars"), id,
                     QStringLiteral("乐段 %1 小节数必须为正数，当前 %2")
                         .arg(id)
                         .arg(bars));
        }
        if (stems.isEmpty() && pool.isEmpty()) {
            addError(report, QStringLiteral("music.segment_silent"), id,
                     QStringLiteral("乐段 %1 没有任何分轨或变奏池，"
                                    "走到这里将是静默")
                         .arg(id));
        }
        static const QSet<QString> kLoopModes = {
            QStringLiteral("loop"), QStringLiteral("random_variation"),
            QStringLiteral("play_once_then_outro")};
        if (!kLoopModes.contains(loop_mode)) {
            addError(report, QStringLiteral("music.loop_mode"), id,
                     QStringLiteral("乐段 %1 loop_mode 不合法：%2")
                         .arg(id, loop_mode));
        }
        const QJsonValue outro_value = segment.value("outro_segment");
        if (!outro_value.isUndefined()) {
            const QString outro = outro_value.toString();
            if (loop_mode != QStringLiteral("play_once_then_outro") ||
                outro.isEmpty() || outro == id || !segments.contains(outro)) {
                addError(report, QStringLiteral("music.outro_segment"), id,
                         QStringLiteral("乐段 %1 的 outro_segment 仅用于 play_once_then_outro，"
                                        "且必须指向另一个已定义乐段")
                             .arg(id));
            }
        }
        if (loop_mode == QStringLiteral("random_variation") &&
            pool.size() < 2) {
            addWarning(report, QStringLiteral("music.variation_pool"), id,
                       QStringLiteral("乐段 %1 是 random_variation 却只有 "
                                      "%2 个变奏，随机无从谈起")
                           .arg(id)
                           .arg(pool.size()));
        }
        /* Over-long monotonous loop: one pass already runs long and
         * there is no variation to relieve it. */
        const double seconds =
            bpm > 0.0 && bars > 0
                ? bars * beats_per_bar * 60.0 / bpm
                : 0.0;
        const bool looping = loop_mode !=
                             QStringLiteral("play_once_then_outro");
        if (looping && seconds > kLongLoopSeconds && pool.size() <= 1) {
            addWarning(report, QStringLiteral("music.long_loop"), id,
                       QStringLiteral("乐段 %1 单遍约 %2 秒（约 %3 m 步行）"
                                      "且无变奏池，属过长单调循环；"
                                      "考虑拆分乐段或增加变奏")
                           .arg(id)
                           .arg(seconds, 0, 'f', 0)
                           .arg(seconds * kReferenceSpeedMps, 0, 'f', 0));
        }
        if (segment.value("tail_ms").toInt(0) < 0 ||
            segment.value("pickup_beats").toInt(0) < 0) {
            addError(report, QStringLiteral("music.segment_timing"), id,
                     QStringLiteral("乐段 %1 tail_ms / pickup_beats "
                                    "不能为负数")
                         .arg(id));
        }
    }

    /* ---- Music graph: transitions, unclosed loops -------------------- */
    QHash<QString, int> segment_exit_counts;
    for (const QJsonValue& value : music.value("transitions").toArray()) {
        const QJsonObject transition = value.toObject();
        const QString from = transition.value("from").toString();
        const QString to = transition.value("to").toString();
        const QString subject = from + QStringLiteral(" -> ") + to;
        if (!segment_ids.contains(from) || !segment_ids.contains(to)) {
            addError(report, QStringLiteral("music.transition_unknown"),
                     subject,
                     QStringLiteral("乐段过渡 %1 指向不存在的乐段")
                         .arg(subject));
            continue;
        }
        if (from != to) ++segment_exit_counts[from];
        static const QSet<QString> kQuantize = {
            QStringLiteral("immediate"), QStringLiteral("next_beat"),
            QStringLiteral("next_bar"), QStringLiteral("next_phrase")};
        const QString quantize =
            transition.value("quantize").toString(QStringLiteral("next_bar"));
        if (!kQuantize.contains(quantize)) {
            addError(report, QStringLiteral("music.transition_quantize"),
                     subject,
                     QStringLiteral("过渡 %1 quantize 不合法：%2")
                         .arg(subject, quantize));
        }
        if (transition.value("crossfade_ms").toInt(150) < 0) {
            addError(report, QStringLiteral("music.transition_crossfade"),
                     subject,
                     QStringLiteral("过渡 %1 crossfade_ms 不能为负数")
                         .arg(subject));
        }
    }

    for (auto it = segments.begin(); it != segments.end(); ++it) {
        if (segment_loop_mode.value(it.key()) == QStringLiteral("play_once_then_outro") &&
            !it.value().toObject().contains(QStringLiteral("outro_segment")) &&
            segment_exit_counts.value(it.key()) > 1) {
            addWarning(report, QStringLiteral("music.outro_ambiguous"), it.key(),
                       QStringLiteral("单次乐段 %1 有多个出边；请指定 outro_segment，"
                                      "否则主体结束时不会自动切段")
                           .arg(it.key()));
        }
    }

    /* ---- Triggers ----------------------------------------------------- */
    QSet<QString> trigger_ids;
    QSet<QString> known_stems;
    QSet<QString> packaged_stems;
    for (const QString& stem : referencedAudioFiles(root)) {
        known_stems.insert(stem);
        const QString path = packageAudioPath(stem);
        if (!path.isEmpty()) packaged_stems.insert(path);
    }
    for (const QJsonValue& value : root.value("triggers").toArray()) {
        const QJsonObject trigger = value.toObject();
        const QString id = trigger.value("id").toString();
        const QString type = trigger.value("type").toString();
        if (id.isEmpty()) {
            addError(report, QStringLiteral("trigger.missing_id"),
                     QStringLiteral("triggers"),
                     QStringLiteral("存在 id 为空的触发器"));
        } else if (trigger_ids.contains(id)) {
            addError(report, QStringLiteral("trigger.duplicate_id"), id,
                     QStringLiteral("触发器 id 重复：%1").arg(id));
        }
        trigger_ids.insert(id);
        static const QSet<QString> kTriggerTypes = {
            QStringLiteral("zone_enter"), QStringLiteral("zone_exit"),
            QStringLiteral("rtpc_continuous"),
            QStringLiteral("multiplayer_rendezvous"),
            QStringLiteral("route_progress")};
        if (!kTriggerTypes.contains(type)) {
            addError(report, QStringLiteral("trigger.type"), id,
                     QStringLiteral("触发器 %1 type 不合法：%2")
                         .arg(id, type));
        }
        const QJsonValue conditions = trigger.value("conditions");
        if (!conditions.isUndefined() && !conditions.isNull() &&
            !conditions.isObject()) {
            addError(report, QStringLiteral("trigger.conditions"), id,
                     QStringLiteral("触发器 %1 的 conditions 必须是对象")
                         .arg(id));
        }
        if (type == QStringLiteral("route_progress") &&
            (!conditions.isObject() ||
             !conditions.toObject().value("progress_m").isArray())) {
            addError(report, QStringLiteral("trigger.progress_range"), id,
                     QStringLiteral("route_progress 触发器必须声明 conditions.progress_m 范围"));
        }
        if (conditions.isObject()) {
            const QJsonObject predicates = conditions.toObject();
            const QJsonValue progress = predicates.value("progress_m");
            if (!progress.isUndefined() &&
                (!progress.isArray() || progress.toArray().size() != 2 ||
                 progress.toArray()[0].toDouble(-1.0) < 0.0 ||
                 progress.toArray()[1].toDouble(-1.0) <
                     progress.toArray()[0].toDouble(-1.0))) {
                addError(report, QStringLiteral("trigger.progress_range"), id,
                         QStringLiteral("触发器 %1 的 progress_m 必须是非负的 [起点, 终点] 范围")
                             .arg(id));
            }
            const QJsonValue edge = predicates.value("edge");
            if (!edge.isUndefined() &&
                (!edge.isObject() || edge.toObject().value("from").toString().isEmpty() ||
                 edge.toObject().value("to").toString().isEmpty())) {
                addError(report, QStringLiteral("trigger.edge"), id,
                         QStringLiteral("触发器 %1 的 edge 必须包含 from 和 to")
                             .arg(id));
            } else if (edge.isObject()) {
                const auto edge_object = edge.toObject();
                const EdgeKey key{edge_object.value("from").toString(), edge_object.value("to").toString()};
                const QString label = key.first + QStringLiteral(" -> ") + key.second;
                const auto length = edge_lengths.constFind(key);
                if (length == edge_lengths.cend()) {
                    addError(report, QStringLiteral("trigger.edge_unknown"), id,
                             QStringLiteral("触发器 %1 条件引用不存在的路线边 %2").arg(id, label));
                } else if (progress.toArray().size() == 2 &&
                           progress.toArray().first().toDouble(-1.0) > length.value() + 0.01) {
                    addWarning(report, QStringLiteral("trigger.progress_unreachable"), id,
                               QStringLiteral("触发器 %1 的进度起点超出边 %2 的长度（%3 m），行走时无法触发")
                                   .arg(id, label).arg(length.value(), 0, 'f', 2));
                }
            }
            const QJsonValue speed = predicates.value("speed_mps");
            if (!speed.isUndefined() &&
                (!speed.isArray() || speed.toArray().size() != 2 ||
                 speed.toArray()[0].toDouble(-1.0) < 0.0 ||
                 speed.toArray()[1].toDouble(-1.0) < speed.toArray()[0].toDouble(-1.0))) {
                addError(report, QStringLiteral("trigger.speed_range"), id,
                         QStringLiteral("触发器 %1 的 speed_mps 必须为非负 [最小, 最大] 范围")
                             .arg(id));
            }
            const QJsonValue direction = predicates.value("direction");
            if (!direction.isUndefined() && direction.toString() != QStringLiteral("any") &&
                direction.toString() != QStringLiteral("forward") &&
                direction.toString() != QStringLiteral("reverse")) {
                addError(report, QStringLiteral("trigger.direction"), id,
                         QStringLiteral("触发器 %1 的 direction 仅支持 any/forward/reverse").arg(id));
            }
            const QJsonValue dwell = predicates.value("stationary_ms");
            const double dwell_ms = dwell.toDouble(-1.0);
            if (!dwell.isUndefined() &&
                (!(dwell_ms >= 0.0 && dwell_ms <= 86400000.0) ||
                 dwell_ms != static_cast<qint64>(dwell_ms))) {
                addError(report, QStringLiteral("trigger.stationary_duration"), id,
                         QStringLiteral("触发器 %1 的 stationary_ms 必须是 0 至 86400000 的整数").arg(id));
            }
            if (!dwell.isUndefined() && type != QStringLiteral("zone_enter") &&
                type != QStringLiteral("route_progress")) {
                addError(report, QStringLiteral("trigger.stationary_type"), id,
                         QStringLiteral("触发器 %1 的驻足条件仅支持 zone_enter 和 route_progress").arg(id));
            }
            const QJsonValue stationary_speed = predicates.value("stationary_speed_mps");
            if (!stationary_speed.isUndefined() &&
                (!stationary_speed.isDouble() || stationary_speed.toDouble(-1.0) < 0.0 || dwell_ms <= 0.0)) {
                addError(report, QStringLiteral("trigger.stationary_speed"), id,
                         QStringLiteral("触发器 %1 的 stationary_speed_mps 必须是非负数，并搭配正数 stationary_ms")
                             .arg(id));
            }
            const QJsonValue phases = predicates.value("sun_phase");
            if (!phases.isUndefined()) {
                static const QSet<QString> allowed_phases = {
                    QStringLiteral("any"), QStringLiteral("night"),
                    QStringLiteral("dawn"), QStringLiteral("day"),
                    QStringLiteral("dusk")};
                bool valid = phases.isArray() && !phases.toArray().isEmpty();
                for (const QJsonValue& value : phases.toArray())
                    valid = valid && value.isString() &&
                            allowed_phases.contains(value.toString());
                if (!valid) addError(report, QStringLiteral("trigger.sun_phase"), id,
                    QStringLiteral("触发器 %1 的 sun_phase 仅支持 night/dawn/day/dusk/any 数组")
                        .arg(id));
            }
            const QJsonValue weather = predicates.value("weather");
            if (!weather.isUndefined()) {
                static const QSet<QString> allowed_weather = {
                    QStringLiteral("any"), QStringLiteral("unknown"),
                    QStringLiteral("clear"), QStringLiteral("cloudy"),
                    QStringLiteral("overcast"), QStringLiteral("rain"),
                    QStringLiteral("snow"), QStringLiteral("fog"),
                    QStringLiteral("thunderstorm")};
                bool valid = weather.isArray() && !weather.toArray().isEmpty();
                for (const QJsonValue& value : weather.toArray())
                    valid = valid && value.isString() &&
                            allowed_weather.contains(value.toString());
                if (!valid) addError(report, QStringLiteral("trigger.weather"), id,
                    QStringLiteral("触发器 %1 的 weather 必须是支持值组成的非空数组")
                        .arg(id));
            }
            static const QSet<QString> allowed_conditions = {
                QStringLiteral("edge"), QStringLiteral("progress_m"),
                QStringLiteral("direction"), QStringLiteral("weather"),
                QStringLiteral("sun_phase"), QStringLiteral("speed_mps"),
                QStringLiteral("stationary_ms"), QStringLiteral("stationary_speed_mps")};
            for (auto it = predicates.begin(); it != predicates.end(); ++it) {
                if (!allowed_conditions.contains(it.key()))
                    addWarning(report, QStringLiteral("trigger.unknown_condition"), id,
                               QStringLiteral("触发器 %1 条件 %2 未被执行")
                                   .arg(id, it.key()));
            }
        }
        const QString target = trigger.value("target_node").toString();
        if (!target.isEmpty() && !nodes.contains(target)) {
            addError(report, QStringLiteral("trigger.unknown_node"), id,
                     QStringLiteral("触发器 %1 指向不存在的节点 %2")
                         .arg(id, target));
        }
        if ((type == QStringLiteral("zone_enter") ||
             type == QStringLiteral("zone_exit") ||
             type == QStringLiteral("multiplayer_rendezvous")) &&
            target.isEmpty()) {
            addError(report, QStringLiteral("trigger.missing_node"), id,
                     QStringLiteral("触发器 %1（%2）缺少 target_node")
                         .arg(id, type));
        }
        const double hysteresis_m =
            trigger.value("hysteresis_m").toDouble(8.0);
        if (hysteresis_m < 0.0) {
            addError(report, QStringLiteral("trigger.hysteresis"), id,
                     QStringLiteral("触发器 %1 hysteresis_m 不能为负数")
                         .arg(id));
        } else if (nodes.contains(target) &&
                   hysteresis_m >= nodes[target].radius_m) {
            addWarning(report, QStringLiteral("trigger.hysteresis_wide"),
                       id,
                       QStringLiteral("触发器 %1 迟滞 %2 m 不小于节点 %3 "
                                      "半径 %4 m，离开判定将被过度推迟")
                           .arg(id)
                           .arg(hysteresis_m, 0, 'f', 0)
                           .arg(target)
                           .arg(nodes[target].radius_m, 0, 'f', 0));
        }
        const auto check_action = [&](const QJsonObject& action) {
            const QString cmd = action.value("cmd").toString();
            if (cmd == QStringLiteral("goto_segment")) {
                const QString segment = action.value("segment").toString();
                if (!segment_ids.contains(segment)) {
                    addError(report,
                             QStringLiteral("trigger.unknown_segment"), id,
                             QStringLiteral("触发器 %1 跳向不存在的乐段 %2")
                                 .arg(id, segment));
                }
            } else if (cmd == QStringLiteral("set_stem_gain")) {
                const QString stem = action.value("stem").toString();
                if (!packaged_stems.contains(packageAudioPath(stem))) {
                    addWarning(report, QStringLiteral("trigger.unknown_stem"), id,
                               QStringLiteral("触发器 %1 的分轨引用「%2」无法解析；请填写含扩展名的完整相对路径")
                                   .arg(id, stem));
                } else if (!known_stems.contains(stem)) {
                    addWarning(report, QStringLiteral("trigger.preview_stem_path"), id,
                               QStringLiteral("触发器 %1 的分轨「%2」仅在包内路径归一化后匹配；请与乐段中的引用写法一致")
                                   .arg(id, stem));
                }
            } else if (cmd != QStringLiteral("set_reverb_wet") &&
                       !cmd.isEmpty()) {
                addWarning(report, QStringLiteral("trigger.unknown_cmd"),
                           id,
                           QStringLiteral("触发器 %1 动作 cmd 未知：%2")
                               .arg(id, cmd));
            }
            if (action.value("ramp_ms").toInt(0) < 0) {
                addError(report, QStringLiteral("trigger.ramp"), id,
                         QStringLiteral("触发器 %1 ramp_ms 不能为负数")
                             .arg(id));
            }
        };
        for (const QJsonValue& action : trigger.value("actions").toArray()) {
            check_action(action.toObject());
        }
        if (trigger.contains("action")) {
            check_action(trigger.value("action").toObject());
        }
        if (type == QStringLiteral("rtpc_continuous")) {
            if (trigger.value("source").toString() != QStringLiteral("peer_distance_m")) {
                addWarning(report, QStringLiteral("trigger.rtpc_source"), id,
                           QStringLiteral("触发器 %1 的 RTPC 只支持 peer_distance_m 数据源")
                               .arg(id));
            }
            const QJsonArray range = trigger.value("range").toArray();
            if (range.size() >= 2 &&
                range[0].toDouble() <= range[1].toDouble()) {
                addWarning(report, QStringLiteral("trigger.rtpc_range"),
                           id,
                           QStringLiteral("触发器 %1 RTPC range 应为"
                                          " [远, 近] 且远 > 近，当前 [%2, %3]")
                               .arg(id)
                               .arg(range[0].toDouble())
                               .arg(range[1].toDouble()));
            }
        }
    }

    /* A looping segment with no transition out and no goto_segment
     * trigger anywhere can never be left: the loop never closes
     * into the rest of the work. */
    bool any_goto = false;
    for (const QJsonValue& value : root.value("triggers").toArray()) {
        for (const QJsonValue& action :
             value.toObject().value("actions").toArray()) {
            if (action.toObject().value("cmd").toString() ==
                QStringLiteral("goto_segment")) {
                any_goto = true;
            }
        }
    }
    if (segment_ids.size() > 1) {
        for (const QString& id : segment_ids) {
            const bool looping =
                segment_loop_mode.value(id) !=
                QStringLiteral("play_once_then_outro");
            if (looping && !segment_exit_counts.contains(id) && !any_goto) {
                addWarning(report, QStringLiteral("music.unclosed_loop"),
                           id,
                           QStringLiteral("乐段 %1 是循环乐段却没有任何"
                                          "出边过渡或 goto_segment 触发器，"
                                          "一旦进入将永远循环（未闭合循环）")
                               .arg(id));
            }
        }
    }

    /* ---- Echo slots --------------------------------------------------- */
    for (const QJsonValue& value : root.value("echo_slots").toArray()) {
        const QJsonObject slot = value.toObject();
        const QString node_id = slot.value("node_id").toString();
        if (!nodes.contains(node_id)) {
            addError(report, QStringLiteral("echo.unknown_node"), node_id,
                     QStringLiteral("Echo 槽位指向不存在的节点 %1")
                         .arg(node_id));
        }
        const double probability = slot.value("probability").toDouble(0.6);
        if (probability < 0.0 || probability > 1.0) {
            addError(report, QStringLiteral("echo.probability"), node_id,
                     QStringLiteral("Echo 槽位 %1 probability 须在 "
                                    "[0, 1]，当前 %2")
                         .arg(node_id)
                         .arg(probability));
        }
        if (slot.value("max_duration_s").toInt(8) <= 0 ||
            slot.value("max_concurrent").toInt(1) <= 0) {
            addError(report, QStringLiteral("echo.limits"), node_id,
                     QStringLiteral("Echo 槽位 %1 max_duration_s / "
                                    "max_concurrent 必须为正数")
                         .arg(node_id));
        }
    }

    /* ---- Referenced audio files --------------------------------------- */
    QHash<QString, QString> package_path_owner;
    for (const QString& stem : referencedAudioFiles(root)) {
        const QString package_path = packageAudioPath(stem);
        if (package_path.isEmpty()) {
            addError(report, QStringLiteral("audio.unsafe_path"), stem,
                     QStringLiteral("分轨路径不安全（绝对路径 / .. / "
                                    "反斜杠）：%1")
                         .arg(stem));
            continue;
        }
        const QString suffix = QFileInfo(stem).suffix().toLower();
        if (suffix != QStringLiteral("ogg") &&
            suffix != QStringLiteral("wav")) {
            addError(report, QStringLiteral("audio.format"), stem,
                     QStringLiteral("分轨 %1 格式须为 .ogg 或 .wav"
                                    "（SPEC 铁律 4.3），请先转码")
                         .arg(stem));
        }
        if (package_path_owner.contains(package_path) &&
            package_path_owner[package_path] != stem) {
            addError(report, QStringLiteral("audio.package_collision"),
                     stem,
                     QStringLiteral("分轨 %1 与 %2 打包后同名 %3，"
                                    "请改名或分目录")
                         .arg(stem, package_path_owner[package_path],
                              package_path));
        }
        package_path_owner[package_path] = stem;
        const QString resolved = resolveAudioFile(score_dir, stem);
        if (resolved.isEmpty()) {
            addError(report, QStringLiteral("audio.missing_stem"), stem,
                     QStringLiteral("缺失分轨文件：%1（应在 %2 或乐谱"
                                    "同目录下）")
                         .arg(stem,
                              QDir(score_dir).filePath(package_path)));
        } else if (QFileInfo(resolved).size() == 0) {
            addError(report, QStringLiteral("audio.empty_stem"), stem,
                     QStringLiteral("分轨文件为空（0 字节）：%1").arg(stem));
        }
    }

    /* Errors first, then warnings, then info; stable within a level
     * so the panel reads in check order. */
    std::stable_sort(report.issues.begin(), report.issues.end(),
                     [](const LintIssue& a, const LintIssue& b) {
                         return static_cast<int>(a.severity) <
                                static_cast<int>(b.severity);
                     });
    return report;
}
