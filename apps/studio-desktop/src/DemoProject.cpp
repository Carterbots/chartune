#include "DemoProject.h"

#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QTemporaryDir>
#include <QUuid>

#include "DemoStems.h"
#include "ScoreLint.h"

namespace demo_project {

bool create(const QString& parent_dir, QString& score_path, QString& error) {
    score_path.clear();
    error.clear();
    const QDir parent(parent_dir);
    if (parent_dir.isEmpty() || !parent.isAbsolute() || !parent.exists()) {
        error = QStringLiteral("请选择已有的本地文件夹");
        return false;
    }
    QFile resource(QStringLiteral(":/demo/score.json"));
    if (!resource.open(QIODevice::ReadOnly)) {
        error = QStringLiteral("无法读取内置样例乐谱");
        return false;
    }
    const auto document = QJsonDocument::fromJson(resource.readAll());
    if (!document.isObject() || resource.error() != QFileDevice::NoError) {
        error = QStringLiteral("内置样例乐谱格式无效");
        return false;
    }
    const auto id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    auto root = document.object();
    auto meta = root.value("meta").toObject();
    meta.insert("id", QStringLiteral("ct_demo_") + id);
    root.insert("meta", meta);

    // Write beside the destination. Only publish the directory once the
    // score and all three stems have been committed and linted together.
    QTemporaryDir staging(parent.filePath(QStringLiteral(".chartune-demo-XXXXXX")));
    if (!staging.isValid()) {
        error = QStringLiteral("无法创建样例暂存目录：%1").arg(staging.errorString());
        return false;
    }
    const QDir project(staging.path());
    if (!project.mkdir(QStringLiteral("audio"))) {
        error = QStringLiteral("无法创建样例分轨目录");
        return false;
    }
    if (!demo_stems::write(project.filePath(QStringLiteral("audio")), error)) return false;
    const auto bytes = QJsonDocument(root).toJson();
    QSaveFile score(project.filePath(QStringLiteral("score.json")));
    if (!score.open(QIODevice::WriteOnly) || score.write(bytes) != bytes.size() || !score.commit()) {
        error = QStringLiteral("无法保存样例乐谱：%1").arg(score.errorString());
        return false;
    }
    const auto report = ScoreLint::lintScore(root, project.absolutePath());
    if (report.hasErrors()) {
        error = QStringLiteral("样例体检失败：%1").arg(report.firstError());
        return false;
    }
    const QString target = parent.filePath(QStringLiteral("chartune-demo-") + id.left(8));
    if (!QDir().rename(staging.path(), target)) {
        error = QStringLiteral("无法保存样例目录，请检查写入权限或更换文件夹");
        return false;
    }
    staging.setAutoRemove(false);
    score_path = QDir(target).filePath(QStringLiteral("score.json"));
    return true;
}

} // namespace demo_project
