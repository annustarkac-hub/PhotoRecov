// SPDX-License-Identifier: Apache-2.0
#include "recover.h"
#include "reassemble.h"

#include <algorithm>
#include <cstdio>
#include <thread>

namespace phoenix {

ExtentSource::ExtentSource(const ByteSource& parent, std::vector<Extent> extents) : parent_(parent), ext_(std::move(extents)) {
    for (const Extent& e : ext_) {
        starts_.push_back(size_);
        size_ += e.length;
    }
}

int64_t ExtentSource::read(uint64_t off, void* buf, size_t n) const {
    if (off >= size_) return 0;
    if (n > size_ - off) n = size_t(size_ - off);
    size_t done = 0;
    auto it = std::upper_bound(starts_.begin(), starts_.end(), off);
    size_t i = size_t(it - starts_.begin()) - 1;
    while (done < n && i < ext_.size()) {
        uint64_t within = off + done - starts_[i];
        size_t take = size_t(std::min<uint64_t>(n - done, ext_[i].length - within));
        int64_t r = parent_.read(ext_[i].offset + within, static_cast<uint8_t*>(buf) + done, take);
        if (r <= 0) return done ? int64_t(done) : r;
        done += size_t(r);
        if (size_t(r) < take) break;
        i++;
    }
    return int64_t(done);
}

std::vector<FsResult> scanVolumeEntries(const ByteSource& src, FatVolume& vol, bool includeLive, bool mediaOnly,
                                        const std::atomic<int>* cancel) {
    std::vector<FsResult> out;
    std::vector<FileEntry> entries;
    vol.walk(
        [&](const FileEntry& e) {
            if (e.directory) return true;
            if (!e.deleted && !includeLive) return true;
            entries.push_back(e);
            return entries.size() < 2000000;
        },
        cancel);
    // Validate (and reassemble) entries in parallel: each is independent, and reassembly of a
    // fragmented file can take thousands of decodes.
    auto process = [&](const FileEntry& e, FsResult& r) -> bool {
            r.entry = e;
            if (!e.extents.empty() && e.size > 0) {
                {
                    ExtentSource es(src, e.extents);
                    Reader rd(es);
                    r.info = analyzeAt(rd, 0, e.size);
                }
                // Deleted file whose assumed-contiguous range runs into clusters now owned by live
                // files: retry through free clusters only (it was most likely written around them).
                if (e.deleted && !e.locationExact && e.overlapsAllocated && r.info.integrity != Integrity::Complete) {
                    std::vector<Extent> alt = vol.freeRunExtents(e.firstCluster, e.size);
                    if (alt.size() > 1) {
                        ExtentSource es(src, alt);
                        Reader rd(es);
                        MediaInfo mi = analyzeAt(rd, 0, e.size);
                        if (mi.integrity == Integrity::Complete) {
                            r.info = mi;
                            r.entry.extents = alt;
                            r.entry.overlapsAllocated = false;
                            r.entry.note = "fragmented around live files: allocated clusters skipped (" + std::to_string(alt.size()) + " extents)";
                        }
                    }
                }
                // Still damaged: validation-guided reassembly of a fragmented file (gaps may be free
                // clusters of other deleted files, so skipping allocated clusters is not enough).
                if (e.deleted && !e.locationExact && r.info.integrity != Integrity::Complete &&
                    r.info.integrity != Integrity::Invalid && reassemblySupported(r.info.format)) {
                    ReassemblyOptions ro;
                    ro.knownSize = e.size;
                    Reassembly ra = reassemble(src, vol, e.firstCluster, r.info.format, ro);
                    if (ra.ok) {
                        r.info = ra.info;
                        r.entry.extents = ra.extents;
                        r.entry.overlapsAllocated = false;
                        r.entry.note = "fragmented file reassembled from " + std::to_string(ra.extents.size()) + " pieces (content verified)";
                    }
                }
                if (r.info.integrity != Integrity::Invalid && r.info.length > 0 && r.info.length < e.size &&
                    r.info.integrity == Integrity::Complete) {
                    r.info.note("file has " + std::to_string(e.size - r.info.length) + " bytes after the media end");
                }
            }
            if (mediaOnly && r.info.integrity == Integrity::Invalid) {
                // Keep deleted entries whose name says media even if the content no longer validates:
                // they are reported as Invalid/corrupted, not silently dropped.
                std::string n = e.name;
                for (auto& c : n) c = char(tolower(c));
                static const char* exts[] = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".heif", ".avif",
                                             ".mp4", ".mov", ".3gp", ".avi", ".mkv", ".webm", ".m4v", ".dng"};
                bool named = false;
                for (const char* x : exts) {
                    size_t l = strlen(x);
                    if (n.size() >= l && n.compare(n.size() - l, l, x) == 0) named = true;
                }
                if (!named) return false;
            }
            return true;
    };
    std::vector<FsResult> slots(entries.size());
    std::vector<uint8_t> keep(entries.size(), 0);
    std::atomic<size_t> next{0};
    unsigned n = std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    for (unsigned t = 0; t < n; t++) {
        pool.emplace_back([&] {
            for (size_t i; (i = next.fetch_add(1)) < entries.size();) {
                if (cancel && cancel->load()) return;
                keep[i] = process(entries[i], slots[i]) ? 1 : 0;
            }
        });
    }
    for (auto& t : pool) t.join();
    for (size_t i = 0; i < entries.size(); i++)
        if (keep[i]) out.push_back(std::move(slots[i]));
    return out;
}

