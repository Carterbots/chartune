#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "ctune_api.h"
#include "scene.h"

namespace ctune::package {

/* .ctune package reading (README 3.3). The locked stack has no ZIP,
 * compression or crypto dependency, so this module carries its own
 * ZIP reader (stored + DEFLATE entries), CRC-32 and SHA-256. All
 * functions run on the main thread and may allocate and do file I/O;
 * nothing here is reachable from the audio callback. */

struct PackageInfo {
    std::string id;
    std::string title;
    std::string version;
    std::string schema_version;
    std::string author;
    int32_t entry_count = 0;
    int32_t audio_file_count = 0;
    int32_t has_cover = 0;
    int32_t checksum_verified = 0;
    int64_t total_uncompressed_bytes = 0;
    double total_distance_m = 0.0;
    double bpm = 0.0;
};

struct ExtractedPackage {
    PackageInfo info;
    std::string score_json;
    /* score.json parsed once while the package was validated; the
     * engine moves it instead of parsing the document again. */
    Scene scene;
    /* Directory the score's stem names resolve against: the extracted
     * audio/ directory when stems are bare file names, the extraction
     * root when the score already prefixes them with audio/. */
    std::string asset_dir;
};

/* Validate ZIP structure, manifest.json, score.json and
 * checksum.sha256 (plus every entry CRC-32) without extracting.
 * Returns a ctune_result_t code; error names the offending entry. */
int32_t inspectPackage(const std::string& package_path, PackageInfo& out,
                       std::string& error);

/* inspectPackage(), then extract every file under extract_dir with
 * zip-slip and symlink guards. On success out.score_json holds the
 * score document ready for Scheduler::loadScene. A failed extraction
 * may leave a partial tree under extract_dir, never outside it. */
int32_t extractPackage(const std::string& package_path,
                       const std::string& extract_dir,
                       ExtractedPackage& out, std::string& error);

void fillPublicInfo(const PackageInfo& info, ctune_package_info_t& out);

/* Exposed for the unit tests and for Studio's future .ctune export,
 * which must produce the same digests this reader verifies. */
uint32_t crc32(const uint8_t* data, size_t size);
std::string sha256Hex(const uint8_t* data, size_t size);
std::string sha256Hex(const std::string& text);

} // namespace ctune::package
