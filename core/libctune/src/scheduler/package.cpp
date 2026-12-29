#include "package.h"

#include <algorithm>
#include <array>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <unordered_map>
#include <unordered_set>
#include <utility>

#include "json.h"
#include "scene.h"

namespace ctune::package {
namespace {

constexpr size_t kMaxPackageBytes = size_t{1} << 30;      /* 1 GiB */
constexpr size_t kMaxEntries = 4096;
constexpr uint64_t kMaxEntryBytes = uint64_t{512} << 20; /* 512 MiB */
constexpr uint64_t kMaxTotalBytes = uint64_t{2} << 30;   /* 2 GiB */
constexpr size_t kMaxTextBytes = size_t{16} << 20;       /* manifest etc. */

/* ---- CRC-32 (IEEE, as stored in ZIP entries) ----------------------- */

uint32_t crc32Update(uint32_t crc, const uint8_t* data, size_t size) {
    static const std::array<uint32_t, 256> table = [] {
        std::array<uint32_t, 256> t{};
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t c = i;
            for (int k = 0; k < 8; ++k) {
                c = (c & 1) ? (0xEDB88320u ^ (c >> 1)) : (c >> 1);
            }
            t[i] = c;
        }
        return t;
    }();
    crc = ~crc;
    for (size_t i = 0; i < size; ++i) {
        crc = table[(crc ^ data[i]) & 0xFF] ^ (crc >> 8);
    }
    return ~crc;
}

/* ---- SHA-256 -------------------------------------------------------- */

class Sha256 {
public:
    Sha256() { reset(); }

    void reset() {
        state_ = {0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                  0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u};
        buffered_ = 0;
        total_ = 0;
    }

    void update(const uint8_t* data, size_t size) {
        total_ += size;
        while (size > 0) {
            const size_t take = std::min(size, block_.size() - buffered_);
            std::memcpy(block_.data() + buffered_, data, take);
            buffered_ += take;
            data += take;
            size -= take;
            if (buffered_ == block_.size()) {
                compress(block_.data());
                buffered_ = 0;
            }
        }
    }

    std::array<uint8_t, 32> finish() {
        const uint64_t bit_length = total_ * 8;
        const uint8_t pad_start = 0x80;
        const uint8_t pad_zero = 0x00;
        updatePadding(&pad_start, 1);
        while (buffered_ != 56) updatePadding(&pad_zero, 1);
        uint8_t length_bytes[8];
        for (int i = 0; i < 8; ++i) {
            length_bytes[i] =
                static_cast<uint8_t>(bit_length >> (56 - 8 * i));
        }
        updatePadding(length_bytes, 8);
        std::array<uint8_t, 32> digest{};
        for (size_t i = 0; i < state_.size(); ++i) {
            digest[i * 4] = static_cast<uint8_t>(state_[i] >> 24);
            digest[i * 4 + 1] = static_cast<uint8_t>(state_[i] >> 16);
            digest[i * 4 + 2] = static_cast<uint8_t>(state_[i] >> 8);
            digest[i * 4 + 3] = static_cast<uint8_t>(state_[i]);
        }
        return digest;
    }

private:
    static uint32_t rotr(uint32_t x, int bits) {
        return (x >> bits) | (x << (32 - bits));
    }

    void updatePadding(const uint8_t* data, size_t size) {
        /* Like update(), but total_ must keep the message length. */
        const uint64_t saved = total_;
        update(data, size);
        total_ = saved;
    }

    void compress(const uint8_t* block) {
        static constexpr uint32_t k[64] = {
            0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
            0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
            0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
            0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
            0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
            0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
            0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
            0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
            0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
            0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
            0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
            0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
            0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
            0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
            0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
            0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u};
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (uint32_t{block[i * 4]} << 24) |
                   (uint32_t{block[i * 4 + 1]} << 16) |
                   (uint32_t{block[i * 4 + 2]} << 8) |
                   uint32_t{block[i * 4 + 3]};
        }
        for (int i = 16; i < 64; ++i) {
            const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^
                                (w[i - 15] >> 3);
            const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^
                                (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t a = state_[0], b = state_[1], c = state_[2],
                 d = state_[3], e = state_[4], f = state_[5],
                 g = state_[6], h = state_[7];
        for (int i = 0; i < 64; ++i) {
            const uint32_t s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            const uint32_t ch = (e & f) ^ (~e & g);
            const uint32_t temp1 = h + s1 + ch + k[i] + w[i];
            const uint32_t s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            const uint32_t temp2 = s0 + maj;
            h = g;
            g = f;
            f = e;
            e = d + temp1;
            d = c;
            c = b;
            b = a;
            a = temp1 + temp2;
        }
        state_[0] += a;
        state_[1] += b;
        state_[2] += c;
        state_[3] += d;
        state_[4] += e;
        state_[5] += f;
        state_[6] += g;
        state_[7] += h;
    }

    std::array<uint32_t, 8> state_{};
    std::array<uint8_t, 64> block_{};
    size_t buffered_ = 0;
    uint64_t total_ = 0;
};

std::string hexDigest(const std::array<uint8_t, 32>& digest) {
    static constexpr char digits[] = "0123456789abcdef";
    std::string out;
    out.resize(64);
    for (size_t i = 0; i < digest.size(); ++i) {
        out[i * 2] = digits[digest[i] >> 4];
        out[i * 2 + 1] = digits[digest[i] & 0xF];
    }
    return out;
}

/* ---- DEFLATE (RFC 1951) -------------------------------------------- */

struct BitReader {
    const uint8_t* data;
    size_t size;
    size_t pos = 0; /* byte position */
    uint32_t bit_buffer = 0;
    int bit_count = 0;