// ------------------------------------------------------------------------------------------ JSON

std::string Json::escape(const std::string& s) {
    std::string o;
    o.reserve(s.size() + 2);
    for (unsigned char c : s) {
        switch (c) {
            case '"': o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:
                if (c < 0x20) {
                    char b[8];
                    snprintf(b, sizeof b, "\\u%04x", c);
                    o += b;
                } else {
                    o += char(c);
                }
        }
    }
    return o;
}

Json& Json::key(const char* k) {
    comma();
    out_ += '"';
    out_ += k;
    out_ += "\":";
    return *this;
}
Json& Json::str(const char* k, const std::string& v) { key(k); out_ += '"' + escape(v) + '"'; return *this; }
Json& Json::num(const char* k, int64_t v) { key(k); out_ += std::to_string(v); return *this; }
Json& Json::unum(const char* k, uint64_t v) { key(k); out_ += std::to_string(v); return *this; }
Json& Json::boolean(const char* k, bool v) { key(k); out_ += v ? "true" : "false"; return *this; }

void writeMediaInfo(Json& j, const MediaInfo& mi) {
    j.str("format", formatName(mi.format))
        .str("ext", formatExtension(mi.format))
        .str("mime", formatMime(mi.format))
        .str("integrity", integrityName(mi.integrity))
        .unum("length", mi.length)
        .num("width", mi.width)
        .num("height", mi.height)
        .num("durationMs", mi.durationMs)
        .boolean("deepChecked", mi.deepChecked)
        .unum("unitsVerified", mi.unitsVerified)
        .unum("unitsExpected", mi.unitsExpected)
        .boolean("hasVideo", mi.hasVideo)
        .boolean("hasAudio", mi.hasAudio)
        .boolean("embeddedThumbnail", mi.hasEmbeddedThumbnail)
        .boolean("indexPresent", mi.indexPresent)
        .str("codec", mi.codec)
        .str("detail", mi.detail);
}

std::string mediaInfoJson(const MediaInfo& mi) {
    Json j;
    j.open('{');
    writeMediaInfo(j, mi);
    j.close('}');
    return j.str();
}

std::string volumeInfoJson(const ByteSource& src) {
    Json j;
    j.open('{').unum("size", src.size()).openKey("partitions", '[');
    for (const Partition& p : detectPartitions(src)) {
        j.open('{').unum("offset", p.offset).unum("size", p.size).str("scheme", p.scheme).num("index", p.index).str("fs", fsName(p.fs));
        if (p.fs == FsType::Fat12 || p.fs == FsType::Fat16 || p.fs == FsType::Fat32 || p.fs == FsType::ExFat) {
            std::string err;
            auto v = FatVolume::open(src, p.offset, &err);
            if (v) {
                j.unum("clusterSize", v->clusterSize()).unum("clusterCount", v->clusterCount()).unum("heapOffset", v->heapOffset())
                    .unum("freeClusters", v->freeClusters()).str("label", v->label());
            } else {
                j.str("error", err);
            }
        }
        j.close('}');
    }
    j.close(']').close('}');
    return j.str();
}

std::string fsResultsJson(const std::vector<FsResult>& rs, const FatVolume& vol, uint64_t partitionOffset) {
    Json j;
    j.open('{').str("fs", fsName(vol.type())).unum("partitionOffset", partitionOffset).unum("clusterSize", vol.clusterSize());
    j.openKey("files", '[');
    for (const FsResult& r : rs) {
        const FileEntry& e = r.entry;
        j.open('{')
            .str("path", e.path)
            .str("name", e.name)
            .unum("size", e.size)
            .boolean("deleted", e.deleted)
            .boolean("locationExact", e.locationExact)
            .boolean("firstCharLost", e.firstCharLost)
            .boolean("overlapsAllocated", e.overlapsAllocated)
            .boolean("entryChecksumOk", e.entryChecksumOk)
            .num("modified", e.modifiedEpoch)
            .str("fsNote", e.note);
        j.openKey("extents", '[');
        for (const Extent& x : e.extents) j.open('[').raw(std::to_string(x.offset) + "," + std::to_string(x.length)).close(']');
        j.close(']');
        j.openKey("media", '{');
        writeMediaInfo(j, r.info);
        j.close('}');
        j.close('}');
    }
    j.close(']').close('}');
    return j.str();
}

std::string carveHitsJson(const std::vector<CarveHit>& hits) {
    Json j;
    j.open('[');
    for (const CarveHit& h : hits) {
        j.open('{').unum("offset", h.offset);
        writeMediaInfo(j, h.info);
        j.openKey("extents", '[');
        for (const Extent& x : h.extents) j.open('[').raw(std::to_string(x.offset) + "," + std::to_string(x.length)).close(']');
        j.close(']');
        j.close('}');
    }
    j.close(']');
    return j.str();
}

}  // namespace phoenix
