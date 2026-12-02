// SPDX-License-Identifier: Apache-2.0
#include "reassemble.h"

#include <algorithm>

#include "formats.h"
#include "recover.h"

namespace phoenix {

bool reassemblySupported(Format f) {
    // Deep content checks with a usable failure position. (HEIC/WebP/GIF/MKV/AVI have none.)
    return f == Format::Jpeg || f == Format::Png || f == Format::Mp4 || f == Format::Mov || f == Format::ThreeGp;
}

namespace {

/**
 * Cheap rejection of a JPEG continuation cluster: entropy-coded data contains 0xFF only as FF00,
 * RSTn, fill bytes before a marker, or the EOI that ends the file. Random or foreign data fails this
 * within a few hundred bytes, so most hypotheses never reach a full decode.
 */
bool plausibleJpegEntropy(const uint8_t* p, size_t n) {
    for (size_t i = 0; i + 1 < n; i++) {
        if (p[i] != 0xFF) continue;
        uint8_t m = p[i + 1];
        if (m == 0x00 || (m >= 0xD0 && m <= 0xD7) || m == 0xFF) { i++; continue; }
        if (m == 0xD9) return true;  // EOI: what follows is slack
        return false;
    }
    return true;
}

struct Hypothesis {
    std::vector<uint32_t> clusters;
    MediaInfo info;
    uint64_t progress = 0;  // bytes verified before the damage window (or full length if complete)
};

}  // namespace

Reassembly reassemble(const ByteSource& src, const FatVolume& vol, uint32_t startCluster, Format fmt,
                      const ReassemblyOptions& opt) {
    Reassembly out;
    if (!reassemblySupported(fmt) || !vol.validCluster(startCluster)) return out;
    const uint64_t cs = vol.clusterSize();
    const uint64_t limitBytes = opt.knownSize ? opt.knownSize : opt.maxBytes;
    const size_t nClusters = size_t((limitBytes + cs - 1) / cs);
    int evaluations = 0;

    auto extentsOf = [&](const std::vector<uint32_t>& cl) {
        std::vector<Extent> ex;
        uint64_t left = limitBytes;
        for (uint32_t c : cl) {
            if (left == 0) break;
            uint64_t n = std::min<uint64_t>(left, cs), o = vol.clusterOffset(c);
            if (!ex.empty() && ex.back().offset + ex.back().length == o) ex.back().length += n;
            else ex.push_back({o, n});
            left -= n;
        }
        return ex;
    };
    // prefix + contiguous run from `next`, to nClusters in total.
    auto extend = [&](std::vector<uint32_t> cl, uint32_t next) {
        for (uint64_t c = next; cl.size() < nClusters && vol.validCluster(c); c++) cl.push_back(uint32_t(c));
        return cl;
    };
    auto evaluate = [&](Hypothesis& h) {
        evaluations++;
        std::vector<Extent> ex = extentsOf(h.clusters);
        ExtentSource es(src, ex);
        Reader rd(es);
        h.info = analyzeFormat(rd, 0, es.size(), fmt);
        bool full = h.info.integrity == Integrity::Complete && h.info.deepChecked && h.info.unitsExpected > 0 &&
                    h.info.unitsVerified == h.info.unitsExpected;
        h.progress = full ? UINT64_MAX : h.info.failHi;
    };

    Hypothesis cur;
    cur.clusters = extend({}, startCluster);
    evaluate(cur);
    for (int frag = 1; frag <= opt.maxFragments; frag++) {
        if (cur.progress == UINT64_MAX) break;
        if (cur.info.failHi == 0 || evaluations >= opt.maxEvaluations) return out;
        // Fragment boundary candidates: cluster boundaries inside the damage window.
        size_t bLo = size_t(cur.info.failLo / cs), bHi = size_t(cur.info.failHi / cs);
        if (bLo == 0) bLo = 1;
        if (bHi >= cur.clusters.size()) bHi = cur.clusters.size() - 1;
        Hypothesis best;
        best.progress = 0;
        std::vector<uint8_t> probe(static_cast<size_t>(cs), 0);
        for (size_t b = bHi + 1; b-- > bLo && evaluations < opt.maxEvaluations;) {
            std::vector<uint32_t> prefix(cur.clusters.begin(), cur.clusters.begin() + long(b));
            uint32_t last = prefix.back();
            for (uint32_t gap = 1; gap <= opt.maxGapClusters && evaluations < opt.maxEvaluations; gap++) {
                uint64_t next = uint64_t(last) + 1 + gap;
                if (!vol.validCluster(next)) break;
                if (!vol.isFree(uint32_t(next))) continue;  // a deleted file's clusters are all free
                if (std::find(prefix.begin(), prefix.end(), uint32_t(next)) != prefix.end()) continue;
                if (src.read(vol.clusterOffset(uint32_t(next)), probe.data(), probe.size()) != int64_t(probe.size())) continue;
                // A cluster that starts another file cannot be the middle of this one.
                if (quickMatch(probe.data(), probe.size()) != Format::Unknown) continue;
                if (fmt == Format::Jpeg && !plausibleJpegEntropy(probe.data(), probe.size())) continue;
                Hypothesis h;
                h.clusters = extend(prefix, uint32_t(next));
                evaluate(h);
                // Must verify strictly further than the boundary we split at, by at least most of a cluster.
                if (h.progress > best.progress && h.progress > uint64_t(b) * cs + cs / 2) best = std::move(h);
                if (best.progress == UINT64_MAX) break;
            }
            if (best.progress == UINT64_MAX) break;
        }
        if (best.progress <= cur.progress && best.progress != UINT64_MAX) return out;
        cur = std::move(best);
        out.fragments = frag + 1;
    }
    if (cur.progress != UINT64_MAX) return out;
    // A file-system entry knows its size: the media must end inside the last cluster of it.
    if (opt.knownSize && (cur.info.length > opt.knownSize || cur.info.length + cs < opt.knownSize)) return out;
    // Trim to the media's own length (carving) or the recorded size (file-system entry).
    uint64_t keep = opt.knownSize ? opt.knownSize : cur.info.length;
    std::vector<Extent> ex = extentsOf(cur.clusters), trimmed;
    for (const Extent& e : ex) {
        if (keep == 0) break;
        uint64_t n = std::min(keep, e.length);
        trimmed.push_back({e.offset, n});
        keep -= n;
    }
    if (trimmed.size() < 2) return out;  // not fragmented after all: the caller's contiguous result stands
    out.ok = true;
    out.info = cur.info;
    out.extents = std::move(trimmed);
    out.info.note("reassembled from " + std::to_string(out.extents.size()) + " fragments; every content unit verified");
    return out;
}

}  // namespace phoenix
