// Phoenix Recovery native engine — shared types.
// SPDX-License-Identifier: Apache-2.0
//
// Everything in this directory is portable C++17 with no Android dependency, so the very same code
// runs inside the app (through jni_bridge.cpp) and on a desktop host (host/cli.cpp, host/tests.cpp),
// which is how the benchmark numbers in docs/BENCHMARK.md are produced.
//
// Hostile-input rule: every byte read from a source is untrusted. All parsers bound every length
// against the source size and the caller's maxLen, cap loop iterations and recursion depth, and never
// write to the source.
#pragma once

#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

namespace phoenix {

enum class Format : int {
    Unknown = 0,
    Jpeg = 1,
    Png = 2,
    Gif = 3,
    WebP = 4,
    Heic = 5,
    Avif = 6,
    Mp4 = 7,
    Mov = 8,
    ThreeGp = 9,
    Avi = 10,
    Mkv = 11,
    WebM = 12,
    M4a = 13,  // detected so it is not mistaken for video; not reported as media by default
};

const char* formatName(Format f);
const char* formatExtension(Format f);
const char* formatMime(Format f);
bool formatIsVideo(Format f);
bool formatIsImage(Format f);

/** Structural verdict of a validator. Never a percentage: these are observed facts. */
enum class Integrity : int {
    Invalid = 0,    // not this format at all (signature matched by chance)
    Corrupt = 1,    // starts as a valid file but the structure breaks before the end
    Truncated = 2,  // structure valid as far as the data goes, but the data ends before the file does
    Complete = 3,   // every structure from header to trailer present and consistent
};

const char* integrityName(Integrity i);

struct MediaInfo {
    Format format = Format::Unknown;
    Integrity integrity = Integrity::Invalid;
    /** Bytes that belong to the file, from its first byte. 0 when not determinable. */
    uint64_t length = 0;
    int32_t width = 0;
    int32_t height = 0;
    int64_t durationMs = -1;
    /**
     * True when a content-level check ran in addition to the container walk: JPEG baseline Huffman
     * decode of every MCU, PNG CRC of every chunk, MP4/HEIC NAL-length chains of every sample/item.
     */
    bool deepChecked = false;
    /** For deep-checked data: units (MCUs, samples, chunks) verified, and units expected. */
    uint64_t unitsVerified = 0;
    uint64_t unitsExpected = 0;
    bool hasVideo = false;
    bool hasAudio = false;
    /** JPEG carries an EXIF thumbnail / HEIC carries a thumbnail item. */
    bool hasEmbeddedThumbnail = false;
    /** Index (moov / iloc) present: player or decoder can locate the media data. */
    bool indexPresent = true;
    std::string codec;
    std::string detail;  // human-readable reasons, ';'-separated
    /**
     * When validation failed part-way: the window [failLo, failHi] (bytes from the file start) in
     * which the damage begins. Used by fragment reassembly. 0/0 when not applicable.
     */
    uint64_t failLo = 0;
    uint64_t failHi = 0;

    void note(const std::string& s) {
        if (!detail.empty()) detail += "; ";
        detail += s;
    }
};

/** Random-access, read-only byte source. Implementations must be thread-safe for concurrent reads. */
class ByteSource {
public:
    virtual ~ByteSource() = default;
    virtual uint64_t size() const = 0;
    /** Reads up to n bytes at off. Returns bytes read (0 at/after end), or -1 on I/O error. */
    virtual int64_t read(uint64_t off, void* buf, size_t n) const = 0;
};

/** pread(2) over a file descriptor the caller owns (opened O_RDONLY). */
class FdSource : public ByteSource {
public:
    /** size==0 means: determine with lseek/fstat. trimVhdFooter drops a fixed-VHD 512-byte footer. */
    explicit FdSource(int fd, uint64_t sizeOverride = 0, bool trimVhdFooter = true);
    uint64_t size() const override { return size_; }
    int64_t read(uint64_t off, void* buf, size_t n) const override;
    int fd() const { return fd_; }
    std::atomic<uint64_t> ioErrors{0};

private:
    int fd_;
    uint64_t size_;
};

/** In-memory source (tests, small blobs). */
class MemSource : public ByteSource {
public:
    explicit MemSource(std::vector<uint8_t> data) : data_(std::move(data)) {}
    uint64_t size() const override { return data_.size(); }
    int64_t read(uint64_t off, void* buf, size_t n) const override;
    const std::vector<uint8_t>& data() const { return data_; }

private:
    std::vector<uint8_t> data_;
};

/** A window of another source, [base, base+len). */
class SubSource : public ByteSource {
public:
    SubSource(const ByteSource& parent, uint64_t base, uint64_t len);
    uint64_t size() const override { return len_; }
    int64_t read(uint64_t off, void* buf, size_t n) const override;

private:
    const ByteSource& parent_;
    uint64_t base_;
    uint64_t len_;
};

/**
 * Windowed cached reader. Not thread-safe: one per thread. Access by validators is nearly
 * sequential, so a single 1 MiB window gives one pread per MiB.
 */
class Reader {
public:
    explicit Reader(const ByteSource& src, size_t window = 1 << 20);
    uint64_t size() const { return size_; }
    /** Byte at pos, or -1 past the end / on I/O error. */
    int at(uint64_t pos) {
        if (pos >= bufStart_ && pos < bufStart_ + bufLen_) return buf_[pos - bufStart_];
        return slowAt(pos);
    }
    /** Copies n bytes at pos into out; returns false if not all bytes are available. */
    bool get(uint64_t pos, void* out, size_t n);
    bool u8(uint64_t pos, uint32_t& v);
    bool be16(uint64_t pos, uint32_t& v);
    bool be24(uint64_t pos, uint32_t& v);
    bool be32(uint64_t pos, uint32_t& v);
    bool be64(uint64_t pos, uint64_t& v);
    bool le16(uint64_t pos, uint32_t& v);
    bool le32(uint64_t pos, uint32_t& v);
    bool le64(uint64_t pos, uint64_t& v);
    const ByteSource& source() const { return src_; }

private:
    int slowAt(uint64_t pos);
    const ByteSource& src_;
    uint64_t size_;
    std::vector<uint8_t> buf_;
    uint64_t bufStart_ = 0;
    size_t bufLen_ = 0;
};

inline uint32_t rd_be16(const uint8_t* p) { return (uint32_t(p[0]) << 8) | p[1]; }
inline uint32_t rd_be32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
}
inline uint32_t rd_le16(const uint8_t* p) { return uint32_t(p[0]) | (uint32_t(p[1]) << 8); }
inline uint32_t rd_le32(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}
inline uint64_t rd_le64(const uint8_t* p) {
    return uint64_t(rd_le32(p)) | (uint64_t(rd_le32(p + 4)) << 32);
}

}  // namespace phoenix
