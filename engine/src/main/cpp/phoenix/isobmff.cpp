// SPDX-License-Identifier: Apache-2.0
// ISO Base Media File Format validator: MP4, MOV (QuickTime), 3GP, HEIC/HEIF, AVIF.
//
// Length: sum of the top-level boxes from ftyp until the structure ends.
// Video deep check: every sample referenced by the sample tables (stsc + stsz + stco/co64) must lie
//   inside an mdat payload, and for H.264/H.265 tracks every sample must be an exact chain of
//   length-prefixed NAL units with a clear forbidden-zero bit. Overwritten or spliced regions break
//   the chain at the first damaged sample, which is reported.
// HEIF deep check: every iloc extent must lie inside the file; HEVC-coded items must be exact NAL
//   chains.
#include <algorithm>

#include "formats.h"

namespace phoenix {
namespace {

constexpr int kMaxDepth = 10;
constexpr uint64_t kMaxTableEntries = 20u * 1000u * 1000u;

uint32_t fourcc(const char* s) { return rd_be32(reinterpret_cast<const uint8_t*>(s)); }

bool printable4(uint32_t t) {
    for (int i = 0; i < 4; i++) {
        uint8_t c = uint8_t(t >> (24 - 8 * i));
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ' ' || c == 0xA9 || c == '_' || c == '-'))
            return false;
    }
    return true;
}

struct Box {
    uint32_t type = 0;
    uint64_t start = 0;    // first byte of header
    uint64_t payload = 0;  // first byte after header
    uint64_t end = 0;      // exclusive
    bool toEnd = false;    // size == 0
};

/** Reads a box header at p within [p, parentEnd). Returns false if malformed. */
bool readBox(Reader& r, uint64_t p, uint64_t parentEnd, Box& b) {
    uint8_t h[16];
    if (p + 8 > parentEnd || !r.get(p, h, 8)) return false;
    uint64_t size = rd_be32(h);
    b.type = rd_be32(h + 4);
    b.start = p;
    b.payload = p + 8;
    b.toEnd = false;
    if (size == 1) {
        uint64_t large = 0;
        if (p + 16 > parentEnd || !r.be64(p + 8, large)) return false;
        if (large < 16) return false;
        size = large;
        b.payload = p + 16;
    } else if (size == 0) {
        b.toEnd = true;
        size = parentEnd - p;
    } else if (size < 8) {
        return false;
    }
    if (b.type == fourcc("uuid")) b.payload += 16;
    b.end = p + size;
    if (b.end < p) return false;  // overflow
    return b.payload <= b.end;
}

struct Track {
    uint32_t handler = 0;
    uint32_t sampleEntry = 0;
    int nalLenSize = 0;  // 0 = not a NAL-length-prefixed codec
    int32_t width = 0, height = 0;
    uint32_t timescale = 0;
    uint64_t duration = 0;
    uint32_t constSampleSize = 0;
    std::vector<uint32_t> sizes;
    uint64_t sampleCount = 0;
    std::vector<uint64_t> chunkOffsets;
    std::vector<std::pair<uint32_t, uint32_t>> stsc;  // first_chunk (1-based), samples_per_chunk
    bool fragmented = false;
};

struct Item {
    uint32_t id = 0;
    uint32_t type = 0;
    int construction = 0;
    std::vector<std::pair<uint64_t, uint64_t>> extents;  // absolute offset, length
    int nalLenSize = 4;
    int32_t width = 0, height = 0;
};

struct Ctx {
    Reader& r;
    uint64_t fileStart;
    MediaInfo& mi;
    std::vector<Track> tracks;
    std::vector<Item> items;
    uint32_t primaryItem = 0;
    bool hasThumbRef = false;
    uint32_t movieTimescale = 0;
    uint64_t movieDuration = 0;
    bool movieFragments = false;
};

bool fullBoxVersion(Reader& r, const Box& b, uint32_t& version) {
    return r.u8(b.payload, version);
}

void parseStbl(Ctx& c, Track& t, uint64_t s, uint64_t e);

