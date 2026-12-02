// SPDX-License-Identifier: Apache-2.0
#include <algorithm>

#include "formats.h"

namespace phoenix {

Format quickMatch(const uint8_t* p, size_t n) {
    if (n < 16) return Format::Unknown;
    if (p[0] == 0xFF && p[1] == 0xD8 && p[2] == 0xFF) {
        uint8_t m = p[3];
        // APPn, DQT, DHT, SOF0..2, COM: what real encoders put first.
        if ((m >= 0xE0 && m <= 0xEF) || m == 0xDB || m == 0xC4 || m == 0xC0 || m == 0xC1 || m == 0xC2 || m == 0xFE)
            return Format::Jpeg;
        return Format::Unknown;
    }
    if (p[0] == 0x89 && p[1] == 'P' && p[2] == 'N' && p[3] == 'G' && p[4] == 0x0D && p[5] == 0x0A && p[6] == 0x1A && p[7] == 0x0A)
        return Format::Png;
    if (memcmp(p, "GIF8", 4) == 0 && (p[4] == '7' || p[4] == '9') && p[5] == 'a') return Format::Gif;
    if (memcmp(p, "RIFF", 4) == 0) {
        if (memcmp(p + 8, "WEBP", 4) == 0) return Format::WebP;
        if (memcmp(p + 8, "AVI ", 4) == 0) return Format::Avi;
        return Format::Unknown;
    }
    if (memcmp(p + 4, "ftyp", 4) == 0) {
        uint32_t sz = rd_be32(p);
        if (sz >= 16 && sz <= 4096 && (sz % 4) == 0) return Format::Mp4;  // refined by the analyzer
        return Format::Unknown;
    }
    if (p[0] == 0x1A && p[1] == 0x45 && p[2] == 0xDF && p[3] == 0xA3) return Format::Mkv;
    return Format::Unknown;
}

namespace {
MediaInfo dispatch(Reader& r, uint64_t off, uint64_t maxLen, Format hint) {
    switch (hint) {
        case Format::Jpeg: return analyzeJpeg(r, off, maxLen);
        case Format::Png: return analyzePng(r, off, maxLen);
        case Format::Gif: return analyzeGif(r, off, maxLen);
        case Format::WebP:
        case Format::Avi: return analyzeRiff(r, off, maxLen);
        case Format::Mp4:
        case Format::Mov:
        case Format::ThreeGp:
        case Format::Heic:
        case Format::Avif:
        case Format::M4a: return analyzeIsoBmff(r, off, maxLen);
        case Format::Mkv:
        case Format::WebM: return analyzeEbml(r, off, maxLen);
        default: return MediaInfo{};
    }
}
}  // namespace

MediaInfo analyzeFormat(Reader& r, uint64_t off, uint64_t maxLen, Format hint) {
    MediaInfo mi = dispatch(r, off, maxLen, hint);
    // Defense in depth: a reported length can never exceed the bytes actually available.
    uint64_t avail = off < r.size() ? std::min<uint64_t>(r.size() - off, maxLen) : 0;
    if (mi.length > avail) {
        mi.length = avail;
        if (mi.integrity == Integrity::Complete) mi.integrity = Integrity::Truncated;
    }
    return mi;
}

MediaInfo analyzeAt(Reader& r, uint64_t off, uint64_t maxLen) {
    uint8_t head[16];
    if (!r.get(off, head, 16)) return MediaInfo{};
    Format f = quickMatch(head, 16);
    if (f == Format::Unknown) return MediaInfo{};
    return analyzeFormat(r, off, maxLen, f);
}

}  // namespace phoenix
