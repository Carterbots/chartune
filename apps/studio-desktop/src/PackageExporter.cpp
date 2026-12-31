#include "PackageExporter.h"

#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QDirIterator>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QSet>
#include <QTemporaryDir>
#include <QTemporaryFile>
#include <QtEndian>

#include <algorithm>
#include <array>
#include <utility>

#include "ctune_api.h"

namespace {

/* Mirrors the libctune reader's limits (package.cpp) so export
 * fails with a clear message instead of producing a package the
 * reader would reject: no ZIP64, at most 4096 entries. */
constexpr int kMaxEntries = 4096;
constexpr qint64 kMaxEntryBytes = qint64{512} << 20; /* 512 MiB */
constexpr qint64 kMaxPackageBytes = qint64{1} << 30; /* 1 GiB */
constexpr qint64 kChunkBytes = qint64{1} << 20;

struct Entry {
    QString package_path;  /* forward-slash path inside the ZIP */
    QString source_path;   /* on-disk file, empty for inline data */
    QByteArray inline_data;
    qint64 size = 0;
    quint32 crc32 = 0;
    QString sha256_hex;
    quint32 local_offset = 0;
};

quint32 crc32Update(quint32 crc, const char* data, qsizetype size) {
    static const std::array<quint32, 256> table = [] {
        std::array<quint32, 256> t{};
        for (quint32 i = 0; i < 256; ++i) {
            quint32 c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            }
            t[i] = c;
        }
        return t;
    }();
    crc = ~crc;
    for (qsizetype i = 0; i < size; ++i) {
        crc = table[(crc ^ static_cast<quint8>(data[i])) & 0xFF] ^ (crc >> 8);
    }
    return ~crc;
}

/* First pass over an entry: size, CRC-32 and SHA-256, streamed so
 * large stems are never held in memory. */
bool measureEntry(Entry& entry, QString& error) {
    QCryptographicHash sha(QCryptographicHash::Sha256);
    quint32 crc = 0;
    qint64 total = 0;
    if (!entry.source_path.isEmpty()) {
        QFile file(entry.source_path);
        if (!file.open(QIODevice::ReadOnly)) {
            error = QStringLiteral("无法读取文件：%1").arg(entry.source_path);
            return false;
        }
        while (!file.atEnd()) {
            const QByteArray chunk = file.read(kChunkBytes);
            if (chunk.isEmpty() && file.error() != QFile::NoError) {
                error = QStringLiteral("读取文件失败：%1（%2）")
                            .arg(entry.source_path, file.errorString());
                return false;
            }
            sha.addData(chunk);
            crc = crc32Update(crc, chunk.constData(), chunk.size());
            total += chunk.size();
        }
    } else {
        sha.addData(entry.inline_data);
        crc = crc32Update(crc, entry.inline_data.constData(),
                          entry.inline_data.size());
        total = entry.inline_data.size();
    }
    entry.size = total;
    entry.crc32 = crc;
    entry.sha256_hex = QString::fromLatin1(sha.result().toHex());
    return true;
}

bool writeAll(QIODevice& device, const QByteArray& bytes, QString& error) {
    if (device.write(bytes) != bytes.size()) {
        error = QStringLiteral("写入 .ctune 失败：%1").arg(device.errorString());
        return false;
    }
    return true;
}

void appendU16(QByteArray& out, quint16 value) {
    char buffer[2];
    qToLittleEndian(value, buffer);
    out.append(buffer, 2);
}

void appendU32(QByteArray& out, quint32 value) {
    char buffer[4];
    qToLittleEndian(value, buffer);
    out.append(buffer, 4);
}

/* DOS date/time fields for ZIP headers, from a UTC timestamp. */
void dosDateTime(qint64 timestamp_utc_ms, quint16& dos_date,
                 quint16& dos_time) {
    const QDateTime moment =
        QDateTime::fromMSecsSinceEpoch(timestamp_utc_ms, Qt::UTC);
    const int year = qBound(1980, moment.date().year(), 2107);
    dos_date = static_cast<quint16>(((year - 1980) << 9) |
                                    (moment.date().month() << 5) |
                                    moment.date().day());
    dos_time = static_cast<quint16>((moment.time().hour() << 11) |
                                    (moment.time().minute() << 5) |
                                    (moment.time().second() / 2));
}

