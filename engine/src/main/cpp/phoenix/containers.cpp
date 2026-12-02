// SPDX-License-Identifier: Apache-2.0
// PNG (chunk walk + CRC of every chunk), GIF (block walk to trailer), RIFF (WebP / AVI chunk walk),
// EBML (Matroska / WebM element walk).
#include <algorithm>

#include "formats.h"

namespace phoenix {

uint32_t crc32(const uint8_t* data, size_t n, uint32_t crc) {
    static uint32_t table[256];
    static std::atomic<bool> ready{false};
    if (!ready.load(std::memory_order_acquire)) {
        for (uint32_t i = 0; i < 256; i++) {
            uint32_t c = i;
            for (int k = 0; k < 8; k++) c = (c & 1) ? 0xEDB88320u ^ (c >> 1) : c >> 1;
            table[i] = c;
        }
        ready.store(true, std::memory_order_release);
    }
    crc = ~crc;
    for (size_t i = 0; i < n; i++) crc = table[(crc ^ data[i]) & 0xFF] ^ (crc >> 8);
    return ~crc;
}

namespace {
bool isAlpha(uint8_t c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }
}

// ---------------------------------------------------------------------------------------------- PNG

MediaInfo analyzePng(Reader& r, uint64_t off, uint64_t maxLen) {
    static const uint8_t sig[8] = {0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    MediaInfo mi;
    mi.format = Format::Png;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    uint8_t s[8];
    if (!r.get(off, s, 8) || memcmp(s, sig, 8) != 0) return mi;
    uint64_t p = off + 8;
    bool ihdr = false, idat = false;
    std::vector<uint8_t> buf;
    for (int guard = 0; guard < 1000000; guard++) {
        uint8_t h[8];
        if (p + 12 > limit || !r.get(p, h, 8)) {
            mi.integrity = ihdr ? Integrity::Truncated : Integrity::Invalid;
            mi.length = limit - off;
            return mi;
        }
        uint32_t len = rd_be32(h);
        if (len > 0x7FFFFFFFu || !isAlpha(h[4]) || !isAlpha(h[5]) || !isAlpha(h[6]) || !isAlpha(h[7])) {
            mi.integrity = ihdr ? Integrity::Corrupt : Integrity::Invalid;
            mi.length = p - off;
            mi.note("bad chunk header");
            return mi;
        }
        if (!ihdr && memcmp(h + 4, "IHDR", 4) != 0) { mi.note("first chunk not IHDR"); return mi; }
        uint64_t end = p + 12 + len;
        if (end > limit) {
            mi.integrity = Integrity::Truncated;
            mi.length = limit - off;
            mi.note("chunk past end of data");
            return mi;
        }
        // CRC covers type + data. Stream it in 256 KiB pieces.
        uint32_t crc = crc32(h + 4, 4);
        uint64_t q = p + 8, qe = p + 8 + len;
        buf.resize(256 * 1024);
        while (q < qe) {
            size_t n = size_t(std::min<uint64_t>(buf.size(), qe - q));
            if (!r.get(q, buf.data(), n)) { mi.integrity = Integrity::Truncated; mi.length = limit - off; return mi; }
            crc = crc32(buf.data(), n, crc);
            q += n;
        }
        uint32_t stored = 0;
        if (!r.be32(qe, stored)) { mi.integrity = Integrity::Truncated; mi.length = limit - off; return mi; }
        mi.unitsExpected++;
        if (stored != crc) {
            mi.integrity = ihdr ? Integrity::Corrupt : Integrity::Invalid;
            mi.length = p - off;
            mi.deepChecked = true;
            mi.failLo = p - off;          // the damage is somewhere inside this chunk
            mi.failHi = end - off;
            mi.note(std::string("CRC mismatch in ") + std::string(reinterpret_cast<char*>(h + 4), 4) + " chunk");
            return mi;
        }
        mi.unitsVerified++;
        if (memcmp(h + 4, "IHDR", 4) == 0) {
            uint8_t d[8];
            if (len != 13 || !r.get(p + 8, d, 8)) { mi.note("bad IHDR"); return mi; }
            mi.width = int32_t(rd_be32(d));
            mi.height = int32_t(rd_be32(d + 4));
            ihdr = true;
        } else if (memcmp(h + 4, "IDAT", 4) == 0) {
            idat = true;
        } else if (memcmp(h + 4, "acTL", 4) == 0) {
            mi.codec = "apng";
        } else if (memcmp(h + 4, "IEND", 4) == 0) {
            mi.length = end - off;
            mi.integrity = idat ? Integrity::Complete : Integrity::Corrupt;
            if (!idat) mi.note("no image data");
            mi.deepChecked = true;
            return mi;
        }
        p = end;
    }
    mi.integrity = Integrity::Corrupt;
    return mi;
}

// ---------------------------------------------------------------------------------------------- GIF

MediaInfo analyzeGif(Reader& r, uint64_t off, uint64_t maxLen) {
    MediaInfo mi;
    mi.format = Format::Gif;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    uint8_t h[13];
    if (!r.get(off, h, 13) || memcmp(h, "GIF8", 4) != 0 || (h[4] != '7' && h[4] != '9') || h[5] != 'a') return mi;
    mi.width = int32_t(rd_le16(h + 6));
    mi.height = int32_t(rd_le16(h + 8));
    if (mi.width == 0 || mi.height == 0) return mi;
    uint64_t p = off + 13;
    if (h[10] & 0x80) p += 3u * (1u << ((h[10] & 7) + 1));
    int frames = 0;
    auto subBlocks = [&](uint64_t& q) -> int {  // 1 ok, 0 truncated, -1 corrupt
        for (int g = 0; g < 10000000; g++) {
            int n = (q < limit) ? r.at(q) : -1;
            if (n < 0) return 0;
            q += 1 + uint64_t(n);
            if (n == 0) return 1;
            if (q > limit) return 0;
        }
        return -1;
    };
    for (int guard = 0; guard < 1000000; guard++) {
        int b = (p < limit) ? r.at(p) : -1;
        if (b < 0) { mi.integrity = frames ? Integrity::Truncated : Integrity::Invalid; mi.length = limit - off; return mi; }
        if (b == 0x3B) {
            mi.length = p + 1 - off;
            mi.integrity = frames ? Integrity::Complete : Integrity::Corrupt;
            mi.unitsVerified = mi.unitsExpected = uint64_t(frames);
            if (frames > 1) mi.codec = "animated";
            return mi;
        }
        if (b == 0x21) {
            p += 2;
            int s = subBlocks(p);
            if (s <= 0) { mi.integrity = s == 0 ? Integrity::Truncated : Integrity::Corrupt; mi.length = limit - off; return mi; }
        } else if (b == 0x2C) {
            uint8_t d[10];
            if (!r.get(p, d, 10)) { mi.integrity = Integrity::Truncated; mi.length = limit - off; return mi; }
            p += 10;
            if (d[9] & 0x80) p += 3u * (1u << ((d[9] & 7) + 1));
            int lzw = (p < limit) ? r.at(p) : -1;
            if (lzw < 0) { mi.integrity = Integrity::Truncated; mi.length = limit - off; return mi; }
            if (lzw < 2 || lzw > 12) { mi.integrity = frames ? Integrity::Corrupt : Integrity::Invalid; mi.length = std::min(p, limit) - off; return mi; }
            p++;
            int s = subBlocks(p);
            if (s <= 0) { mi.integrity = s == 0 ? Integrity::Truncated : Integrity::Corrupt; mi.length = limit - off; return mi; }
            frames++;
        } else {
            mi.integrity = frames ? Integrity::Corrupt : Integrity::Invalid;
            mi.length = p - off;
            mi.note("unknown block");
            return mi;
        }
    }
    mi.integrity = Integrity::Corrupt;
    return mi;
}

// --------------------------------------------------------------------------------------------- RIFF

MediaInfo analyzeRiff(Reader& r, uint64_t off, uint64_t maxLen) {
    MediaInfo mi;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    uint8_t h[12];
    if (!r.get(off, h, 12) || memcmp(h, "RIFF", 4) != 0) return mi;
    bool webp = memcmp(h + 8, "WEBP", 4) == 0;
    bool avi = memcmp(h + 8, "AVI ", 4) == 0;
    if (!webp && !avi) return mi;
    mi.format = webp ? Format::WebP : Format::Avi;
    uint64_t riffEnd = off + 8 + uint64_t(rd_le32(h + 4));
    if (rd_le32(h + 4) < 12) return mi;

    // Walk the chunks of one RIFF form.
    auto walk = [&](uint64_t start, uint64_t end, bool top, int depth, auto& self) -> Integrity {
        uint64_t p = start;
        int chunks = 0;
        while (p + 8 <= end) {
            uint8_t c[12];
            if (p + 8 > limit || !r.get(p, c, 8)) return Integrity::Truncated;
            for (int i = 0; i < 4; i++) if (c[i] < 0x20 || c[i] > 0x7E) return chunks ? Integrity::Corrupt : Integrity::Invalid;
            uint64_t sz = rd_le32(c + 4);
            uint64_t ce = p + 8 + sz + (sz & 1);
            if (ce > end + 1) return Integrity::Corrupt;  // chunk overruns its parent
            if (std::min(ce, end) > limit) return Integrity::Truncated;
            chunks++;
            if (webp && top) {
                uint8_t d[10];
                if (memcmp(c, "VP8 ", 4) == 0 && sz >= 10 && r.get(p + 8, d, 10)) {
                    if (d[3] == 0x9D && d[4] == 0x01 && d[5] == 0x2A) {
                        mi.width = int32_t(rd_le16(d + 6) & 0x3FFF);
                        mi.height = int32_t(rd_le16(d + 8) & 0x3FFF);
                    }
                    mi.codec = "lossy";
                } else if (memcmp(c, "VP8L", 4) == 0 && sz >= 5 && r.get(p + 8, d, 5)) {
                    if (d[0] == 0x2F) {
                        uint32_t b = rd_le32(d + 1);
                        mi.width = int32_t((b & 0x3FFF) + 1);
                        mi.height = int32_t(((b >> 14) & 0x3FFF) + 1);
                    }
                    mi.codec = "lossless";
                } else if (memcmp(c, "VP8X", 4) == 0 && sz >= 10 && r.get(p + 8, d, 10)) {
                    mi.width = int32_t((d[4] | (d[5] << 8) | (d[6] << 16)) + 1);
                    mi.height = int32_t((d[7] | (d[8] << 8) | (d[9] << 16)) + 1);
                    if (d[0] & 0x02) mi.codec = "animated";
                }
            }
            if (avi && depth < 4 && memcmp(c, "LIST", 4) == 0 && sz >= 4) {
                uint8_t lt[4];
                if (r.get(p + 8, lt, 4) && memcmp(lt, "movi", 4) != 0) {
                    Integrity s = self(p + 12, p + 8 + sz, false, depth + 1, self);
                    if (s != Integrity::Complete) return s == Integrity::Invalid ? Integrity::Corrupt : s;
                } else if (memcmp(lt, "movi", 4) == 0) {
                    mi.hasVideo = true;
                }
            }
            if (avi && memcmp(c, "avih", 4) == 0 && sz >= 40) {
                uint8_t d[40];
                if (r.get(p + 8, d, 40)) {
                    mi.width = int32_t(rd_le32(d + 32));
                    mi.height = int32_t(rd_le32(d + 36));
                    uint32_t usPerFrame = rd_le32(d), frames = rd_le32(d + 16);
                    if (usPerFrame) mi.durationMs = int64_t(uint64_t(usPerFrame) * frames / 1000);
                }
            }
            if (avi && memcmp(c, "idx1", 4) == 0) mi.indexPresent = true;
            p = ce;
        }
        return Integrity::Complete;
    };
    if (avi) mi.indexPresent = false;
    Integrity in = walk(off + 12, riffEnd, true, 0, walk);
    uint64_t end = riffEnd + (riffEnd & 1 ? 0 : 0);
    if (in == Integrity::Complete && avi) {
        // OpenDML: AVIX continuation RIFFs directly follow the first one.
        for (int k = 0; k < 1024; k++) {
            uint8_t x[12];
            if (!r.get(end, x, 12) || memcmp(x, "RIFF", 4) != 0 || memcmp(x + 8, "AVIX", 4) != 0) break;
            uint64_t xe = end + 8 + uint64_t(rd_le32(x + 4));
            if (xe > limit) { in = Integrity::Truncated; break; }
            end = xe;
            mi.indexPresent = true;  // OpenDML uses indx super-indexes
        }
    }
    mi.integrity = in;
    mi.length = (in == Integrity::Complete ? end : limit) - off;
    if (in == Integrity::Truncated) mi.length = std::min(riffEnd, limit) - off;
    if (mi.integrity == Integrity::Complete && webp && mi.width == 0) {
        mi.integrity = Integrity::Corrupt;
        mi.note("no image chunk");
    }
    if (avi && in == Integrity::Complete && !mi.indexPresent) mi.note("no idx1 index");
    return mi;
}

// --------------------------------------------------------------------------------------------- EBML

namespace {
/** Reads an EBML variable-length integer. Returns length in bytes (0 on error). */
int vint(Reader& r, uint64_t p, uint64_t& value, bool keepMarker, bool& unknown) {
    int b = r.at(p);
    if (b <= 0) return 0;
    int len = 1;
    while (len <= 8 && !(b & (0x80 >> (len - 1)))) len++;
    if (len > 8) return 0;
    uint64_t v = keepMarker ? uint64_t(b) : uint64_t(b & (0xFF >> len));
    bool allOnes = (uint64_t(b & (0xFF >> len)) == uint64_t(0xFF >> len));
    for (int i = 1; i < len; i++) {
        int c = r.at(p + uint64_t(i));
        if (c < 0) return 0;
        v = (v << 8) | uint64_t(c);
        if (c != 0xFF) allOnes = false;
    }
    unknown = !keepMarker && allOnes;
    value = v;
    return len;
}
}  // namespace

MediaInfo analyzeEbml(Reader& r, uint64_t off, uint64_t maxLen) {
    MediaInfo mi;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    uint8_t h[4];
    if (!r.get(off, h, 4) || rd_be32(h) != 0x1A45DFA3u) return mi;
    uint64_t id = 0, sz = 0;
    bool unk = false;
    int il = vint(r, off, id, true, unk);
    int sl = il ? vint(r, off + uint64_t(il), sz, false, unk) : 0;
    if (!sl || unk || sz > 4096) return mi;
    uint64_t hdrEnd = off + uint64_t(il + sl) + sz;
    // DocType (0x4282) inside the header.
    mi.format = Format::Mkv;
    for (uint64_t p = off + uint64_t(il + sl); p < hdrEnd;) {
        uint64_t cid = 0, cs = 0;
        bool u = false;
        int a = vint(r, p, cid, true, u);
        int b = a ? vint(r, p + uint64_t(a), cs, false, u) : 0;
        if (!b || u) return mi;
        if (cid == 0x4282 && cs <= 16) {
            char dt[17] = {};
            r.get(p + uint64_t(a + b), dt, size_t(cs));
            if (strcmp(dt, "webm") == 0) mi.format = Format::WebM;
            else if (strcmp(dt, "matroska") != 0) return mi;
        }
        p += uint64_t(a + b) + cs;
    }
    uint64_t p = hdrEnd;
    uint64_t segId = 0, segSize = 0;
    bool segUnknown = false;
    il = vint(r, p, segId, true, unk);
    sl = il ? vint(r, p + uint64_t(il), segSize, false, segUnknown) : 0;
    if (!sl || segId != 0x18538067) {
        mi.integrity = p >= limit ? Integrity::Truncated : Integrity::Corrupt;
        mi.length = p - off;
        return mi;
    }
    uint64_t segStart = p + uint64_t(il + sl);
    uint64_t segEnd = segUnknown ? limit : segStart + segSize;
    // Walk the Segment's top-level children (and descend into Tracks for dimensions).
    static const uint64_t topIds[] = {0x114D9B74, 0x1549A966, 0x1654AE6B, 0x1F43B675, 0x1C53BB6B,
                                      0x1941A469, 0x1043A770, 0x1254C367, 0xEC, 0xBF};
    uint64_t q = segStart;
    bool clusters = false;
    while (q < segEnd) {
        uint64_t cid = 0, cs = 0;
        bool u = false;
        int a = vint(r, q, cid, true, u);
        int b = a ? vint(r, q + uint64_t(a), cs, false, u) : 0;
        if (!b) break;
        bool known = std::find(std::begin(topIds), std::end(topIds), cid) != std::end(topIds);
        if (!known) {
            if (segUnknown) break;  // end of an unknown-size segment
            mi.integrity = Integrity::Corrupt;
            mi.length = q - off;
            mi.note("unknown element in segment");
            return mi;
        }
        uint64_t body = q + uint64_t(a + b);
        if (u) {
            // Unknown-size cluster (live streaming): cannot be bounded structurally.
            mi.integrity = Integrity::Truncated;
            mi.length = limit - off;
            mi.note("unknown-size element; length not determinable");
            return mi;
        }
        if (cid == 0x1F43B675) clusters = true;
        if (cid == 0x1654AE6B) {  // Tracks: find PixelWidth/Height
            std::vector<std::pair<uint64_t, uint64_t>> stack{{body, body + cs}};
            int guard = 0;
            while (!stack.empty() && guard++ < 10000) {
                auto [s, e] = stack.back();
                stack.pop_back();
                for (uint64_t t = s; t < e && t < limit;) {
                    uint64_t tid = 0, ts = 0;
                    bool tu = false;
                    int ta = vint(r, t, tid, true, tu);
                    int tb = ta ? vint(r, t + uint64_t(ta), ts, false, tu) : 0;
                    if (!tb || tu) break;
                    uint64_t tbody = t + uint64_t(ta + tb);
                    if ((tid == 0xAE || tid == 0xE0) && stack.size() < 8) stack.push_back({tbody, tbody + ts});
                    if ((tid == 0xB0 || tid == 0xBA) && ts <= 4) {
                        uint64_t v = 0;
                        for (uint64_t k = 0; k < ts; k++) v = (v << 8) | uint64_t(std::max(0, r.at(tbody + k)));
                        if (tid == 0xB0) mi.width = int32_t(v); else mi.height = int32_t(v);
                        mi.hasVideo = true;
                    }
                    if (tid == 0xE1) mi.hasAudio = true;
                    t = tbody + ts;
                }
            }
        }
        q = body + cs;
    }
    if (q > limit || (segUnknown && q >= limit && !clusters)) {
        mi.integrity = Integrity::Truncated;
        mi.length = std::min(q, limit) - off;
        return mi;
    }
    mi.length = q - off;
    mi.integrity = clusters ? Integrity::Complete : Integrity::Corrupt;
    if (!clusters) mi.note("no clusters");
    if (segUnknown) mi.note("segment size unknown; length from element walk");
    return mi;
}

}  // namespace phoenix
