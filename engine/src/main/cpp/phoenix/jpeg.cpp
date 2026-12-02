// SPDX-License-Identifier: Apache-2.0
// JPEG validator.
//
// 1. Walks the marker segments by their length fields (so the EXIF thumbnail inside APP1 is skipped,
//    not mistaken for the end of the photo).
// 2. For baseline / extended sequential Huffman JPEGs (the format every phone camera writes), decodes
//    the Huffman entropy stream of every scan, block by block, without computing pixels: each MCU's
//    DC/AC codes must be valid codes of the declared tables, no block may exceed 64 coefficients,
//    every restart marker must arrive in sequence exactly at its interval, and the number of decoded
//    MCUs must equal the number the frame header implies. A file that passes this has a complete,
//    self-consistent compressed image; spliced-in foreign data almost never survives it.
// 3. Progressive / arithmetic JPEGs get the structural walk only (deepChecked = false).
// 4. Multi-Picture Format (APP2 "MPF") secondary images and Google/Samsung motion-photo videos
//    appended after EOI are included in the file length, so exported files are byte-exact.
#include <algorithm>

#include "formats.h"

namespace phoenix {
namespace {

struct Huff {
    bool present = false;
    uint8_t vals[256] = {};
    int32_t maxcode[18] = {};
    int32_t valptr[17] = {};
    int32_t mincode[17] = {};
    // 9-bit lookahead: (len << 8) | value, 0 = not resolvable within 9 bits
    uint16_t look[512] = {};

    bool build(const uint8_t counts[16], const uint8_t* v, int total) {
        if (total > 256) return false;
        memcpy(vals, v, size_t(total));
        int32_t code = 0;
        int k = 0;
        for (int l = 1; l <= 16; l++) {
            int n = counts[l - 1];
            valptr[l] = k;
            mincode[l] = code;
            code += n;
            k += n;
            if (code > (1 << l)) return false;  // over-subscribed: not a valid prefix code
            maxcode[l] = n ? code - 1 : -1;
            code <<= 1;
        }
        maxcode[17] = 0x7fffffff;
        memset(look, 0, sizeof(look));
        for (int l = 1; l <= 9; l++) {
            if (maxcode[l] < 0) continue;
            for (int32_t c = mincode[l]; c <= maxcode[l]; c++) {
                int shift = 9 - l;
                int base = c << shift;
                uint16_t entry = uint16_t((l << 8) | vals[valptr[l] + (c - mincode[l])]);
                for (int j = 0; j < (1 << shift); j++) look[base + j] = entry;
            }
        }
        present = true;
        return true;
    }
};

struct Component {
    int id = 0, h = 1, v = 1, tq = 0;
    int td = 0, ta = 0;  // set per scan
};

/** Entropy-coded segment bit reader that stops at markers and tracks padding exactly. */
class Bits {
public:
    Bits(Reader& r, uint64_t pos, uint64_t limit) : r_(r), pos_(pos), limit_(limit) {}

    bool atMarker() const { return marker_ >= 0; }
    int marker() const { return marker_; }
    uint64_t markerPos() const { return markerPos_; }
    uint64_t bytePos() const { return pos_; }
    bool eof() const { return eof_; }
    /** True once a decode consumed bits that were not real data (zero padding after a marker / EOF). */
    bool overrun() const { return overrun_; }
    int realBitsLeft() const { return nbits_ - padBits_; }

    void fill() {
        while (nbits_ <= 24) {
            if (marker_ >= 0 || eof_) {
                acc_ <<= 8;
                nbits_ += 8;
                padBits_ += 8;
                continue;
            }
            if (pos_ >= limit_) { eof_ = true; continue; }
            int b = r_.at(pos_);
            if (b < 0) { eof_ = true; continue; }
            if (b == 0xFF) {
                int nb = (pos_ + 1 < limit_) ? r_.at(pos_ + 1) : -1;
                if (nb < 0) { eof_ = true; continue; }
                if (nb == 0x00) {
                    pos_ += 2;
                } else if (nb == 0xFF) {
                    pos_ += 1;  // fill byte before a marker
                    continue;
                } else {
                    marker_ = nb;
                    markerPos_ = pos_;
                    continue;
                }
            } else {
                pos_ += 1;
            }
            acc_ = (acc_ << 8) | uint32_t(b);
            nbits_ += 8;
        }
    }

