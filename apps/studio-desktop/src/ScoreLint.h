#pragma once

#include <QJsonObject>
#include <QString>
#include <QStringList>
#include <QVector>

/* Automatic score health check ("自动体检", docs/architecture.md §4.2 Export &
 * Publish) plus the shared stem-reference helpers the .ctune
 * exporter uses, so Lint and export can never disagree about which
 * audio files a score needs or where they live on disk.
 *
 * Coordinates are WGS-84, distances meters, timestamps UTC
 * milliseconds (SPEC section 4). Lint never modifies the score; it
 * only reports. Errors block .ctune export, warnings and info do
 * not. */

enum class LintSeverity { Error, Warning, Info };

struct LintIssue {
    LintSeverity severity = LintSeverity::Info;
    /* Stable machine-readable rule id, e.g. "route.dead_end". */
    QString code;
    /* Node / segment / trigger / file the issue is about. */
    QString subject;
    /* Human-readable explanation for the creator (Chinese UI). */
    QString message;
};

struct LintReport {
    QVector<LintIssue> issues;

    int errorCount() const;
    int warningCount() const;
    int infoCount() const;
    bool hasErrors() const { return errorCount() > 0; }
    /* First error message, or empty when there are no errors. */
    QString firstError() const;
};

class ScoreLint {
public:
    /* Trigger radii below this are at the mercy of GPS drift
     * (docs/architecture.md §4.2: "<15m 易受 GPS 漂移影响"). */
    static constexpr double kMinTriggerRadiusM = 15.0;
    /* A single looping segment longer than this with at most one
     * variation reads as a monotonous loop to a walking listener. */
    static constexpr double kLongLoopSeconds = 120.0;
    /* Reference walking speed for distance estimates (docs/architecture.md §4.2). */
    static constexpr double kReferenceSpeedMps = 1.25;

    /* Read and lint a score.json file. Stems resolve against the
     * score's directory (audio/ sub-directory when present, the
     * same convention StudioController::openScore uses). */
    static LintReport lintScoreFile(const QString& score_path);

    /* Lint an already-parsed score document. */
    static LintReport lintScore(const QJsonObject& root,
                                const QString& score_dir);

    /* Every audio file the score references, de-duplicated in
     * first-reference order: segment stems, variation pools and
     * transition bridge clips, exactly as written in the score. */
    static QStringList referencedAudioFiles(const QJsonObject& root);

    /* Absolute on-disk path of a referenced stem, or empty when no
     * candidate exists. Bare names look in <score_dir>/audio first
     * and then <score_dir>; names already prefixed with audio/
     * resolve from <score_dir>. */
    static QString resolveAudioFile(const QString& score_dir,
                                    const QString& stem_name);

    /* Path a stem gets inside the .ctune package: always under
     * audio/, preserving any sub-directories below it. Returns
     * empty for unsafe names (absolute, "..", backslash, empty). */
    static QString packageAudioPath(const QString& stem_name);

    static QString severityName(LintSeverity severity);
};
