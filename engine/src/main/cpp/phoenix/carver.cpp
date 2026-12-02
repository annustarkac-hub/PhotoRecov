// SPDX-License-Identifier: Apache-2.0
#include "carver.h"
#include "recover.h"
#include "reassemble.h"

#include <algorithm>
#include <chrono>

namespace phoenix {

Carver::Carver(const ByteSource& src, CarveOptions opt) : src_(src), opt_(opt) {
    if (opt_.alignment == 0) opt_.alignment = 1;
    if (opt_.threads < 1) opt_.threads = 1;
    if (opt_.threads > 8) opt_.threads = 8;
    if (opt_.chunkSize < (1u << 20)) opt_.chunkSize = 1u << 20;
    start_ = opt_.start;
    end_ = opt_.end ? std::min(opt_.end, src.size()) : src.size();
    if (start_ > end_) start_ = end_;
    chunks_ = (end_ - start_ + opt_.chunkSize - 1) / opt_.chunkSize;
    done_.reset(new std::atomic<uint8_t>[size_t(chunks_ ? chunks_ : 1)]);
    for (uint64_t i = 0; i < chunks_; i++) done_[i].store(0);
}

Carver::~Carver() {
    setState(Cancelled);
    join();
}

uint64_t Carver::alignUp(uint64_t v) const {
    uint64_t a = opt_.alignment, b = opt_.alignBase % a;
    if (v <= b) return b;
    uint64_t k = (v - b + a - 1) / a;
    return b + k * a;
}

bool Carver::allowed(uint64_t off) const {
    const FatVolume* v = opt_.freeMap;
    if (!v) return true;
    if (off < v->heapOffset() || off >= v->volumeEnd()) return true;  // outside the cluster heap
    uint64_t c = (off - v->heapOffset()) / v->clusterSize() + 2;
    if (c > 0xFFFFFFFFull) return true;
    return v->isFree(uint32_t(c));
}

uint64_t Carver::checkpoint() const {
    for (uint64_t i = 0; i < chunks_; i++)
        if (!done_[i].load()) return start_ + i * opt_.chunkSize;
    return end_;
}

std::vector<CarveHit> Carver::drain() {
    std::lock_guard<std::mutex> g(mu_);
    std::vector<CarveHit> out;
    out.swap(hits_);
    return out;
}

void Carver::start() { runner_ = std::thread([this] { run(); }); }

void Carver::join() {
    if (runner_.joinable() && runner_.get_id() != std::this_thread::get_id()) runner_.join();
}

void Carver::run() {
    std::vector<std::thread> ts;
    for (int i = 0; i < opt_.threads; i++) ts.emplace_back([this] { worker(); });
    for (auto& t : ts) t.join();
    finished_.store(true);
}

void Carver::worker() {
    Reader reader(src_);
    std::vector<uint8_t> buf((4u << 20) + 64);
    for (;;) {
        if (state_.load() == Cancelled) return;
        uint64_t idx = nextChunk_.fetch_add(1);
        if (idx >= chunks_) return;
        uint64_t cs = start_ + idx * opt_.chunkSize;
        uint64_t ce = std::min(end_, cs + opt_.chunkSize);
        scanChunk(reader, cs, ce, buf);
        if (state_.load() == Cancelled) return;  // chunk not marked done: resume rescans it
        done_[idx].store(1);
        bytesDone_.fetch_add(ce - cs);
    }
}

void Carver::scanChunk(Reader& reader, uint64_t cs, uint64_t ce, std::vector<uint8_t>& buf) {
    const size_t step = buf.size() - 64;
    uint64_t pos = alignUp(cs);
    while (pos < ce) {
        while (state_.load() == Paused) std::this_thread::sleep_for(std::chrono::milliseconds(100));
        if (state_.load() == Cancelled) return;
        if (int t = throttleMs_.load(); t > 0) std::this_thread::sleep_for(std::chrono::milliseconds(t));
        uint64_t winEnd = std::min(ce, pos + step);
        size_t want = size_t(std::min<uint64_t>(src_.size() - pos, (winEnd - pos) + 16));
        int64_t got = src_.read(pos, buf.data(), want);
        if (got <= 0) { pos = alignUp(winEnd); continue; }
        uint64_t next = alignUp(winEnd);
        bool jumped = false;
        for (uint64_t o = pos; o < winEnd; o += opt_.alignment) {
            size_t rel = size_t(o - pos);
            if (rel + 16 > size_t(got)) break;
            Format f = quickMatch(buf.data() + rel, 16);
            if (f == Format::Unknown) continue;
            if (!allowed(o)) continue;
            candidates_.fetch_add(1);
            uint64_t maxLen = (f == Format::Mp4 || f == Format::Avi || f == Format::Mkv) ? opt_.maxVideoSize : opt_.maxImageSize;
            MediaInfo mi = analyzeFormat(reader, o, maxLen, f);
            if (mi.integrity == Integrity::Invalid) continue;
            std::vector<Extent> pieces;
            if (mi.integrity != Integrity::Complete && opt_.freeMap) retryThroughFreeClusters(o, maxLen, f, mi, pieces);
            if (!(opt_.formatMask & (1u << int(mi.format)))) continue;
            if (mi.length < opt_.minSize) continue;
            if (mi.integrity != Integrity::Complete && !opt_.keepDamaged) continue;
            bool complete = mi.integrity == Integrity::Complete;
            uint64_t fileEnd = o + mi.length;
            if (!pieces.empty()) fileEnd = pieces.front().offset + pieces.front().length;
            {
                std::lock_guard<std::mutex> g(mu_);
                hits_.push_back({o, std::move(mi), std::move(pieces)});
            }
            // A validated file cannot contain the start of another one: skip over it.
            if (complete && fileEnd > o + opt_.alignment) {
                uint64_t n = alignUp(fileEnd);
                if (n >= winEnd) { next = n; jumped = true; break; }
                o = n - opt_.alignment;
            }
        }
        pos = jumped ? next : alignUp(winEnd);
    }
}

void Carver::retryThroughFreeClusters(uint64_t o, uint64_t maxLen, Format f, MediaInfo& mi, std::vector<Extent>& pieces) {
    const FatVolume* v = opt_.freeMap;
    if (o < v->heapOffset()) return;
    uint64_t rel = o - v->heapOffset();
    if (rel % v->clusterSize()) return;  // only cluster-aligned starts can begin a file
    uint32_t c = uint32_t(rel / v->clusterSize() + 2);
    // Only worth it if the contiguous attempt actually ran into a cluster owned by a live file.
    uint64_t failAt = o + std::max<uint64_t>(mi.length, 1);
    uint32_t na = v->nextAllocated(c, uint32_t(std::min<uint64_t>(maxLen, kFreeRunMax) / v->clusterSize() + 1));
    if (na == 0 || v->clusterOffset(na) > failAt + v->clusterSize()) { tryReassembly(c, f, mi, pieces); return; }
    std::vector<Extent> ext = v->freeRunExtents(c, std::min<uint64_t>(maxLen, kFreeRunMax), true);
    if (ext.size() < 2) { tryReassembly(c, f, mi, pieces); return; }
    ExtentSource es(src_, ext);
    Reader rd(es);
    MediaInfo alt = analyzeFormat(rd, 0, es.size(), f);
    if (alt.integrity != Integrity::Complete) { tryReassembly(c, f, mi, pieces); return; }
    // Keep exactly the pieces that hold the file.
    uint64_t left = alt.length;
    for (const Extent& e : ext) {
        if (left == 0) break;
        uint64_t n = std::min(left, e.length);
        pieces.push_back({e.offset, n});
        left -= n;
    }
    if (pieces.size() < 2) { pieces.clear(); return; }
    alt.note("fragmented around live files: allocated clusters skipped (" + std::to_string(pieces.size()) + " pieces)");
    mi = alt;
}

void Carver::tryReassembly(uint32_t c, Format f, MediaInfo& mi, std::vector<Extent>& pieces) {
    // Only for damage that starts after at least one good cluster (a fragment boundary), and only
    // for formats whose content check can confirm the result.
    if (!reassemblySupported(mi.format) || mi.failHi <= opt_.freeMap->clusterSize()) return;
    ReassemblyOptions ro;
    ro.maxBytes = formatIsVideo(mi.format) ? (512ull << 20) : (64ull << 20);
    ro.maxGapClusters = 48;
    ro.maxEvaluations = 200;
    Reassembly ra = reassemble(src_, *opt_.freeMap, c, mi.format, ro);
    if (!ra.ok) return;
    mi = ra.info;
    pieces = ra.extents;
}

void dedupeHits(std::vector<CarveHit>& hits) {
    std::sort(hits.begin(), hits.end(), [](const CarveHit& a, const CarveHit& b) {
        if (a.offset != b.offset) return a.offset < b.offset;
        return a.info.length > b.info.length;
    });
    std::vector<CarveHit> out;
    uint64_t coveredEnd = 0;
    for (auto& h : hits) {
        if (!out.empty() && out.back().offset == h.offset) continue;
        if (h.offset < coveredEnd) continue;  // inside a validated file
        if (h.info.integrity == Integrity::Complete) {
            uint64_t end = h.extents.empty() ? h.offset + h.info.length : h.extents.front().offset + h.extents.front().length;
            coveredEnd = std::max(coveredEnd, end);
        }
        out.push_back(std::move(h));
    }
    hits.swap(out);
}

}  // namespace phoenix
