#pragma once

#include <QByteArray>
#include <QString>

#include "ScoreLint.h"

/* One-click .ctune package export (docs/architecture.md §4.2 "一键压缩转码导出
 * .ctune 本地文件", format in docs/ctune-format.md §3.3).
 *
 * The package is a ZIP container holding at its root manifest.json,
 * score.json, checksum.sha256 and audio/<stems>, plus cover.webp,
 * presets/ and map_snapshot/ copied from beside score.json when
 * present. It is written to exactly the contract libctune's package
 * reader verifies (core/libctune package.cpp): manifest id matches
 * score meta.id, coord_system is WGS-84, checksum.sha256 covers the
 * manifest, the score and every audio file (this exporter lists
 * every packaged file except checksum.sha256 itself, which cannot
 * hash itself), and every entry carries a correct CRC-32.
 *
 * Entries are stored uncompressed: the locked stack (SPEC section
 * 2) carries no ZIP or codec dependency, stems are already .ogg /
 * .wav (SPEC iron rule 4.3) and are copied byte for byte, and
 * libctune's reader accepts stored entries. No transcoding happens
 * here; Lint rejects stems that are not .ogg/.wav so the creator
 * transcodes in their DAW instead of shipping a package Walk
 * cannot decode.
 *
 * Export is refused while Lint reports errors. The finished file
 * is re-validated with ctune_load_package before success is
 * reported, and written atomically (QSaveFile), so a failed export
 * never leaves a half-written .ctune behind. */

struct ExportResult {
    bool ok = false;
    QString package_path;
    qint64 package_bytes = 0;
    int file_count = 0;       /* entries in the ZIP */
    int audio_file_count = 0; /* entries under audio/ */
    QString error;            /* empty when ok */
    LintReport lint;          /* report the export was gated on */
};

class PackageExporter {
public:
    /* Export the score at score_path to output_path (.ctune).
     * version overrides meta.version when non-empty; author
     * overrides meta.author / meta.creator when non-empty. */
    static ExportResult exportPackage(const QString& score_path,
                                      const QString& output_path,
                                      const QByteArray& expected_score_bytes,
                                      const QString& version = QString(),
                                      const QString& author = QString());
};