void parseTrak(Ctx& c, uint64_t s, uint64_t e, int depth, Track& t) {
    Reader& r = c.r;
    for (uint64_t p = s; p + 8 <= e;) {
        Box b;
        if (!readBox(r, p, e, b) || b.end > e) return;
        uint32_t ty = b.type;
        if (depth < kMaxDepth && (ty == fourcc("mdia") || ty == fourcc("minf") || ty == fourcc("edts"))) {
            parseTrak(c, b.payload, b.end, depth + 1, t);
        } else if (ty == fourcc("stbl")) {
            parseStbl(c, t, b.payload, b.end);
        } else if (ty == fourcc("tkhd")) {
            uint32_t v = 0, w = 0, h = 0;
            if (fullBoxVersion(r, b, v)) {
                uint64_t wo = b.payload + (v == 1 ? 88 : 76);
                if (wo + 8 <= b.end && r.be32(wo, w) && r.be32(wo + 4, h)) {
                    t.width = int32_t(w >> 16);
                    t.height = int32_t(h >> 16);
                }
            }
        } else if (ty == fourcc("hdlr")) {
            uint32_t h = 0;
            // QuickTime also has a data-handler hdlr inside minf ('dhlr'/'alis'); keep the media one.
            if (t.handler == 0 && b.payload + 12 <= b.end && r.be32(b.payload + 8, h)) t.handler = h;
        } else if (ty == fourcc("mdhd")) {
            uint32_t v = 0, ts = 0;
            if (fullBoxVersion(r, b, v)) {
                if (v == 1) {
                    uint64_t d = 0;
                    if (b.payload + 32 <= b.end && r.be32(b.payload + 20, ts) && r.be64(b.payload + 24, d)) { t.timescale = ts; t.duration = d; }
                } else {
                    uint32_t d = 0;
                    if (b.payload + 20 <= b.end && r.be32(b.payload + 12, ts) && r.be32(b.payload + 16, d)) { t.timescale = ts; t.duration = d; }
                }
            }
        }
        p = b.end;
    }
}

void parseStbl(Ctx& c, Track& t, uint64_t s, uint64_t e) {
    Reader& r = c.r;
    for (uint64_t p = s; p + 8 <= e;) {
        Box b;
        if (!readBox(r, p, e, b) || b.end > e) return;
        uint32_t ty = b.type;
        uint32_t count = 0;
        if (ty == fourcc("stsd")) {
            Box se;
            if (r.be32(b.payload + 4, count) && count >= 1 && readBox(r, b.payload + 8, b.end, se) && se.end <= b.end) {
                t.sampleEntry = se.type;
                // VisualSampleEntry: 8-byte box header + 78 bytes, then child boxes.
                if (t.handler == fourcc("vide")) {
                    for (uint64_t q = se.start + 86; q + 8 <= se.end;) {
                        Box cb;
                        if (!readBox(r, q, se.end, cb) || cb.end > se.end) break;
                        uint32_t v = 0;
                        if (cb.type == fourcc("avcC") && r.u8(cb.payload + 4, v)) t.nalLenSize = int(v & 3) + 1;
                        if (cb.type == fourcc("hvcC") && r.u8(cb.payload + 21, v)) t.nalLenSize = int(v & 3) + 1;
                        q = cb.end;
                    }
                    if (t.nalLenSize == 3) t.nalLenSize = 0;  // invalid per spec
                }
            }
        } else if (ty == fourcc("stsz")) {
            uint32_t ss = 0;
            if (r.be32(b.payload + 4, ss) && r.be32(b.payload + 8, count) && count <= kMaxTableEntries) {
                t.constSampleSize = ss;
                t.sampleCount = count;
                if (ss == 0) {
                    if (b.payload + 12 + uint64_t(count) * 4 > b.end) return;
                    t.sizes.resize(count);
                    std::vector<uint8_t> raw(size_t(count) * 4);
                    if (!r.get(b.payload + 12, raw.data(), raw.size())) { t.sizes.clear(); return; }
                    for (uint32_t i = 0; i < count; i++) t.sizes[i] = rd_be32(raw.data() + size_t(i) * 4);
                }
            }
        } else if (ty == fourcc("stz2")) {
            uint32_t fs = 0;
            if (r.u8(b.payload + 7, fs) && r.be32(b.payload + 8, count) && count <= kMaxTableEntries && (fs == 4 || fs == 8 || fs == 16)) {
                t.sampleCount = count;
                t.sizes.resize(count);
                for (uint32_t i = 0; i < count; i++) {
                    uint32_t v = 0;
                    if (fs == 16) r.be16(b.payload + 12 + uint64_t(i) * 2, v);
                    else if (fs == 8) r.u8(b.payload + 12 + i, v);
                    else { r.u8(b.payload + 12 + i / 2, v); v = (i & 1) ? (v & 15) : (v >> 4); }
                    t.sizes[i] = v;
                }
            }
        } else if (ty == fourcc("stco") || ty == fourcc("co64")) {
            bool w = ty == fourcc("co64");
            if (r.be32(b.payload + 4, count) && count <= kMaxTableEntries &&
                b.payload + 8 + uint64_t(count) * (w ? 8 : 4) <= b.end) {
                std::vector<uint8_t> raw(size_t(count) * (w ? 8 : 4));
                if (!r.get(b.payload + 8, raw.data(), raw.size())) return;
                t.chunkOffsets.resize(count);
                for (uint32_t i = 0; i < count; i++) {
                    const uint8_t* q = raw.data() + size_t(i) * (w ? 8 : 4);
                    t.chunkOffsets[i] = w ? (uint64_t(rd_be32(q)) << 32) | rd_be32(q + 4) : rd_be32(q);
                }
            }
        } else if (ty == fourcc("stsc")) {
            if (r.be32(b.payload + 4, count) && count <= kMaxTableEntries && b.payload + 8 + uint64_t(count) * 12 <= b.end) {
                std::vector<uint8_t> raw(size_t(count) * 12);
                if (!r.get(b.payload + 8, raw.data(), raw.size())) return;
                for (uint32_t i = 0; i < count; i++)
                    t.stsc.push_back({rd_be32(raw.data() + size_t(i) * 12), rd_be32(raw.data() + size_t(i) * 12 + 4)});
            }
        }
        p = b.end;
    }
}