bool writeEntryData(QIODevice& device, const Entry& entry, QString& error) {
    if (entry.source_path.isEmpty()) {
        return writeAll(device, entry.inline_data, error);
    }
    QFile file(entry.source_path);
    if (!file.open(QIODevice::ReadOnly)) {
        error = QStringLiteral("无法读取文件：%1").arg(entry.source_path);
        return false;
    }
    qint64 copied = 0;
    while (!file.atEnd()) {
        const QByteArray chunk = file.read(kChunkBytes);
        if (chunk.isEmpty() && file.error() != QFile::NoError) {
            error = QStringLiteral("读取文件失败：%1（%2）")
                        .arg(entry.source_path, file.errorString());
            return false;
        }
        if (!writeAll(device, chunk, error)) return false;
        copied += chunk.size();
    }
    if (copied != entry.size) {
        error = QStringLiteral("文件在打包期间发生变化：%1，"
                               "请重新导出")
                    .arg(entry.source_path);
        return false;
    }
    return true;
}

/* Write the stored-method ZIP: local headers + data, then the
 * central directory libctune's reader walks. */
bool writeZip(QIODevice& out, QVector<Entry>& entries,
              qint64 timestamp_utc_ms, QString& error) {
    quint16 dos_date = 0;
    quint16 dos_time = 0;
    dosDateTime(timestamp_utc_ms, dos_date, dos_time);
    qint64 offset = 0;
    for (Entry& entry : entries) {
        const QByteArray name = entry.package_path.toUtf8();
        entry.local_offset = static_cast<quint32>(offset);
        QByteArray header;
        appendU32(header, 0x04034b50u); /* local file header */
        appendU16(header, 20);          /* version needed */
        appendU16(header, 0x0800);      /* UTF-8 file names */
        appendU16(header, 0);           /* stored, no compression */
        appendU16(header, dos_time);
        appendU16(header, dos_date);
        appendU32(header, entry.crc32);
        appendU32(header, static_cast<quint32>(entry.size));
        appendU32(header, static_cast<quint32>(entry.size));
        appendU16(header, static_cast<quint16>(name.size()));
        appendU16(header, 0); /* no extra field */
        header.append(name);
        if (!writeAll(out, header, error)) return false;
        if (!writeEntryData(out, entry, error)) return false;
        offset += header.size() + entry.size;
    }

    const qint64 central_offset = offset;
    for (const Entry& entry : entries) {
        const QByteArray name = entry.package_path.toUtf8();
        QByteArray header;
        appendU32(header, 0x02014b50u); /* central directory header */
        appendU16(header, static_cast<quint16>((3 << 8) | 20));
        appendU16(header, 20);
        appendU16(header, 0x0800);
        appendU16(header, 0);
        appendU16(header, dos_time);
        appendU16(header, dos_date);
        appendU32(header, entry.crc32);
        appendU32(header, static_cast<quint32>(entry.size));
        appendU32(header, static_cast<quint32>(entry.size));
        appendU16(header, static_cast<quint16>(name.size()));
        appendU16(header, 0); /* extra */
        appendU16(header, 0); /* comment */
        appendU16(header, 0); /* disk number */
        appendU16(header, 0); /* internal attributes */
        /* Regular file, 0644; never a symlink (reader rejects them). */
        appendU32(header, static_cast<quint32>(0100644u) << 16);
        appendU32(header, entry.local_offset);
        header.append(name);
        if (!writeAll(out, header, error)) return false;
        offset += header.size();
    }

    QByteArray end;
    appendU32(end, 0x06054b50u); /* end of central directory */
    appendU16(end, 0);
    appendU16(end, 0);
    appendU16(end, static_cast<quint16>(entries.size()));
    appendU16(end, static_cast<quint16>(entries.size()));
    appendU32(end, static_cast<quint32>(offset - central_offset));
    appendU32(end, static_cast<quint32>(central_offset));
    appendU16(end, 0); /* no archive comment */
    return writeAll(out, end, error);
}