    uint32_t peek(int n) {
        if (nbits_ < n) fill();
        return (acc_ >> (nbits_ - n)) & ((1u << n) - 1);
    }

    void skip(int n) {
        nbits_ -= n;
        if (nbits_ < padBits_) overrun_ = true;
    }

    /** Huffman decode; returns -1 on an invalid code. */
    int decode(const Huff& h) {
        if (nbits_ < 25) fill();
        uint32_t look = (acc_ >> (nbits_ - 9)) & 0x1FF;
        uint16_t e = h.look[look];
        if (e) {
            skip(e >> 8);
            return e & 0xFF;
        }
        int32_t code = int32_t((acc_ >> (nbits_ - 10)) & 0x3FF);
        int l = 10;
        while (l <= 16 && code > h.maxcode[l]) {
            code = int32_t((acc_ >> (nbits_ - l - 1)) & ((1u << (l + 1)) - 1));
            l++;
        }
        if (l > 16) return -1;
        if (code < h.mincode[l]) return -1;
        int idx = h.valptr[l] + (code - h.mincode[l]);
        if (idx < 0 || idx > 255) return -1;
        skip(l);
        return h.vals[idx];
    }

    /**
     * After the last MCU of a scan: returns the position of the marker that must follow the
     * (at most 7) padding bits, or 0 if more entropy data follows.
     */
    uint64_t finish() {
        if (realBitsLeft() >= 8) return 0;
        if (marker_ >= 0) return markerPos_;
        // Remaining real bits are padding; the next stream bytes must be a marker (fill bytes allowed).
        uint64_t p = pos_;
        while (p + 1 < limit_ && r_.at(p) == 0xFF && r_.at(p + 1) == 0xFF) p++;
        if (p + 1 < limit_ && r_.at(p) == 0xFF) {
            int nb = r_.at(p + 1);
            if (nb > 0 && !(nb >= 0xD0 && nb <= 0xD7)) return p;
        }
        return 0;
    }