void parseMoov(Ctx& c, uint64_t s, uint64_t e) {
    Reader& r = c.r;
    for (uint64_t p = s; p + 8 <= e;) {
        Box b;
        if (!readBox(r, p, e, b) || b.end > e) return;
        if (b.type == fourcc("trak")) {
            Track t;
            parseTrak(c, b.payload, b.end, 0, t);
            c.tracks.push_back(std::move(t));
        } else if (b.type == fourcc("mvhd")) {
            uint32_t v = 0, ts = 0;
            if (fullBoxVersion(r, b, v)) {
                if (v == 1) {
                    uint64_t d = 0;
                    if (r.be32(b.payload + 20, ts) && r.be64(b.payload + 24, d)) { c.movieTimescale = ts; c.movieDuration = d; }
                } else {
                    uint32_t d = 0;
                    if (r.be32(b.payload + 12, ts) && r.be32(b.payload + 16, d)) { c.movieTimescale = ts; c.movieDuration = d; }
                }
            }
        } else if (b.type == fourcc("mvex")) {
            c.movieFragments = true;
        }
        p = b.end;
    }
}

uint64_t readN(Reader& r, uint64_t p, int n, bool& ok) {
    uint64_t v = 0;
    for (int i = 0; i < n; i++) {
        int b = r.at(p + uint64_t(i));
        if (b < 0) { ok = false; return 0; }
        v = (v << 8) | uint64_t(b);
    }
    return v;
}