/* Collect cover.webp and the optional presets/ + map_snapshot/
 * trees beside score.json (docs/ctune-format.md §3.3). Symlinks are refused
 * rather than silently followed or dropped. */
bool collectOptionalEntries(const QString& score_dir,
                            QVector<Entry>& entries, QString& error) {
    const QDir dir(score_dir);
    const QString cover = dir.filePath(QStringLiteral("cover.webp"));
    if (QFileInfo::exists(cover)) {
        if (QFileInfo(cover).isSymLink()) {
            error = QStringLiteral("cover.webp 是符号链接，拒绝打包");
            return false;
        }
        entries.push_back({QStringLiteral("cover.webp"), cover});
    }
    for (const QString& tree :
         {QStringLiteral("presets"), QStringLiteral("map_snapshot")}) {
        const QString root = dir.filePath(tree);
        if (!QFileInfo(root).isDir()) continue;
        QDirIterator it(root, QDir::Files | QDir::Hidden,
                        QDirIterator::Subdirectories);
        while (it.hasNext()) {
            const QString path = it.next();
            const QFileInfo info(path);
            if (info.isSymLink()) {
                error = QStringLiteral("%1 是符号链接，拒绝打包").arg(path);
                return false;
            }
            const QString relative = dir.relativeFilePath(path);
            if (relative.contains(QStringLiteral("..")) ||
                relative.contains('\\')) {
                error = QStringLiteral("不安全的打包路径：%1").arg(relative);
                return false;
            }
            entries.push_back({relative, path});
        }
    }
    return true;
}

QByteArray buildManifest(const QJsonObject& root, const QString& version,
                         const QString& author, qint64 created_at_ms,
                         int audio_file_count) {
    const QJsonObject meta = root.value("meta").toObject();
    QJsonObject manifest;
    manifest["id"] = meta.value("id").toString();
    manifest["title"] = meta.value("title").toString();
    if (!meta.value("title_en").toString().isEmpty()) {
        manifest["title_en"] = meta.value("title_en").toString();
    }
    manifest["version"] = version;
    manifest["schema_version"] =
        root.value("schema_version").toString(QStringLiteral("1.0.0"));
    manifest["author"] = author;
    manifest["mode"] =
        meta.value("mode").toString(QStringLiteral("site_specific"));
    manifest["coord_system"] = QStringLiteral("WGS84");
    manifest["score"] = QStringLiteral("score.json");
    manifest["created_at_ms"] = created_at_ms;
    manifest["created_by"] = QStringLiteral("chartune Studio");
    manifest["audio_file_count"] = audio_file_count;
    if (meta.contains("total_distance_m")) {
        manifest["total_distance_m"] = meta.value("total_distance_m");
    }
    if (meta.contains("bpm")) manifest["bpm"] = meta.value("bpm");
    if (meta.contains("players")) manifest["players"] = meta.value("players");
    if (meta.contains("recommended_time")) {
        manifest["recommended_time"] = meta.value("recommended_time");
    }
    if (meta.contains("key")) manifest["key"] = meta.value("key");
    return QJsonDocument(manifest).toJson(QJsonDocument::Indented);
}

} // namespace