    /** Byte-align at a restart boundary and consume the expected RSTn marker. */
    bool restart(int expected) {
        // At most 7 real padding bits may remain (the encoder pads the last byte with 1-bits).
        if (realBitsLeft() >= 8) return false;
        if (realBitsLeft() > 0) {
            uint32_t pad = (acc_ >> padBits_) & ((1u << realBitsLeft()) - 1);
            if (pad != (1u << realBitsLeft()) - 1) return false;
        }
        if (marker_ < 0) {
            // Bits buffer was drained exactly at the byte boundary; the marker comes next.
            nbits_ = padBits_ = 0;
            acc_ = 0;
            fill();
            if (marker_ < 0 || realBitsLeft() > 0) return false;
        }
        if (marker_ != 0xD0 + (expected & 7)) return false;
        pos_ = markerPos_ + 2;
        marker_ = -1;
        nbits_ = padBits_ = 0;
        acc_ = 0;
        return true;
    }

private:
    Reader& r_;
    uint64_t pos_;
    uint64_t limit_;
    uint32_t acc_ = 0;
    int nbits_ = 0;
    int padBits_ = 0;
    int marker_ = -1;
    uint64_t markerPos_ = 0;
    bool eof_ = false;
    bool overrun_ = false;
};

/** Skips entropy-coded data structurally; returns position of the next real marker or 0. */
uint64_t skipEntropy(Reader& r, uint64_t p, uint64_t limit, bool& eof) {
    eof = false;
    while (p + 1 < limit) {
        int b = r.at(p);
        if (b < 0) break;
        if (b != 0xFF) { p++; continue; }
        int n = r.at(p + 1);
        if (n < 0) break;
        if (n == 0x00 || (n >= 0xD0 && n <= 0xD7)) { p += 2; continue; }
        if (n == 0xFF) { p++; continue; }
        return p;
    }
    eof = true;
    return 0;
}

bool isSof(int m) {
    return (m >= 0xC0 && m <= 0xCF) && m != 0xC4 && m != 0xC8 && m != 0xCC;
}

struct Frame {
    int type = -1;
    int width = 0, height = 0;
    int hmax = 1, vmax = 1;
    std::vector<Component> comps;
};

enum class ScanResult { Ok, Corrupt, Truncated };

/** Decodes one baseline scan. On return the reader is positioned at the next marker. */
ScanResult decodeScan(Bits& bits, const Frame& f, const std::vector<int>& scanComps, const Huff dc[4],
                      const Huff ac[4], int restartInterval, uint64_t& mcusDone, uint64_t& mcusTotal) {
    struct SC { int blocksPerMcu; int h, v; const Huff* dc; const Huff* ac; };
    std::vector<SC> sc;
    for (int ci : scanComps) {
        const Component& c = f.comps[size_t(ci)];
        if (!dc[c.td].present || !ac[c.ta].present) return ScanResult::Corrupt;
        sc.push_back({c.h * c.v, c.h, c.v, &dc[c.td], &ac[c.ta]});
    }
    uint64_t total;
    if (scanComps.size() == 1) {
        // Non-interleaved: one block per MCU, over the component's own block grid.
        const Component& c = f.comps[size_t(scanComps[0])];
        uint64_t cw = (uint64_t(f.width) * uint64_t(c.h) + uint64_t(f.hmax) - 1) / uint64_t(f.hmax);
        uint64_t ch = (uint64_t(f.height) * uint64_t(c.v) + uint64_t(f.vmax) - 1) / uint64_t(f.vmax);
        total = ((cw + 7) / 8) * ((ch + 7) / 8);
        sc[0].blocksPerMcu = 1;
    } else {
        uint64_t mx = (uint64_t(f.width) + 8u * uint64_t(f.hmax) - 1) / (8u * uint64_t(f.hmax));
        uint64_t my = (uint64_t(f.height) + 8u * uint64_t(f.vmax) - 1) / (8u * uint64_t(f.vmax));
        total = mx * my;
    }
    mcusTotal += total;
    int rst = 0;
    for (uint64_t m = 0; m < total; m++) {
        if (restartInterval > 0 && m > 0 && (m % uint64_t(restartInterval)) == 0) {
            if (!bits.restart(rst)) return bits.eof() ? ScanResult::Truncated : ScanResult::Corrupt;
            rst++;
        }
        for (const SC& s : sc) {
            for (int b = 0; b < s.blocksPerMcu; b++) {
                int t = bits.decode(*s.dc);
                if (t < 0 || t > 11) return bits.eof() ? ScanResult::Truncated : ScanResult::Corrupt;
                if (t) { bits.peek(t); bits.skip(t); }
                for (int k = 1; k < 64;) {
                    int rs = bits.decode(*s.ac);
                    if (rs < 0) return bits.eof() ? ScanResult::Truncated : ScanResult::Corrupt;
                    int run = rs >> 4, size = rs & 15;
                    if (size == 0) {
                        if (run == 15) { k += 16; if (k > 64) return ScanResult::Corrupt; continue; }
                        if (run != 0) return ScanResult::Corrupt;  // only EOB / ZRL have size 0
                        break;
                    }
                    if (size > 10) return ScanResult::Corrupt;
                    k += run;
                    if (k > 63) return ScanResult::Corrupt;
                    bits.peek(size);
                    bits.skip(size);
                    k++;
                }
            }
        }
        if (bits.overrun()) {
            // This MCU needed bits beyond the real data: the stream ended (or hit a marker) early.
            return bits.eof() ? ScanResult::Truncated : ScanResult::Corrupt;
        }
        mcusDone++;
    }
    return ScanResult::Ok;
}

struct ExifFacts { bool exif = false; bool thumb = false; };

ExifFacts parseExif(Reader& r, uint64_t tiff, uint64_t end) {
    ExifFacts f;
    f.exif = true;
    uint8_t hdr[8];
    if (tiff + 8 > end || !r.get(tiff, hdr, 8)) return f;
    bool le = hdr[0] == 'I' && hdr[1] == 'I';
    if (!le && !(hdr[0] == 'M' && hdr[1] == 'M')) return f;
    auto u16 = [&](uint64_t p, uint32_t& v) { return p + 2 <= end && (le ? r.le16(p, v) : r.be16(p, v)); };
    auto u32 = [&](uint64_t p, uint32_t& v) { return p + 4 <= end && (le ? r.le32(p, v) : r.be32(p, v)); };
    uint32_t ifd0 = le ? rd_le32(hdr + 4) : rd_be32(hdr + 4);
    uint32_t n = 0;
    if (!u16(tiff + ifd0, n) || n > 1000) return f;
    uint32_t ifd1 = 0;
    if (!u32(tiff + ifd0 + 2 + uint64_t(n) * 12, ifd1) || ifd1 == 0) return f;
    uint32_t n1 = 0;
    if (!u16(tiff + ifd1, n1) || n1 > 1000) return f;
    for (uint32_t i = 0; i < n1; i++) {
        uint32_t tag = 0;
        if (!u16(tiff + ifd1 + 2 + uint64_t(i) * 12, tag)) break;
        if (tag == 0x0201) f.thumb = true;  // JPEGInterchangeFormat: an embedded thumbnail
    }
    return f;
}

bool containsAscii(Reader& r, uint64_t from, uint64_t to, const char* needle) {
    size_t nl = strlen(needle);
    if (to - from > (1u << 20) || to - from < nl) return false;
    std::vector<uint8_t> buf(size_t(to - from));
    if (!r.get(from, buf.data(), buf.size())) return false;
    return std::search(buf.begin(), buf.end(), needle, needle + nl) != buf.end();
}

}  // namespace

MediaInfo analyzeJpeg(Reader& r, uint64_t off, uint64_t maxLen, int depth) {
    MediaInfo mi;
    mi.format = Format::Jpeg;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    if (r.at(off) != 0xFF || r.at(off + 1) != 0xD8 || r.at(off + 2) != 0xFF) return mi;

    Frame frame;
    Huff dc[4], ac[4];
    bool dqt = false, sos = false, scanFailed = false;
    bool baseline = false;
    int restartInterval = 0;
    bool mpf = false, motion = false;
    uint64_t mpfEnd = 0;
    uint64_t mcusDone = 0, mcusTotal = 0;
    bool deep = true;  // stays true only if every scan was decoded

    uint64_t p = off + 2;
    for (int guard = 0; guard < 100000; guard++) {
        if (p >= limit) { mi.integrity = Integrity::Truncated; mi.length = limit - off; mi.note("ends before EOI"); return mi; }
        int b = r.at(p);
        if (b < 0) { mi.integrity = Integrity::Truncated; mi.length = p - off; return mi; }
        if (b != 0xFF) {
            mi.integrity = sos ? Integrity::Corrupt : Integrity::Invalid;
            mi.length = p - off;
            mi.note("expected marker");
            return mi;
        }
        int m = r.at(p + 1);
        if (m < 0) { mi.integrity = Integrity::Truncated; mi.length = p - off; return mi; }
        if (m == 0xFF) { p++; continue; }
        if (m == 0xD9) {  // EOI
            uint64_t end = p + 2;
            if (!sos || frame.type < 0) {
                mi.integrity = Integrity::Invalid;
                mi.note("EOI without frame/scan");
                mi.length = end - off;
                return mi;
            }
            mi.length = end - off;
            mi.width = frame.width;
            mi.height = frame.height;
            mi.integrity = scanFailed ? Integrity::Corrupt : Integrity::Complete;
            mi.deepChecked = deep && baseline;
            mi.unitsVerified = mcusDone;
            mi.unitsExpected = mcusTotal;
            if (!dqt) mi.note("no quantization table");
            // Secondary MPF images (gain maps, depth maps) live right after the primary EOI.
            if (mpf && mpfEnd > end && mpfEnd <= limit && depth == 0) {
                if (r.at(end) == 0xFF && r.at(end + 1) == 0xD8) {
                    mi.length = mpfEnd - off;
                    mi.note("includes MPF secondary image(s)");
                    end = mpfEnd;
                }
            }
            // Motion photo: an MP4 appended after the image(s).
            if (motion && depth == 0 && end + 12 <= limit) {
                uint8_t box[8];
                if (r.get(end, box, 8) && memcmp(box + 4, "ftyp", 4) == 0) {
                    MediaInfo v = analyzeIsoBmff(r, end, limit - end);
                    if (v.integrity == Integrity::Complete) {
                        mi.length = end + v.length - off;
                        mi.note("includes embedded motion-photo video");
                    } else {
                        // The still image is complete; the appended clip is not and is left out.
                        mi.note("embedded motion-photo video incomplete (not included)");
                    }
                }
            }
            return mi;
        }
        if (m == 0xD8 || (m >= 0xD0 && m <= 0xD7) || m == 0x00) {
            mi.integrity = sos ? Integrity::Corrupt : Integrity::Invalid;
            mi.length = p - off;
            mi.note("unexpected marker");
            return mi;
        }
        if (m == 0x01) { p += 2; continue; }
        uint32_t len = 0;
        if (!r.be16(p + 2, len)) { mi.integrity = Integrity::Truncated; mi.length = limit - off; return mi; }
        if (len < 2) { mi.integrity = sos ? Integrity::Corrupt : Integrity::Invalid; mi.length = p - off; return mi; }
        uint64_t seg = p + 4, segEnd = p + 2 + len;
        if (segEnd > limit) { mi.integrity = Integrity::Truncated; mi.length = limit - off; mi.note("segment past end"); return mi; }

        if (isSof(m)) {
            if (frame.type >= 0) { mi.integrity = Integrity::Corrupt; mi.length = p - off; mi.note("second SOF"); return mi; }
            uint8_t h[6];
            if (len < 8 || !r.get(seg, h, 6)) { mi.integrity = Integrity::Invalid; return mi; }
            frame.type = m;
            frame.height = int(rd_be16(h + 1));
            frame.width = int(rd_be16(h + 3));
            int nf = h[5];
            if (nf < 1 || nf > 4 || len != 8u + 3u * uint32_t(nf) || frame.width == 0) {
                mi.integrity = Integrity::Invalid;
                mi.note("bad SOF");
                return mi;
            }
            for (int i = 0; i < nf; i++) {
                uint8_t c[3];
                if (!r.get(seg + 6 + uint64_t(i) * 3, c, 3)) { mi.integrity = Integrity::Truncated; return mi; }
                Component comp;
                comp.id = c[0];
                comp.h = c[1] >> 4;
                comp.v = c[1] & 15;
                comp.tq = c[2];
                if (comp.h < 1 || comp.h > 4 || comp.v < 1 || comp.v > 4 || comp.tq > 3) {
                    mi.integrity = Integrity::Invalid;
                    mi.note("bad sampling factors");
                    return mi;
                }
                frame.hmax = std::max(frame.hmax, comp.h);
                frame.vmax = std::max(frame.vmax, comp.v);
                frame.comps.push_back(comp);
            }
            baseline = (m == 0xC0 || m == 0xC1) && frame.height > 0;
            if (m == 0xC2) mi.codec = "progressive";
            else if (baseline) mi.codec = "baseline";
            else mi.codec = "sof" + std::to_string(m - 0xC0);
        } else if (m == 0xC4) {  // DHT
            uint64_t q = seg;
            while (q < segEnd) {
                uint8_t th[17];
                if (q + 17 > segEnd || !r.get(q, th, 17)) { mi.integrity = Integrity::Invalid; return mi; }
                int tc = th[0] >> 4, id = th[0] & 15;
                int total = 0;
                for (int i = 0; i < 16; i++) total += th[1 + i];
                if (tc > 1 || id > 3 || total > 256 || q + 17 + uint64_t(total) > segEnd) {
                    mi.integrity = Integrity::Invalid;
                    mi.note("bad DHT");
                    return mi;
                }
                uint8_t vals[256];
                if (!r.get(q + 17, vals, size_t(total))) { mi.integrity = Integrity::Truncated; return mi; }
                Huff& t = tc == 0 ? dc[id] : ac[id];
                if (!t.build(th + 1, vals, total)) { mi.integrity = Integrity::Invalid; mi.note("invalid Huffman table"); return mi; }
                q += 17 + uint64_t(total);
            }
        } else if (m == 0xDB) {
            dqt = true;
        } else if (m == 0xDD) {
            uint32_t ri = 0;
            if (len == 4 && r.be16(seg, ri)) restartInterval = int(ri);
        } else if (m == 0xE1 && len >= 8) {
            uint8_t id[6];
            if (r.get(seg, id, 6)) {
                if (memcmp(id, "Exif\0\0", 6) == 0) {
                    ExifFacts ef = parseExif(r, seg + 6, segEnd);
                    if (ef.thumb) mi.hasEmbeddedThumbnail = true;
                } else if (memcmp(id, "http:/", 6) == 0) {
                    if (containsAscii(r, seg, segEnd, "MotionPhoto") || containsAscii(r, seg, segEnd, "MicroVideo"))
                        motion = true;
                }
            }
        } else if (m == 0xE2 && len >= 16 && depth == 0) {
            uint8_t id[4];
            if (r.get(seg, id, 4) && memcmp(id, "MPF\0", 4) == 0) {
                // MP Extensions: TIFF header at seg+4; MPEntry (tag B002) offsets relative to it.
                uint64_t tiff = seg + 4;
                uint8_t th[8];
                if (r.get(tiff, th, 8)) {
                    bool le = th[0] == 'I';
                    auto g16 = [&](uint64_t a, uint32_t& v) { return a + 2 <= segEnd && (le ? r.le16(a, v) : r.be16(a, v)); };
                    auto g32 = [&](uint64_t a, uint32_t& v) { return a + 4 <= segEnd && (le ? r.le32(a, v) : r.be32(a, v)); };
                    uint32_t ifd = le ? rd_le32(th + 4) : rd_be32(th + 4), n = 0;
                    if (g16(tiff + ifd, n) && n < 64) {
                        for (uint32_t i = 0; i < n; i++) {
                            uint64_t e = tiff + ifd + 2 + uint64_t(i) * 12;
                            uint32_t tag = 0, cnt = 0, val = 0;
                            if (!g16(e, tag) || !g32(e + 4, cnt) || !g32(e + 8, val)) break;
                            if (tag != 0xB002 || cnt % 16 != 0 || cnt > 16 * 32) continue;
                            for (uint32_t k = 0; k < cnt / 16; k++) {
                                uint32_t sz = 0, ofs = 0;
                                if (!g32(tiff + val + uint64_t(k) * 16 + 4, sz) || !g32(tiff + val + uint64_t(k) * 16 + 8, ofs)) break;
                                if (ofs == 0) continue;  // primary image
                                uint64_t ee = tiff + uint64_t(ofs) + sz;
                                if (ee > mpfEnd) mpfEnd = ee;
                            }
                            mpf = mpfEnd > 0;
                        }
                    }
                }
            }
        } else if (m == 0xDA) {  // SOS
            if (frame.type < 0) { mi.integrity = Integrity::Invalid; mi.note("SOS before SOF"); return mi; }
            uint32_t ns = 0;
            if (!r.u8(seg, ns) || ns < 1 || ns > 4 || len != 6 + 2 * ns) { mi.integrity = sos ? Integrity::Corrupt : Integrity::Invalid; mi.length = p - off; return mi; }
            std::vector<int> scanComps;
            for (uint32_t i = 0; i < ns; i++) {
                uint8_t c[2];
                if (!r.get(seg + 1 + i * 2, c, 2)) { mi.integrity = Integrity::Truncated; return mi; }
                int idx = -1;
                for (size_t k = 0; k < frame.comps.size(); k++) if (frame.comps[k].id == c[0]) idx = int(k);
                if (idx < 0) { mi.integrity = sos ? Integrity::Corrupt : Integrity::Invalid; mi.note("scan references unknown component"); mi.length = p - off; return mi; }
                frame.comps[size_t(idx)].td = c[1] >> 4;
                frame.comps[size_t(idx)].ta = c[1] & 15;
                if (frame.comps[size_t(idx)].td > 3 || frame.comps[size_t(idx)].ta > 3) { mi.integrity = Integrity::Invalid; return mi; }
                scanComps.push_back(idx);
            }
            sos = true;
            if (baseline && !scanFailed) {
                Bits bits(r, segEnd, limit);
                ScanResult sr = decodeScan(bits, frame, scanComps, dc, ac, restartInterval, mcusDone, mcusTotal);
                if (sr == ScanResult::Ok) {
                    uint64_t next = bits.finish();
                    if (next == 0) {
                        // Entropy data continues after the last MCU the frame declares. No encoder
                        // writes that: the decoded blocks came (at least in part) from foreign data
                        // that happened to parse as Huffman codes. Treat it as damage near here.
                        uint64_t at = bits.bytePos();
                        mi.integrity = Integrity::Corrupt;
                        mi.width = frame.width;
                        mi.height = frame.height;
                        mi.deepChecked = true;
                        mi.unitsVerified = mcusDone > 0 ? mcusDone - 1 : 0;
                        mi.unitsExpected = mcusTotal;
                        mi.length = at - off;
                        mi.failHi = mi.length;
                        mi.failLo = mi.length > 65536 ? mi.length - 65536 : 0;
                        mi.note("compressed data continues after the last block: foreign data");
                        return mi;
                    } else {
                        p = next;
                    }
                    continue;
                }
                // Failed decode: the bytes up to the failure decode correctly.
                mi.width = frame.width;
                mi.height = frame.height;
                mi.deepChecked = true;
                mi.unitsVerified = mcusDone;
                mi.unitsExpected = mcusTotal;
                if (sr == ScanResult::Truncated) {
                    mi.integrity = Integrity::Truncated;
                    mi.length = limit - off;
                    mi.note("data ends inside the compressed image");
                } else {
                    mi.integrity = Integrity::Corrupt;
                    uint64_t at = bits.bytePos();
                    mi.length = (at > off ? at : limit) - off;
                    // Huffman desynchronisation is detected shortly after the damage starts.
                    mi.failHi = mi.length;
                    mi.failLo = mi.length > 24576 ? mi.length - 24576 : 0;
                    mi.note("compressed data invalid after " + std::to_string(mcusDone) + " of " +
                            std::to_string(mcusTotal) + " MCUs");
                }
                return mi;
            }
            deep = false;
            bool eof = false;
            uint64_t nm = skipEntropy(r, segEnd, limit, eof);
            if (eof) { mi.integrity = Integrity::Truncated; mi.length = limit - off; mi.width = frame.width; mi.height = frame.height; return mi; }
            p = nm;
            continue;
        }
        p = segEnd;
    }
    mi.integrity = Integrity::Corrupt;
    mi.note("too many markers");
    return mi;
}

}  // namespace phoenix