void parseMeta(Ctx& c, uint64_t s, uint64_t e) {
    Reader& r = c.r;
    std::vector<std::pair<uint32_t, uint64_t>> props;  // property type, payload offset (1-based list)
    std::vector<uint64_t> propEnds;
    std::vector<std::pair<uint32_t, std::vector<uint32_t>>> assoc;
    for (uint64_t p = s + 4; p + 8 <= e;) {  // meta is a FullBox
        Box b;
        if (!readBox(r, p, e, b) || b.end > e) return;
        uint32_t ty = b.type, v = 0;
        fullBoxVersion(r, b, v);
        bool ok = true;
        if (ty == fourcc("pitm")) {
            c.primaryItem = uint32_t(readN(r, b.payload + 4, v == 0 ? 2 : 4, ok));
        } else if (ty == fourcc("iinf")) {
            uint64_t q = b.payload + 4 + (v == 0 ? 2 : 4);
            for (int g = 0; q + 8 <= b.end && g < 100000; g++) {
                Box ib;
                if (!readBox(r, q, b.end, ib) || ib.type != fourcc("infe")) break;
                uint32_t iv = 0;
                fullBoxVersion(r, ib, iv);
                if (iv >= 2) {
                    int idLen = iv == 2 ? 2 : 4;
                    uint32_t id = uint32_t(readN(r, ib.payload + 4, idLen, ok));
                    uint32_t type = 0;
                    r.be32(ib.payload + 4 + uint64_t(idLen) + 2, type);
                    bool found = false;
                    for (auto& it : c.items) if (it.id == id) { it.type = type; found = true; }
                    if (!found) { Item it; it.id = id; it.type = type; c.items.push_back(it); }
                }
                q = ib.end;
            }
        } else if (ty == fourcc("iloc")) {
            uint32_t a = 0, bb = 0;
            if (!r.u8(b.payload + 4, a) || !r.u8(b.payload + 5, bb)) return;
            int offSize = int(a >> 4), lenSize = int(a & 15), baseSize = int(bb >> 4), idxSize = (v == 1 || v == 2) ? int(bb & 15) : 0;
            uint64_t q = b.payload + 6;
            uint32_t n = uint32_t(readN(r, q, v < 2 ? 2 : 4, ok));
            q += v < 2 ? 2 : 4;
            for (uint32_t i = 0; i < n && ok && q < b.end && i < 100000; i++) {
                uint32_t id = uint32_t(readN(r, q, v < 2 ? 2 : 4, ok));
                q += v < 2 ? 2 : 4;
                int cm = 0;
                if (v == 1 || v == 2) { cm = int(readN(r, q, 2, ok) & 15); q += 2; }
                q += 2;  // data_reference_index
                uint64_t base = readN(r, q, baseSize, ok);
                q += uint64_t(baseSize);
                uint32_t ec = uint32_t(readN(r, q, 2, ok));
                q += 2;
                Item* it = nullptr;
                for (auto& x : c.items) if (x.id == id) it = &x;
                if (!it) { c.items.push_back(Item{}); it = &c.items.back(); it->id = id; }
                it->construction = cm;
                for (uint32_t k = 0; k < ec && ok && k < 10000; k++) {
                    q += uint64_t(idxSize);
                    uint64_t eo = readN(r, q, offSize, ok);
                    q += uint64_t(offSize);
                    uint64_t el = readN(r, q, lenSize, ok);
                    q += uint64_t(lenSize);
                    it->extents.push_back({base + eo, el});
                }
            }
        } else if (ty == fourcc("iref")) {
            for (uint64_t q = b.payload + 4; q + 8 <= b.end;) {
                Box rb;
                if (!readBox(r, q, b.end, rb)) break;
                if (rb.type == fourcc("thmb")) c.hasThumbRef = true;
                q = rb.end;
            }
        } else if (ty == fourcc("iprp")) {
            for (uint64_t q = b.payload; q + 8 <= b.end;) {
                Box pb;
                if (!readBox(r, q, b.end, pb) || pb.end > b.end) break;
                if (pb.type == fourcc("ipco")) {
                    for (uint64_t x = pb.payload; x + 8 <= pb.end && props.size() < 10000;) {
                        Box xb;
                        if (!readBox(r, x, pb.end, xb) || xb.end > pb.end) break;
                        props.push_back({xb.type, xb.payload});
                        propEnds.push_back(xb.end);
                        x = xb.end;
                    }
                } else if (pb.type == fourcc("ipma")) {
                    uint32_t pv = 0, flags = 0;
                    r.u8(pb.payload, pv);
                    r.be24(pb.payload + 1, flags);
                    uint32_t n = 0;
                    r.be32(pb.payload + 4, n);
                    uint64_t x = pb.payload + 8;
                    for (uint32_t i = 0; i < n && x < pb.end && i < 100000; i++) {
                        uint32_t id = uint32_t(readN(r, x, pv < 1 ? 2 : 4, ok));
                        x += pv < 1 ? 2 : 4;
                        uint32_t na = 0;
                        r.u8(x, na);
                        x++;
                        std::vector<uint32_t> idx;
                        for (uint32_t k = 0; k < na; k++) {
                            uint32_t pi = uint32_t(readN(r, x, (flags & 1) ? 2 : 1, ok));
                            x += (flags & 1) ? 2 : 1;
                            idx.push_back(pi & ((flags & 1) ? 0x7FFF : 0x7F));
                        }
                        assoc.push_back({id, idx});
                    }
                }
                q = pb.end;
            }
        }
        p = b.end;
    }
    for (auto& [id, idx] : assoc) {
        for (auto& it : c.items) {
            if (it.id != id) continue;
            for (uint32_t pi : idx) {
                if (pi == 0 || pi > props.size()) continue;
                auto [pt, pp] = props[pi - 1];
                uint32_t w = 0, h = 0, v = 0;
                if (pt == fourcc("ispe") && r.be32(pp + 4, w) && r.be32(pp + 8, h)) { it.width = int32_t(w); it.height = int32_t(h); }
                if (pt == fourcc("hvcC") && pp + 22 <= propEnds[pi - 1] && r.u8(pp + 21, v)) it.nalLenSize = int(v & 3) + 1;
            }
        }
    }
}

