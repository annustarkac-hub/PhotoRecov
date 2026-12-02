// SPDX-License-Identifier: Apache-2.0
#include "common.h"

#include <cerrno>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#if defined(__linux__) || defined(__ANDROID__)
#include <linux/fs.h>
#include <sys/ioctl.h>
#endif

namespace phoenix {

const char* formatName(Format f) {
    switch (f) {
        case Format::Jpeg: return "JPEG";
        case Format::Png: return "PNG";
        case Format::Gif: return "GIF";
        case Format::WebP: return "WebP";
        case Format::Heic: return "HEIC";
        case Format::Avif: return "AVIF";
        case Format::Mp4: return "MP4";
        case Format::Mov: return "MOV";
        case Format::ThreeGp: return "3GP";
        case Format::Avi: return "AVI";
        case Format::Mkv: return "MKV";
        case Format::WebM: return "WebM";
        case Format::M4a: return "M4A";
        default: return "Unknown";
    }
}

const char* formatExtension(Format f) {
    switch (f) {
        case Format::Jpeg: return "jpg";
        case Format::Png: return "png";
        case Format::Gif: return "gif";
        case Format::WebP: return "webp";
        case Format::Heic: return "heic";
        case Format::Avif: return "avif";
        case Format::Mp4: return "mp4";
        case Format::Mov: return "mov";
        case Format::ThreeGp: return "3gp";
        case Format::Avi: return "avi";
        case Format::Mkv: return "mkv";
        case Format::WebM: return "webm";
        case Format::M4a: return "m4a";
        default: return "bin";
    }
}

const char* formatMime(Format f) {
    switch (f) {
        case Format::Jpeg: return "image/jpeg";
        case Format::Png: return "image/png";
        case Format::Gif: return "image/gif";
        case Format::WebP: return "image/webp";
        case Format::Heic: return "image/heic";
        case Format::Avif: return "image/avif";
        case Format::Mp4: return "video/mp4";
        case Format::Mov: return "video/quicktime";
        case Format::ThreeGp: return "video/3gpp";
        case Format::Avi: return "video/x-msvideo";
        case Format::Mkv: return "video/x-matroska";
        case Format::WebM: return "video/webm";
        case Format::M4a: return "audio/mp4";
        default: return "application/octet-stream";
    }
}

bool formatIsVideo(Format f) {
    switch (f) {
        case Format::Mp4: case Format::Mov: case Format::ThreeGp: case Format::Avi:
        case Format::Mkv: case Format::WebM: return true;
        default: return false;
    }
}

bool formatIsImage(Format f) {
    switch (f) {
        case Format::Jpeg: case Format::Png: case Format::Gif: case Format::WebP:
        case Format::Heic: case Format::Avif: return true;
        default: return false;
    }
}

const char* integrityName(Integrity i) {
    switch (i) {
        case Integrity::Complete: return "COMPLETE";
        case Integrity::Truncated: return "TRUNCATED";
        case Integrity::Corrupt: return "CORRUPT";
        default: return "INVALID";
    }
}

// ---------------------------------------------------------------------------------------------

FdSource::FdSource(int fd, uint64_t sizeOverride, bool trimVhdFooter) : fd_(fd), size_(sizeOverride) {
    if (size_ == 0) {
        struct stat st {};
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode)) {
            size_ = uint64_t(st.st_size);
        } else {
#if defined(BLKGETSIZE64)
            uint64_t bytes = 0;
            if (ioctl(fd, BLKGETSIZE64, &bytes) == 0) size_ = bytes;
#endif
            if (size_ == 0) {
                off_t end = lseek(fd, 0, SEEK_END);
                if (end > 0) size_ = uint64_t(end);
            }
        }
    }
    if (trimVhdFooter && size_ > 512) {
        // A fixed-size VHD is a raw disk followed by a 512-byte footer starting with "conectix".
        char cookie[8];
        if (read(size_ - 512, cookie, 8) == 8 && memcmp(cookie, "conectix", 8) == 0) size_ -= 512;
    }
}