    bool bits(int count, uint32_t& value) {
        while (bit_count < count) {
            if (pos >= size) return false;
            bit_buffer |= uint32_t{data[pos++]} << bit_count;
            bit_count += 8;
        }
        value = bit_buffer & ((count == 32) ? 0xFFFFFFFFu
                                            : ((1u << count) - 1u));
        bit_buffer >>= count;
        bit_count -= count;
        return true;
    }
    void alignToByte() {
        const int drop = bit_count % 8;
        bit_buffer >>= drop;
        bit_count -= drop;
    }
    bool byte(uint8_t& value) {
        uint32_t v = 0;
        if (!bits(8, v)) return false;
        value = static_cast<uint8_t>(v);
        return true;
    }
};

struct Huffman {
    std::array<uint16_t, 16> counts{}; /* codes per length */
    std::vector<uint16_t> symbols;     /* symbols in code order */

    /* lengths: one code length per symbol, 0 = unused. Incomplete
     * codes are accepted only for the degenerate one-symbol case
     * (a lone distance code), matching zlib's inflate. */
    bool build(const std::vector<uint8_t>& lengths) {
        counts.fill(0);
        size_t used = 0;
        for (uint8_t len : lengths) {
            if (len > 15) return false;
            if (len != 0) {
                counts[len]++;
                used++;
            }
        }
        if (used == 0) return false;
        int left = 1;
        for (int len = 1; len <= 15; ++len) {
            left <<= 1;
            left -= counts[len];
            if (left < 0) return false; /* over-subscribed */
        }
        if (left > 0 && used != 1) return false; /* incomplete */
        std::array<uint16_t, 16> offsets{};
        offsets[1] = 0;
        for (int len = 1; len < 15; ++len) {
            offsets[len + 1] = offsets[len] + counts[len];
        }
        symbols.assign(used, 0);
        for (size_t symbol = 0; symbol < lengths.size(); ++symbol) {
            if (lengths[symbol] != 0) {
                symbols[offsets[lengths[symbol]]++] =
                    static_cast<uint16_t>(symbol);
            }
        }
        return true;
    }