/** Verifies [p, p+len) is an exact chain of NAL units with nalLen-byte big-endian length prefixes. */
bool nalChain(Reader& r, uint64_t p, uint64_t len, int nalLen) {
    uint64_t e = p + len;
    int guard = 0;
    while (p < e) {
        if (++guard > 100000) return false;
        bool ok = true;
        uint64_t n = readN(r, p, nalLen, ok);
        if (!ok || n == 0) return false;
        int hdr = r.at(p + uint64_t(nalLen));
        if (hdr < 0 || (hdr & 0x80)) return false;  // forbidden_zero_bit
        p += uint64_t(nalLen) + n;
        if (p > e) return false;
    }
    return p == e;
}

struct Range { uint64_t s, e; };

bool inside(const std::vector<Range>& rs, uint64_t s, uint64_t e) {
    for (const Range& r : rs) if (s >= r.s && e <= r.e) return true;
    return false;
}

Format brandFormat(Reader& r, const Box& ftyp) {
    uint32_t major = 0;
    r.be32(ftyp.payload, major);
    std::vector<uint32_t> brands{major};
    for (uint64_t p = ftyp.payload + 8; p + 4 <= ftyp.end && brands.size() < 64; p += 4) {
        uint32_t b = 0;
        if (r.be32(p, b)) brands.push_back(b);
    }
    auto has = [&](const char* s) { return std::find(brands.begin(), brands.end(), fourcc(s)) != brands.end(); };
    if (has("avif") || has("avis")) return Format::Avif;
    static const char* heif[] = {"heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "heif"};
    for (const char* h : heif) if (major == fourcc(h)) return Format::Heic;
    if (major == fourcc("qt  ")) return Format::Mov;
    if ((major >> 16) == (('3' << 8) | 'g')) return Format::ThreeGp;
    if (major == fourcc("M4A ") || major == fourcc("M4B ") || major == fourcc("M4P ")) return Format::M4a;
    for (const char* h : heif) if (has(h) && !has("isom") && !has("mp41") && !has("mp42")) return Format::Heic;
    return Format::Mp4;
}

}  // namespace

