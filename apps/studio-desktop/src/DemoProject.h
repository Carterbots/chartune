#pragma once

#include <QString>

namespace demo_project {

// Publish a new self-contained project under parent_dir. On failure, leave
// score_path empty and report the error; never reuse an existing project.
bool create(const QString& parent_dir, QString& score_path, QString& error);

} // namespace demo_project