    bool decode(BitReader& reader, uint16_t& symbol) const {
        int code = 0;
        int first = 0;
        int index = 0;
        for (int len = 1; len <= 15; ++len) {
            uint32_t bit = 0;
            if (!reader.bits(1, bit)) return false;
            code |= static_cast<int>(bit);
            const int count = counts[len];
            if (code - first < count) {
                symbol = symbols[static_cast<size_t>(index + code - first)];
                return true;
            }
            index += count;
            first = (first + count) << 1;
            code <<= 1;
        }
        return false;
    }
};

bool inflateBlock(BitReader& reader, const Huffman& literals,
                  const Huffman& distances, std::vector<uint8_t>& out,
                  size_t expected_size) {
    static constexpr uint16_t length_base[29] = {
        3,  4,  5,  6,  7,  8,  9,  10, 11, 13, 15, 17, 19, 23, 27,
        31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258};
    static constexpr uint8_t length_extra[29] = {
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2,
        2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0};
    static constexpr uint16_t distance_base[30] = {
        1,    2,    3,    4,    5,    7,    9,    13,   17,   25,
        33,   49,   65,   97,   129,  193,  257,  385,  513,  769,
        1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
    static constexpr uint8_t distance_extra[30] = {
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6,
        6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13};
    for (;;) {
        uint16_t symbol = 0;
        if (!literals.decode(reader, symbol)) return false;
        if (symbol < 256) {
            if (out.size() >= expected_size) return false;
            out.push_back(static_cast<uint8_t>(symbol));
            continue;
        }
        if (symbol == 256) return true;
        if (symbol > 285) return false;
        const int length_index = symbol - 257;
        uint32_t extra = 0;
        if (length_extra[length_index] > 0 &&
            !reader.bits(length_extra[length_index], extra)) {
            return false;
        }
        const size_t length = length_base[length_index] + extra;
        uint16_t distance_symbol = 0;
        if (!distances.decode(reader, distance_symbol) ||
            distance_symbol > 29) {
            return false;
        }
        extra = 0;
        if (distance_extra[distance_symbol] > 0 &&
            !reader.bits(distance_extra[distance_symbol], extra)) {
            return false;
        }
        const size_t distance = distance_base[distance_symbol] + extra;
        if (distance > out.size() || out.size() + length > expected_size) {
            return false;
        }
        size_t from = out.size() - distance;
        for (size_t i = 0; i < length; ++i) {
            out.push_back(out[from++]);
        }
    }
}

bool inflate(const uint8_t* data, size_t size, size_t expected_size,
             std::vector<uint8_t>& out) {
    out.clear();
    out.reserve(expected_size);
    BitReader reader{data, size};
    for (;;) {
        uint32_t final_block = 0;
        uint32_t block_type = 0;
        if (!reader.bits(1, final_block) || !reader.bits(2, block_type)) {
            return false;
        }
        if (block_type == 0) {
            reader.alignToByte();
            uint8_t len_lo = 0, len_hi = 0, nlen_lo = 0, nlen_hi = 0;
            if (!reader.byte(len_lo) || !reader.byte(len_hi) ||
                !reader.byte(nlen_lo) || !reader.byte(nlen_hi)) {
                return false;
            }
            const uint16_t length =
                static_cast<uint16_t>(len_lo | (len_hi << 8));
            const uint16_t complement =
                static_cast<uint16_t>(nlen_lo | (nlen_hi << 8));
            if (length != static_cast<uint16_t>(~complement) ||
                out.size() + length > expected_size) {
                return false;
            }
            for (uint16_t i = 0; i < length; ++i) {
                uint8_t value = 0;
                if (!reader.byte(value)) return false;
                out.push_back(value);
            }
        } else if (block_type == 1 || block_type == 2) {
            Huffman literals;
            Huffman distances;
            if (block_type == 1) {
                std::vector<uint8_t> literal_lengths(288, 8);
                std::fill(literal_lengths.begin() + 144,
                          literal_lengths.begin() + 256, 9);
                std::fill(literal_lengths.begin() + 256,
                          literal_lengths.begin() + 280, 7);
                /* Fixed distance codes are 5-bit symbols 0..31; 30 and
                 * 31 are unused but still part of the complete tree. */
                std::vector<uint8_t> distance_lengths(32, 5);
                if (!literals.build(literal_lengths) ||
                    !distances.build(distance_lengths)) {
                    return false;
                }
            } else {
                uint32_t hlit = 0, hdist = 0, hclen = 0;
                if (!reader.bits(5, hlit) || !reader.bits(5, hdist) ||
                    !reader.bits(4, hclen)) {
                    return false;
                }
                const size_t literal_count = hlit + 257;
                const size_t distance_count = hdist + 1;
                if (literal_count > 288 || distance_count > 30) {
                    return false;
                }
                static constexpr uint8_t order[19] = {
                    16, 17, 18, 0, 8, 7, 9, 6, 10, 5,
                    11, 4,  12, 3, 13, 2, 14, 1, 15};
                std::vector<uint8_t> code_lengths(19, 0);
                for (uint32_t i = 0; i < hclen + 4; ++i) {
                    uint32_t len = 0;
                    if (!reader.bits(3, len)) return false;
                    code_lengths[order[i]] = static_cast<uint8_t>(len);
                }
                Huffman code_huffman;
                if (!code_huffman.build(code_lengths)) return false;
                std::vector<uint8_t> lengths;
                lengths.reserve(literal_count + distance_count);
                while (lengths.size() < literal_count + distance_count) {
                    uint16_t symbol = 0;
                    if (!code_huffman.decode(reader, symbol)) return false;
                    if (symbol < 16) {
                        lengths.push_back(static_cast<uint8_t>(symbol));
                    } else if (symbol == 16) {
                        if (lengths.empty()) return false;
                        uint32_t repeat = 0;
                        if (!reader.bits(2, repeat)) return false;
                        const uint8_t previous = lengths.back();
                        lengths.insert(lengths.end(), repeat + 3, previous);
                    } else if (symbol == 17 || symbol == 18) {
                        uint32_t repeat = 0;
                        if (!reader.bits(symbol == 17 ? 3 : 7, repeat)) {
                            return false;
                        }
                        lengths.insert(lengths.end(),
                                       repeat + (symbol == 17 ? 3 : 11), 0);
                    } else {
                        return false;
                    }
                }
                if (lengths.size() != literal_count + distance_count ||
                    lengths[256] == 0) {
                    return false;
                }
                std::vector<uint8_t> literal_lengths(
                    lengths.begin(), lengths.begin() + literal_count);
                std::vector<uint8_t> distance_lengths(
                    lengths.begin() + literal_count, lengths.end());
                if (!literals.build(literal_lengths)) return false;
                /* A block with no distance codes at all is legal when
                 * it holds only literals; give decode() a one-symbol
                 * code that can never match a real distance use. */
                const bool any_distance = std::any_of(
                    distance_lengths.begin(), distance_lengths.end(),
                    [](uint8_t len) { return len != 0; });
                if (!any_distance) {
                    distance_lengths.assign(1, 1);
                }
                if (!distances.build(distance_lengths)) return false;
            }
            if (!inflateBlock(reader, literals, distances, out,
                              expected_size)) {
                return false;
            }
        } else {
            return false; /* reserved block type */
        }
        if (final_block != 0) break;
    }
    return out.size() == expected_size;
}

/* ---- ZIP container -------------------------------------------------- */

struct ZipEntry {
    std::string name;        /* as stored in the archive */
    std::string logical;     /* name with any wrapping folder stripped */
    uint16_t flags = 0;
    uint16_t method = 0;
    uint32_t crc = 0;
    uint64_t compressed_size = 0;
    uint64_t uncompressed_size = 0;
    uint64_t local_offset = 0;
    bool is_directory = false;
};

struct Archive {
    std::vector<uint8_t> bytes;
    std::vector<ZipEntry> entries; /* files only, directories dropped */
    std::string prefix;            /* wrapping folder, "" or "name/" */
    PackageInfo info;
    std::string score_json;
    Scene scene;
    std::unordered_map<std::string, std::string> checksums;

    const ZipEntry* find(const std::string& logical) const {
        for (const ZipEntry& entry : entries) {
            if (entry.logical == logical) return &entry;
        }
        return nullptr;
    }
};

uint16_t read16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}
uint32_t read32(const uint8_t* p) {
    return uint32_t{p[0]} | (uint32_t{p[1]} << 8) |
           (uint32_t{p[2]} << 16) | (uint32_t{p[3]} << 24);
}

bool isSafeEntryName(const std::string& name) {
    if (name.empty() || name.front() == '/' ||
        name.find('\\') != std::string::npos ||
        name.find('\0') != std::string::npos) {
        return false;
    }
    if (name.size() >= 2 && name[1] == ':') return false; /* drive */
    size_t start = 0;
    while (start < name.size()) {
        const size_t slash = name.find('/', start);
        const std::string part = name.substr(
            start, slash == std::string::npos ? slash : slash - start);
        if (part == ".." || part == ".") return false;
        if (part.empty() && slash != name.size() - 1) return false;
        if (slash == std::string::npos) break;
        start = slash + 1;
    }
    return true;
}

int32_t readArchive(const std::string& package_path, Archive& archive,
                    std::string& error) {
    std::ifstream in(package_path, std::ios::binary | std::ios::ate);
    if (!in) {
        error = "cannot open package file: " + package_path;
        return CTUNE_ERR_IO;
    }
    const std::streamoff file_size = in.tellg();
    if (file_size < 22 ||
        static_cast<uint64_t>(file_size) > kMaxPackageBytes) {
        error = "package file has an implausible size: " + package_path;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    archive.bytes.resize(static_cast<size_t>(file_size));
    in.seekg(0);
    if (!in.read(reinterpret_cast<char*>(archive.bytes.data()),
                 file_size)) {
        error = "cannot read package file: " + package_path;
        return CTUNE_ERR_IO;
    }
    const uint8_t* data = archive.bytes.data();
    const size_t size = archive.bytes.size();

    /* End of central directory: scan the tail for its signature with
     * a comment length that lands exactly on EOF. */
    size_t eocd = size;
    const size_t scan = std::min(size, size_t{22 + 65535});
    for (size_t i = size - 22 + 1; i-- > size - scan;) {
        if (read32(data + i) == 0x06054b50u &&
            i + 22 + read16(data + i + 20) == size) {
            eocd = i;
            break;
        }
    }
    if (eocd == size) {
        error = "not a ZIP container (no end of central directory)";
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    if (read16(data + eocd + 4) != 0 || read16(data + eocd + 6) != 0) {
        error = "multi-disk ZIP packages are not supported";
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }
    const uint16_t entry_count = read16(data + eocd + 10);
    const uint32_t central_size = read32(data + eocd + 12);
    const uint32_t central_offset = read32(data + eocd + 16);
    if (entry_count == 0xFFFF || central_size == 0xFFFFFFFFu ||
        central_offset == 0xFFFFFFFFu) {
        error = "ZIP64 packages are not supported";
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }
    if (entry_count == 0 || entry_count > kMaxEntries ||
        uint64_t{central_offset} + central_size > eocd) {
        error = "ZIP central directory is out of bounds";
        return CTUNE_ERR_INVALID_PACKAGE;
    }

    std::unordered_set<std::string> seen_names;
    uint64_t total_uncompressed = 0;
    size_t pos = central_offset;
    for (uint16_t i = 0; i < entry_count; ++i) {
        if (pos + 46 > eocd || read32(data + pos) != 0x02014b50u) {
            error = "ZIP central directory entry is malformed";
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        const uint16_t version_made_by = read16(data + pos + 4);
        ZipEntry entry;
        entry.flags = read16(data + pos + 8);
        entry.method = read16(data + pos + 10);
        entry.crc = read32(data + pos + 16);
        entry.compressed_size = read32(data + pos + 20);
        entry.uncompressed_size = read32(data + pos + 24);
        const uint16_t name_len = read16(data + pos + 28);
        const uint16_t extra_len = read16(data + pos + 30);
        const uint16_t comment_len = read16(data + pos + 32);
        const uint16_t disk_start = read16(data + pos + 34);
        const uint32_t external_attrs = read32(data + pos + 38);
        entry.local_offset = read32(data + pos + 42);
        if (pos + 46 + name_len + extra_len + comment_len > eocd) {
            error = "ZIP central directory entry overruns the archive";
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        entry.name.assign(reinterpret_cast<const char*>(data + pos + 46),
                          name_len);
        pos += 46 + name_len + extra_len + comment_len;

        if (!isSafeEntryName(entry.name)) {
            error = "unsafe path in package: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        if (!seen_names.insert(entry.name).second) {
            error = "duplicate entry in package: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        entry.is_directory = entry.name.back() == '/';
        if (disk_start != 0 || entry.compressed_size == 0xFFFFFFFFu ||
            entry.uncompressed_size == 0xFFFFFFFFu ||
            entry.local_offset == 0xFFFFFFFFu) {
            error = "ZIP64 entry is not supported: " + entry.name;
            return CTUNE_ERR_UNSUPPORTED_PACKAGE;
        }
        if ((entry.flags & 0x0001) != 0) {
            error = "encrypted entry is not supported (decrypt before "
                    "loading): " +
                    entry.name;
            return CTUNE_ERR_UNSUPPORTED_PACKAGE;
        }
        if (entry.method != 0 && entry.method != 8) {
            error = "unsupported compression method in entry: " +
                    entry.name;
            return CTUNE_ERR_UNSUPPORTED_PACKAGE;
        }
        /* Unix symlink entries must never be recreated on disk. */
        if ((version_made_by >> 8) == 3 &&
            ((external_attrs >> 16) & 0xF000u) == 0xA000u) {
            error = "symlink entry is not allowed: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        if (entry.uncompressed_size > kMaxEntryBytes) {
            error = "entry is implausibly large: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        total_uncompressed += entry.uncompressed_size;
        if (total_uncompressed > kMaxTotalBytes) {
            error = "package expands beyond the size limit";
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        if (!entry.is_directory) archive.entries.push_back(std::move(entry));
    }
    if (archive.entries.empty()) {
        error = "package contains no files";
        return CTUNE_ERR_INVALID_PACKAGE;
    }

    /* Tolerate one wrapping top-level folder (MeetMeHalfway.ctune/). */
    auto has_root_manifest = [&] {
        for (const ZipEntry& entry : archive.entries) {
            if (entry.name == "manifest.json") return true;
        }
        return false;
    };
    if (!has_root_manifest()) {
        for (const ZipEntry& entry : archive.entries) {
            const std::string suffix = "/manifest.json";
            if (entry.name.size() > suffix.size() &&
                entry.name.compare(entry.name.size() - suffix.size(),
                                   suffix.size(), suffix) == 0) {
                const std::string folder = entry.name.substr(
                    0, entry.name.size() - suffix.size());
                if (folder.find('/') == std::string::npos) {
                    archive.prefix = folder + "/";
                }
                break;
            }
        }
    }
    for (ZipEntry& entry : archive.entries) {
        if (!archive.prefix.empty()) {
            if (entry.name.compare(0, archive.prefix.size(),
                                   archive.prefix) != 0) {
                error = "entry outside the package folder: " + entry.name;
                return CTUNE_ERR_INVALID_PACKAGE;
            }
            entry.logical = entry.name.substr(archive.prefix.size());
        } else {
            entry.logical = entry.name;
        }
        if (entry.logical.empty() || !isSafeEntryName(entry.logical)) {
            error = "unsafe path in package: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
    }
    return CTUNE_OK;
}

/* One entry's uncompressed bytes. Stored entries point into the
 * archive buffer; DEFLATE output lives in owned. */
struct EntryData {
    const uint8_t* data = nullptr;
    size_t size = 0;
    std::vector<uint8_t> owned;
};

/* Locate one entry's payload and verify its CRC-32. */
int32_t readEntry(const Archive& archive, const ZipEntry& entry,
                  EntryData& out, std::string& error) {
    const uint8_t* data = archive.bytes.data();
    const size_t size = archive.bytes.size();
    const size_t local = static_cast<size_t>(entry.local_offset);
    if (local > size || size - local < 30 ||
        read32(data + local) != 0x04034b50u) {
        error = "local header missing for entry: " + entry.name;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const uint16_t local_flags = read16(data + local + 6);
    const uint16_t local_method = read16(data + local + 8);
    const uint16_t name_len = read16(data + local + 26);
    const uint16_t extra_len = read16(data + local + 28);
    if ((local_flags & 0x0001) != 0) {
        error = "encrypted entry is not supported: " + entry.name;
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }
    if (local_method != entry.method || name_len > size - local - 30 ||
        entry.name.compare(0, entry.name.size(),
                           reinterpret_cast<const char*>(data + local + 30),
                           name_len) != 0 ||
        name_len != entry.name.size()) {
        error = "local header disagrees with central directory: " +
                entry.name;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const size_t payload = local + 30 + name_len + extra_len;
    if (payload > size ||
        entry.compressed_size > size - payload) {
        error = "entry data overruns the archive: " + entry.name;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const uint8_t* compressed = data + payload;
    const size_t compressed_size =
        static_cast<size_t>(entry.compressed_size);
    const size_t expected = static_cast<size_t>(entry.uncompressed_size);
    if (entry.method == 0) {
        if (compressed_size != expected) {
            error = "stored entry size mismatch: " + entry.name;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        out.data = compressed;
        out.size = compressed_size;
    } else if (!inflate(compressed, compressed_size, expected, out.owned)) {
        error = "DEFLATE stream is corrupt: " + entry.name;
        return CTUNE_ERR_INVALID_PACKAGE;
    } else {
        out.data = out.owned.data();
        out.size = out.owned.size();
    }
    if (crc32Update(0, out.data, out.size) != entry.crc) {
        error = "CRC-32 mismatch: " + entry.logical;
        return CTUNE_ERR_CHECKSUM_MISMATCH;
    }
    return CTUNE_OK;
}

int32_t readTextEntry(const Archive& archive, const std::string& logical,
                      std::string& text, std::string& error) {
    const ZipEntry* entry = archive.find(logical);
    if (!entry) {
        error = "package is missing " + logical;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    if (entry->uncompressed_size > kMaxTextBytes) {
        error = logical + " is implausibly large";
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    EntryData bytes;
    const int32_t result = readEntry(archive, *entry, bytes, error);
    if (result != CTUNE_OK) return result;
    text.assign(bytes.size == 0
                    ? ""
                    : reinterpret_cast<const char*>(bytes.data),
                bytes.size);
    return CTUNE_OK;
}

std::string trim(const std::string& text) {
    const size_t begin = text.find_first_not_of(" \t\r\n");
    if (begin == std::string::npos) return "";
    const size_t end = text.find_last_not_of(" \t\r\n");
    return text.substr(begin, end - begin + 1);
}

std::string lowerAscii(std::string text) {
    for (char& c : text) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return text;
}

bool isWgs84(const std::string& coord_system) {
    const std::string value = lowerAscii(trim(coord_system));
    return value == "wgs84" || value == "wgs-84" || value == "epsg:4326";
}

/* Major version of "1.0.0"-style strings; -1 when unparsable. */
int schemaMajor(const std::string& version) {
    if (version.empty() || version.front() < '0' || version.front() > '9') {
        return -1;
    }
    int major = 0;
    for (char c : version) {
        if (c == '.') break;
        if (c < '0' || c > '9') return -1;
        major = major * 10 + (c - '0');
    }
    return major;
}

std::string jsonString(const json::Value& obj, const char* key,
                       const std::string& fallback = "") {
    const json::Value* value = obj.find(key);
    return value ? value->stringOr(fallback) : fallback;
}

/* Parse checksum.sha256: "<64 hex>  <path>" or "<64 hex> *<path>". */
int32_t parseChecksums(const Archive& archive, const std::string& text,
                       std::unordered_map<std::string, std::string>& out,
                       std::string& error) {
    size_t start = 0;
    while (start <= text.size()) {
        const size_t newline = text.find('\n', start);
        const std::string line = trim(text.substr(
            start, newline == std::string::npos ? newline
                                                : newline - start));
        start = newline == std::string::npos ? text.size() + 1
                                             : newline + 1;
        if (line.empty() || line.front() == '#') continue;
        if (line.size() < 67) {
            error = "malformed line in checksum.sha256: " + line;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        const std::string digest = lowerAscii(line.substr(0, 64));
        const bool hex = std::all_of(
            digest.begin(), digest.end(), [](char c) {
                return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            });
        if (!hex || (line[64] != ' ' && line[64] != '\t')) {
            error = "malformed line in checksum.sha256: " + line;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        std::string path = trim(line.substr(65));
        if (!path.empty() && path.front() == '*') path = trim(path.substr(1));
        if (!archive.prefix.empty() &&
            path.compare(0, archive.prefix.size(), archive.prefix) == 0) {
            path = path.substr(archive.prefix.size());
        }
        if (path.empty() || !isSafeEntryName(path)) {
            error = "unsafe path in checksum.sha256: " + path;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
        if (!out.emplace(path, digest).second) {
            error = "duplicate path in checksum.sha256: " + path;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
    }
    if (out.empty()) {
        error = "checksum.sha256 lists no files";
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    return CTUNE_OK;
}

/* Resolve each score reference independently. A package may mix bare
 * names and audio/ paths. Never let a score open an absolute path or
 * pick up a leftover stem from a previous extraction. */
bool resolvePackageAudio(Archive& archive, std::string& error) {
    auto resolve = [&](std::string& name) {
        if (name.starts_with("audio/")) name.erase(0, 6);
        if (!isSafeEntryName(name) || !archive.checksums.contains("audio/" + name)) {
            error = "invalid or missing package audio: " + name;
            return false;
        }
        return true;
    };
    for (auto& segment : archive.scene.segments) {
        for (auto& name : segment.stems) if (!resolve(name)) return false;
        for (auto& name : segment.pool) if (!resolve(name)) return false;
    }
    for (auto& transition : archive.scene.transitions) {
        if (!transition.bridge_clip.empty() && !resolve(transition.bridge_clip)) {
            return false;
        }
    }
    auto normalize = [](std::string& name) {
        if (name.starts_with("audio/")) name.erase(0, 6);
    };
    for (auto& trigger : archive.scene.triggers) {
        normalize(trigger.rtpc_stem);
        for (auto& action : trigger.actions) normalize(action.stem);
    }
    return true;
}

/* Read the archive and its three documents, then parse score.json
 * exactly once. Payload CRC/SHA checks happen in scanEntries() so both
 * inspection and extraction read every entry only once. */
int32_t prepareArchive(const std::string& package_path, Archive& archive,
                       std::string& error) {
    int32_t result = readArchive(package_path, archive, error);
    if (result != CTUNE_OK) return result;

    std::string manifest_text;
    std::string checksum_text;
    result = readTextEntry(archive, "manifest.json", manifest_text, error);
    if (result != CTUNE_OK) return result;
    result = readTextEntry(archive, "score.json", archive.score_json, error);
    if (result != CTUNE_OK) return result;
    result =
        readTextEntry(archive, "checksum.sha256", checksum_text, error);
    if (result != CTUNE_OK) return result;
    result = parseChecksums(archive, checksum_text, archive.checksums,
                            error);
    if (result != CTUNE_OK) return result;

    json::Value manifest;
    std::string json_error;
    if (!json::parse(manifest_text, manifest, json_error) ||
        !manifest.isObject()) {
        error = "manifest.json is not a JSON object: " + json_error;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    PackageInfo& info = archive.info;
    info.id = jsonString(manifest, "id");
    info.title = jsonString(manifest, "title");
    info.version = jsonString(manifest, "version");
    info.author = jsonString(manifest, "author",
                             jsonString(manifest, "creator"));
    if (info.id.empty()) {
        error = "manifest.json must declare a non-empty \"id\"";
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const std::string manifest_schema =
        jsonString(manifest, "schema_version");
    if (!manifest_schema.empty() && schemaMajor(manifest_schema) != 1) {
        error = "unsupported manifest schema_version: " + manifest_schema;
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }
    const std::string manifest_coord =
        jsonString(manifest, "coord_system");
    if (!manifest_coord.empty() && !isWgs84(manifest_coord)) {
        error = "manifest coord_system must be WGS-84, got: " +
                manifest_coord;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const std::string manifest_score = jsonString(manifest, "score");
    if (!manifest_score.empty() && manifest_score != "score.json") {
        error = "manifest score must be score.json, got: " + manifest_score;
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }

    if (!parseSceneJson(archive.score_json, archive.scene, json_error)) {
        error = "score.json is invalid: " + json_error;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    const Scene& scene = archive.scene;
    info.schema_version = scene.schema_version;
    if (!info.schema_version.empty() &&
        schemaMajor(info.schema_version) != 1) {
        error = "unsupported score schema_version: " + info.schema_version;
        return CTUNE_ERR_UNSUPPORTED_PACKAGE;
    }
    if (!scene.coord_system.empty() && !isWgs84(scene.coord_system)) {
        error = "score coord_system must be WGS-84, got: " +
                scene.coord_system;
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    if (!scene.id.empty() && scene.id != info.id) {
        error = "score meta.id does not match manifest id";
        return CTUNE_ERR_INVALID_PACKAGE;
    }
    info.total_distance_m = scene.total_distance_m;
    info.bpm = scene.bpm;
    if (info.title.empty()) info.title = scene.title;

    /* checksum.sha256 must cover the manifest, the score and every
     * audio stem; any other listed file is verified too, and a listed
     * path that is not in the package is an error. */
    for (const char* required : {"manifest.json", "score.json"}) {
        if (archive.checksums.count(required) == 0) {
            error = std::string("checksum.sha256 does not cover ") +
                    required;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
    }
    for (const auto& listed : archive.checksums) {
        if (!archive.find(listed.first)) {
            error = "checksum.sha256 lists a file not in the package: " +
                    listed.first;
            return CTUNE_ERR_INVALID_PACKAGE;
        }
    }
    if (!resolvePackageAudio(archive, error)) return CTUNE_ERR_INVALID_PACKAGE;
    info.entry_count = static_cast<int32_t>(archive.entries.size());
    for (const ZipEntry& entry : archive.entries) {
        info.total_uncompressed_bytes +=
            static_cast<int64_t>(entry.uncompressed_size);
        const bool is_audio =
            entry.logical.compare(0, 6, "audio/") == 0;
        if (is_audio) {
            info.audio_file_count++;
            if (archive.checksums.count(entry.logical) == 0) {
                error = "checksum.sha256 does not cover audio file: " +
                        entry.logical;
                return CTUNE_ERR_INVALID_PACKAGE;
            }
        }
        if (entry.logical == "cover.webp") info.has_cover = 1;
    }
    return CTUNE_OK;
}

/* Verify every entry (CRC-32 in readEntry, then SHA-256) and hand its
 * single uncompressed copy to consume(). */
template <typename Consumer>
int32_t scanEntries(Archive& archive, Consumer&& consume,
                    std::string& error) {
    for (const ZipEntry& entry : archive.entries) {
        EntryData bytes;
        int32_t result = readEntry(archive, entry, bytes, error);
        if (result != CTUNE_OK) return result;
        const auto listed = archive.checksums.find(entry.logical);
        if (listed != archive.checksums.end() &&
            sha256Hex(bytes.data, bytes.size) != listed->second) {
            error = "SHA-256 mismatch: " + entry.logical;
            return CTUNE_ERR_CHECKSUM_MISMATCH;
        }
        result = consume(entry, bytes);
        if (result != CTUNE_OK) return result;
    }
    archive.info.checksum_verified = 1;
    return CTUNE_OK;
}

bool ensureSafeDirectories(const std::filesystem::path& root,
                           const std::filesystem::path& relative,
                           std::string& error) {
    std::error_code ec;
    std::filesystem::path current = root;
    if (std::filesystem::is_symlink(current, ec)) {
        error = "extract_dir is a symlink: " + root.string();
        return false;
    }
    std::filesystem::create_directories(current, ec);
    if (ec || !std::filesystem::is_directory(current, ec)) {
        error = "cannot create extract_dir: " + root.string();
        return false;
    }
    for (const std::filesystem::path& part : relative.parent_path()) {
        current /= part;
        if (std::filesystem::is_symlink(current, ec)) {
            error = "refusing to extract through a symlink: " +
                    current.string();
            return false;
        }
        std::filesystem::create_directories(current, ec);
        if (ec || !std::filesystem::is_directory(current, ec)) {
            error = "cannot create directory: " + current.string();
            return false;
        }
    }
    return true;
}

} // namespace

uint32_t crc32(const uint8_t* data, size_t size) {
    return crc32Update(0, data, size);
}

std::string sha256Hex(const uint8_t* data, size_t size) {
    Sha256 hasher;
    hasher.update(data, size);
    return hexDigest(hasher.finish());
}

std::string sha256Hex(const std::string& text) {
    return sha256Hex(reinterpret_cast<const uint8_t*>(text.data()),
                     text.size());
}

int32_t inspectPackage(const std::string& package_path, PackageInfo& out,
                       std::string& error) {
    Archive archive;
    int32_t result = prepareArchive(package_path, archive, error);
    if (result == CTUNE_OK) {
        result = scanEntries(
            archive,
            [](const ZipEntry&, const EntryData&) { return CTUNE_OK; },
            error);
    }
    if (result == CTUNE_OK) out = archive.info;
    return result;
}

int32_t extractPackage(const std::string& package_path,
                       const std::string& extract_dir,
                       ExtractedPackage& out, std::string& error) {
    Archive archive;
    int32_t result = prepareArchive(package_path, archive, error);
    if (result != CTUNE_OK) return result;

    const std::filesystem::path root(extract_dir);
    result = scanEntries(
        archive,
        [&](const ZipEntry& entry, const EntryData& bytes) -> int32_t {
            const std::filesystem::path relative(entry.logical);
            if (!ensureSafeDirectories(root, relative, error)) {
                return CTUNE_ERR_IO;
            }
            const std::filesystem::path target = root / relative;
            std::error_code ec;
            if (std::filesystem::is_symlink(target, ec)) {
                error = "refusing to overwrite a symlink: " +
                        target.string();
                return CTUNE_ERR_IO;
            }
            std::ofstream file(target,
                               std::ios::binary | std::ios::trunc);
            if (!file ||
                (bytes.size > 0 &&
                 !file.write(
                     reinterpret_cast<const char*>(bytes.data),
                     static_cast<std::streamsize>(bytes.size)))) {
                error = "cannot write extracted file: " + target.string();
                return CTUNE_ERR_IO;
            }
            return CTUNE_OK;
        },
        error);
    if (result != CTUNE_OK) return result;

    out.info = archive.info;
    out.score_json = std::move(archive.score_json);
    out.scene = std::move(archive.scene);
    out.asset_dir = (root / "audio").string();
    return CTUNE_OK;
}

void fillPublicInfo(const PackageInfo& info, ctune_package_info_t& out) {
    auto copy = [](char* dst, size_t capacity, const std::string& src) {
        size_t len = std::min(capacity - 1, src.size());
        /* Do not split a UTF-8 sequence at the truncation point. */
        while (len > 0 && len < src.size() &&
               (static_cast<unsigned char>(src[len]) & 0xC0) == 0x80) {
            len--;
        }
        std::memcpy(dst, src.data(), len);
        dst[len] = '\0';
    };
    copy(out.id, sizeof(out.id), info.id);
    copy(out.title, sizeof(out.title), info.title);
    copy(out.version, sizeof(out.version), info.version);
    copy(out.schema_version, sizeof(out.schema_version),
         info.schema_version);
    copy(out.author, sizeof(out.author), info.author);
    out.entry_count = info.entry_count;
    out.audio_file_count = info.audio_file_count;
    out.has_cover = info.has_cover;
    out.checksum_verified = info.checksum_verified;
    out.total_uncompressed_bytes = info.total_uncompressed_bytes;
    out.total_distance_m = info.total_distance_m;
    out.bpm = info.bpm;
}

} // namespace ctune::package