MediaInfo analyzeIsoBmff(Reader& r, uint64_t off, uint64_t maxLen) {
    MediaInfo mi;
    const uint64_t limit = std::min<uint64_t>(r.size(), off + maxLen);
    Box ftyp;
    if (!readBox(r, off, limit, ftyp) || ftyp.type != fourcc("ftyp") || ftyp.toEnd || ftyp.end - ftyp.start > 4096 ||
        ftyp.end - ftyp.payload < 8) {
        return mi;
    }
    if (ftyp.end > limit) {
        mi.integrity = Integrity::Truncated;
        mi.length = limit - off;
        return mi;
    }
    uint32_t major = 0;
    r.be32(ftyp.payload, major);
    if (!printable4(major)) return mi;
    mi.format = brandFormat(r, ftyp);
    const bool image = mi.format == Format::Heic || mi.format == Format::Avif;

    static const char* known[] = {"ftyp", "moov", "mdat", "free", "skip", "wide", "uuid", "meta", "pdin", "moof",
                                  "mfra", "sidx", "styp", "emsg", "prft", "ssix", "udta", "pnot", "junk", "idat"};
    Ctx c{r, off, mi, {}, {}, 0, false, 0, 0, false};
    std::vector<Range> mdats;
    bool moov = false, meta = false, mdatToEnd = false, truncated = false;
    uint64_t p = ftyp.end, end = ftyp.end;
    for (int guard = 0; guard < 100000; guard++) {
        if (p >= limit) {
            break;
        }
        uint8_t z[8];
        if (limit - p < 8 || !r.get(p, z, 8)) break;
        if (rd_be32(z) == 0 && rd_be32(z + 4) == 0) break;  // zero padding: end of file
        Box b;
        if (!readBox(r, p, UINT64_MAX, b)) break;
        if (!printable4(b.type)) break;
        bool isKnown = false;
        for (const char* k : known) if (b.type == fourcc(k)) isKnown = true;
        if (!isKnown && ((moov || meta) && !mdats.empty())) break;
        if (!isKnown && b.end > limit) break;
        if (b.toEnd) {
            if (b.type != fourcc("mdat")) break;
            mdatToEnd = true;
            b.end = limit;
        }
        if (b.end > limit) {
            truncated = true;
            if (b.type == fourcc("mdat")) mdats.push_back({b.payload, limit});
            end = limit;
            break;
        }
        if (b.type == fourcc("moov")) { moov = true; parseMoov(c, b.payload, b.end); }
        else if (b.type == fourcc("meta")) { meta = true; parseMeta(c, b.payload, b.end); }
        else if (b.type == fourcc("mdat")) mdats.push_back({b.payload, b.end});
        else if (b.type == fourcc("moof")) c.movieFragments = true;
        end = b.end;
        p = b.end;
        if (mdatToEnd) break;
    }

    // ------------------------------------------------------------------ video / audio tracks
    uint64_t maxDataEnd = 0;
    if (moov) {
        if (c.movieTimescale) mi.durationMs = int64_t(c.movieDuration * 1000 / c.movieTimescale);
        bool allBounded = true, anyNal = false, failed = false;
        uint64_t verified = 0, expected = 0;
        std::string firstFailure;
        for (Track& t : c.tracks) {
            if (t.handler == fourcc("vide")) {
                mi.hasVideo = true;
                if (t.width > mi.width) { mi.width = t.width; mi.height = t.height; }
                char cc[5] = {};
                for (int i = 0; i < 4; i++) cc[i] = char(t.sampleEntry >> (24 - 8 * i));
                if (printable4(t.sampleEntry)) mi.codec = cc;
            } else if (t.handler == fourcc("soun")) {
                mi.hasAudio = true;
            }
            if (t.chunkOffsets.empty() || t.sampleCount == 0) {
                if (t.sampleCount > 0 || c.movieFragments) allBounded = false;
                continue;
            }
            uint64_t s = 0;
            bool trackOk = true;
            for (size_t ch = 0; ch < t.chunkOffsets.size() && s < t.sampleCount && trackOk; ch++) {
                uint32_t spc = 0;
                for (auto& [first, n] : t.stsc) if (first <= ch + 1) spc = n;
                uint64_t o = off + t.chunkOffsets[ch];
                for (uint32_t k = 0; k < spc && s < t.sampleCount; k++, s++) {
                    uint64_t sz = t.constSampleSize ? t.constSampleSize : (s < t.sizes.size() ? t.sizes[s] : 0);
                    expected++;
                    if (!inside(mdats, o, o + sz)) {
                        trackOk = false;
                        if (o + sz > limit && truncated) firstFailure = "sample " + std::to_string(s) + " beyond end of data";
                        else firstFailure = "sample " + std::to_string(s) + " outside media data";
                        break;
                    }
                    if (t.nalLenSize && sz > 0) {
                        anyNal = true;
                        if (!nalChain(r, o, sz, t.nalLenSize)) {
                            trackOk = false;
                            if (mi.failHi == 0 || o + sz - off < mi.failHi) {
                                mi.failLo = o - off;
                                mi.failHi = o + sz - off;
                            }
                            firstFailure = "video sample " + std::to_string(s) + " is not a valid NAL chain (overwritten or fragmented)";
                            break;
                        }
                    }
                    verified++;
                    maxDataEnd = std::max(maxDataEnd, o + sz);
                    o += sz;
                }
            }
            if (trackOk && s < t.sampleCount) { trackOk = false; firstFailure = "sample tables inconsistent"; }
            if (!trackOk) failed = true;
        }
        mi.unitsVerified = verified;
        mi.unitsExpected = expected;
        mi.deepChecked = allBounded && anyNal;
        if (c.movieFragments && expected == 0) mi.note("fragmented MP4: sample tables not in moov, structure checked only");
        if (mdatToEnd && maxDataEnd > 0) {
            end = std::min(limit, maxDataEnd);
            mi.note("mdat size unspecified; length from sample tables");
        }
        if (failed) {
            mi.integrity = truncated ? Integrity::Truncated : Integrity::Corrupt;
            mi.note(firstFailure);
        } else {
            mi.integrity = truncated ? Integrity::Truncated : Integrity::Complete;
        }
        if (!mi.hasVideo && !image && mi.format != Format::M4a && mi.hasAudio) mi.format = Format::M4a;
    }

    // ------------------------------------------------------------------ HEIF / AVIF items
    if (meta && (image || !moov)) {
        bool ok = true;
        uint64_t verified = 0, expected = 0;
        bool anyNal = false;
        std::string failure;
        for (Item& it : c.items) {
            if (it.id == c.primaryItem) { mi.width = it.width; mi.height = it.height; }
            if (it.construction != 0) continue;
            for (auto& [eo, el] : it.extents) {
                uint64_t s = off + eo;
                expected++;
                if (s + el > (truncated ? limit : off + (end - off)) || s < off) {
                    ok = false;
                    failure = "item " + std::to_string(it.id) + " data outside file";
                    continue;
                }
                if (it.type == fourcc("hvc1") && it.extents.size() == 1 && el > 0) {
                    anyNal = true;
                    if (!nalChain(r, s, el, it.nalLenSize)) {
                        ok = false;
                        failure = "image item " + std::to_string(it.id) + " is not a valid HEVC NAL chain";
                        continue;
                    }
                }
                verified++;
            }
        }
        if (mi.width == 0) {
            for (Item& it : c.items) if (it.width > mi.width) { mi.width = it.width; mi.height = it.height; }
        }
        mi.hasEmbeddedThumbnail = c.hasThumbRef;
        mi.unitsVerified = verified;
        mi.unitsExpected = expected;
        // An image item is a handful of very large NAL units, so a chain check cannot see damage inside
        // them: report the HEIF result as structure-checked only (deepChecked = false), never "verified".
        (void)anyNal;
        mi.deepChecked = false;
        mi.codec = mi.format == Format::Avif ? "av01" : "hvc1";
        if (c.items.empty()) { ok = false; failure = "no items"; }
        mi.integrity = truncated ? Integrity::Truncated : (ok ? Integrity::Complete : Integrity::Corrupt);
        if (!ok) mi.note(failure);
        if (!image) mi.format = Format::Heic;
    }

    if (!moov && !meta) {
        mi.indexPresent = false;
        if (!mdats.empty()) {
            mi.integrity = truncated ? Integrity::Truncated : Integrity::Corrupt;
            mi.note("no moov index: media data present but not playable without repair");
        } else {
            mi.integrity = truncated ? Integrity::Truncated : Integrity::Invalid;
        }
    }
    mi.length = end - off;
    return mi;
}

}  // namespace phoenix