int64_t FdSource::read(uint64_t off, void* buf, size_t n) const {
    if (off >= size_) return 0;
    if (n > size_ - off) n = size_t(size_ - off);
    size_t done = 0;
    while (done < n) {
        ssize_t r = pread(fd_, static_cast<uint8_t*>(buf) + done, n - done, off_t(off + done));
        if (r < 0) {
            if (errno == EINTR) continue;
            const_cast<FdSource*>(this)->ioErrors++;
            return done > 0 ? int64_t(done) : -1;
        }
        if (r == 0) break;
        done += size_t(r);
    }
    return int64_t(done);
}

int64_t MemSource::read(uint64_t off, void* buf, size_t n) const {
    if (off >= data_.size()) return 0;
    if (n > data_.size() - off) n = size_t(data_.size() - off);
    memcpy(buf, data_.data() + off, n);
    return int64_t(n);
}

SubSource::SubSource(const ByteSource& parent, uint64_t base, uint64_t len)
    : parent_(parent), base_(base), len_(0) {
    uint64_t ps = parent.size();
    if (base < ps) len_ = (len > ps - base) ? ps - base : len;
}

int64_t SubSource::read(uint64_t off, void* buf, size_t n) const {
    if (off >= len_) return 0;
    if (n > len_ - off) n = size_t(len_ - off);
    return parent_.read(base_ + off, buf, n);
}

// ---------------------------------------------------------------------------------------------

Reader::Reader(const ByteSource& src, size_t window) : src_(src), size_(src.size()), buf_(window) {}

int Reader::slowAt(uint64_t pos) {
    if (pos >= size_) return -1;
    // Start the window slightly before pos so small backward steps stay cached.
    uint64_t start = pos >= 4096 ? pos - 4096 : 0;
    int64_t r = src_.read(start, buf_.data(), buf_.size());
    if (r <= 0 || uint64_t(r) <= pos - start) {
        bufLen_ = 0;
        return -1;
    }
    bufStart_ = start;
    bufLen_ = size_t(r);
    return buf_[pos - start];
}

bool Reader::get(uint64_t pos, void* out, size_t n) {
    if (pos > size_ || n > size_ - pos) return false;
    if (pos >= bufStart_ && pos + n <= bufStart_ + bufLen_) {
        memcpy(out, buf_.data() + (pos - bufStart_), n);
        return true;
    }
    if (n > buf_.size() / 2) return src_.read(pos, out, n) == int64_t(n);
    if (slowAt(pos) < 0) return false;
    if (pos + n > bufStart_ + bufLen_) return src_.read(pos, out, n) == int64_t(n);
    memcpy(out, buf_.data() + (pos - bufStart_), n);
    return true;
}

bool Reader::u8(uint64_t pos, uint32_t& v) {
    int b = at(pos);
    if (b < 0) return false;
    v = uint32_t(b);
    return true;
}
bool Reader::be16(uint64_t pos, uint32_t& v) {
    uint8_t b[2];
    if (!get(pos, b, 2)) return false;
    v = rd_be16(b);
    return true;
}
bool Reader::be24(uint64_t pos, uint32_t& v) {
    uint8_t b[3];
    if (!get(pos, b, 3)) return false;
    v = (uint32_t(b[0]) << 16) | (uint32_t(b[1]) << 8) | b[2];
    return true;
}
bool Reader::be32(uint64_t pos, uint32_t& v) {
    uint8_t b[4];
    if (!get(pos, b, 4)) return false;
    v = rd_be32(b);
    return true;
}
bool Reader::be64(uint64_t pos, uint64_t& v) {
    uint8_t b[8];
    if (!get(pos, b, 8)) return false;
    v = (uint64_t(rd_be32(b)) << 32) | rd_be32(b + 4);
    return true;
}
bool Reader::le16(uint64_t pos, uint32_t& v) {
    uint8_t b[2];
    if (!get(pos, b, 2)) return false;
    v = rd_le16(b);
    return true;
}
bool Reader::le32(uint64_t pos, uint32_t& v) {
    uint8_t b[4];
    if (!get(pos, b, 4)) return false;
    v = rd_le32(b);
    return true;
}
bool Reader::le64(uint64_t pos, uint64_t& v) {
    uint8_t b[8];
    if (!get(pos, b, 8)) return false;
    v = rd_le64(b);
    return true;
}

}  // namespace phoenix