ExportResult PackageExporter::exportPackage(const QString& score_path,
                                            const QString& output_path,
                                            const QByteArray& expected_score_bytes,
                                            const QString& version,
                                            const QString& author) {
    ExportResult result;
    result.package_path = output_path;

    QFile score_file(score_path);
    if (!score_file.open(QIODevice::ReadOnly)) {
        result.error =
            QStringLiteral("无法读取乐谱文件：%1").arg(score_path);
        return result;
    }
    const QByteArray score_bytes = score_file.readAll();
    if (score_file.error() != QFileDevice::NoError || score_bytes != expected_score_bytes) {
        result.error = QStringLiteral("无法读取当前版本的乐谱；请重新打开后再导出");
        return result;
    }
    QJsonParseError parse_error;
    const QJsonDocument document =
        QJsonDocument::fromJson(score_bytes, &parse_error);
    if (!document.isObject()) {
        result.error = QStringLiteral("score.json 解析失败：%1")
                           .arg(parse_error.errorString());
        return result;
    }
    const QJsonObject root = document.object();
    const QString score_dir = QFileInfo(score_path).absolutePath();

    /* Gate on Lint: missing stems, dead routes and friends must be
     * fixed in Studio, not shipped to Walk. */
    result.lint = ScoreLint::lintScore(root, score_dir);
    if (result.lint.hasErrors()) {
        result.error = QStringLiteral("体检未通过（%1 个错误），已取消导出：%2")
                           .arg(result.lint.errorCount())
                           .arg(result.lint.firstError());
        return result;
    }

    const QJsonObject meta = root.value("meta").toObject();
    const QString package_version =
        !version.isEmpty()
            ? version
            : meta.value("version").toString(QStringLiteral("1.0.0"));
    QString package_author = author;
    if (package_author.isEmpty()) {
        package_author = meta.value("author").toString(
            meta.value("creator").toString());
    }
    const qint64 created_at_ms = QDateTime::currentMSecsSinceEpoch();

    QVector<Entry> entries;
    QSet<QString> package_paths;
    const auto add_entry = [&entries, &package_paths](Entry entry,
                                                      QString& error) {
        if (package_paths.contains(entry.package_path)) {
            error = QStringLiteral("打包路径重复：%1").arg(entry.package_path);
            return false;
        }
        package_paths.insert(entry.package_path);
        entries.push_back(std::move(entry));
        return true;
    };

    const QStringList stems = ScoreLint::referencedAudioFiles(root);
    for (const QString& stem : stems) {
        Entry entry;
        entry.package_path = ScoreLint::packageAudioPath(stem);
        entry.source_path = ScoreLint::resolveAudioFile(score_dir, stem);
        if (!add_entry(std::move(entry), result.error)) return result;
    }
    result.audio_file_count = static_cast<int>(stems.size());

    QVector<Entry> optional;
    if (!collectOptionalEntries(score_dir, optional, result.error)) {
        return result;
    }
    for (Entry& entry : optional) {
        if (!add_entry(std::move(entry), result.error)) return result;
    }

    Entry score_entry;
    score_entry.package_path = QStringLiteral("score.json");
    score_entry.inline_data = score_bytes;
    if (!add_entry(std::move(score_entry), result.error)) return result;

    Entry manifest_entry;
    manifest_entry.package_path = QStringLiteral("manifest.json");
    manifest_entry.inline_data =
        buildManifest(root, package_version, package_author, created_at_ms,
                      result.audio_file_count);
    if (!add_entry(std::move(manifest_entry), result.error)) return result;

    /* Measure everything before writing the checksum file, which
     * lists every other entry ("<sha256>  <path>" per line, the
     * format libctune's reader parses). */
    qint64 total_bytes = 0;
    for (Entry& entry : entries) {
        if (!measureEntry(entry, result.error)) return result;
        if (entry.size > kMaxEntryBytes) {
            result.error = QStringLiteral("文件 %1 超过单文件上限 512 MiB，"
                                          "无法打包")
                               .arg(entry.package_path);
            return result;
        }
        total_bytes += entry.size;
    }
    QVector<Entry> sorted = entries;
    std::sort(sorted.begin(), sorted.end(),
              [](const Entry& a, const Entry& b) {
                  return a.package_path < b.package_path;
              });
    QByteArray checksum_text;
    for (const Entry& entry : sorted) {
        checksum_text.append(entry.sha256_hex.toLatin1());
        checksum_text.append("  ");
        checksum_text.append(entry.package_path.toUtf8());
        checksum_text.append('\n');
    }
    Entry checksum_entry;
    checksum_entry.package_path = QStringLiteral("checksum.sha256");
    checksum_entry.inline_data = checksum_text;
    if (!measureEntry(checksum_entry, result.error)) return result;
    total_bytes += checksum_entry.size;
    entries.push_back(std::move(checksum_entry));

    if (entries.size() > kMaxEntries) {
        result.error = QStringLiteral("包内文件数 %1 超过上限 %2")
                           .arg(entries.size())
                           .arg(kMaxEntries);
        return result;
    }
    if (total_bytes > kMaxPackageBytes) {
        result.error = QStringLiteral("包总大小超过 1 GiB 上限，无法导出");
        return result;
    }
    /* Deterministic entry order in the archive itself. */
    std::sort(entries.begin(), entries.end(),
              [](const Entry& a, const Entry& b) {
                  return a.package_path < b.package_path;
              });

    const QString output_dir = QFileInfo(output_path).absolutePath();
    if (!QDir().mkpath(output_dir)) {
        result.error =
            QStringLiteral("无法创建导出目录：%1").arg(output_dir);
        return result;
    }
    QTemporaryFile staged(QDir(output_dir).filePath(QStringLiteral(".ctune-XXXXXX")));
    if (!staged.open()) {
        result.error = QStringLiteral("无法创建临时离线包：%1").arg(staged.errorString());
        return result;
    }
    if (!writeZip(staged, entries, created_at_ms, result.error)) return result;
    if (!staged.flush()) {
        result.error = QStringLiteral("临时离线包写入失败：%1").arg(staged.errorString());
        return result;
    }
    const QString staged_name = staged.fileName();
    const qint64 staged_size = staged.size();
    /* Close the writer before another reader opens the ZIP. This matters on
     * platforms that do not allow a second handle while the temporary file is
     * still open for writing. QTemporaryFile keeps the path until destruction. */
    staged.close();

    /* Load into a fresh, stopped engine before touching the destination.
     * ctune_load_package validates structure/checksums and decodes stems,
     * with the engine's detailed asset error available to the creator. */
    QTemporaryDir validation_dir;
    if (!validation_dir.isValid()) {
        result.error = QStringLiteral("无法创建临时目录以验证分轨解码");
        return result;
    }
    ctune_engine_t* validation_engine = ctune_create(48000, 2);
    if (!validation_engine) {
        result.error = QStringLiteral("无法初始化音频引擎以验证分轨解码");
        return result;
    }
    const QByteArray staged_path = staged_name.toUtf8();
    const QByteArray extracted_path = validation_dir.path().toUtf8();
    const int32_t loaded = ctune_load_package(
        validation_engine, staged_path.constData(), extracted_path.constData(),
        nullptr);
    QString detail;
    if (loaded != CTUNE_OK) {
        const int32_t detail_length = ctune_get_last_error(nullptr, 0);
        if (detail_length > 0) {
            QByteArray buffer(detail_length + 1, '\0');
            ctune_get_last_error(buffer.data(), buffer.size());
            detail = QString::fromUtf8(buffer.constData()).trimmed();
        }
    }
    ctune_stop(validation_engine);
    ctune_destroy(validation_engine);
    if (loaded != CTUNE_OK) {
        const bool audio_failure = loaded == CTUNE_ERR_ASSET_NOT_FOUND;
        const QString prefix = audio_failure
                                   ? QStringLiteral("导出包分轨解码失败")
                                   : QStringLiteral("导出包验证失败");
        result.error = detail.isEmpty()
                           ? QStringLiteral("%1（错误码 %2）").arg(prefix).arg(loaded)
                           : QStringLiteral("%1：%2").arg(prefix, detail);
        return result;
    }

    QFile staged_reader(staged_name);
    if (staged_size <= 0 || !staged_reader.open(QIODevice::ReadOnly) ||
        staged_reader.size() != staged_size) {
        result.error = QStringLiteral("无法读取已验证的临时导出包");
        return result;
    }
    QSaveFile out(output_path);
    if (!out.open(QIODevice::WriteOnly)) {
        result.error = QStringLiteral("无法保存导出包：%1").arg(output_path);
        return result;
    }
    for (qint64 remaining = staged_size; remaining > 0;) {
        const QByteArray chunk = staged_reader.read(std::min(remaining, kChunkBytes));
        if (chunk.isEmpty() || out.write(chunk) != chunk.size()) {
            out.cancelWriting();
            result.error = QStringLiteral("写入导出包失败：%1").arg(output_path);
            return result;
        }
        remaining -= chunk.size();
    }
    if (!out.commit()) {
        result.error = QStringLiteral("写入 %1 失败：%2").arg(output_path, out.errorString());
        return result;
    }

    result.ok = true;
    result.file_count = static_cast<int>(entries.size());
    result.package_bytes = QFileInfo(output_path).size();
    return result;
}
