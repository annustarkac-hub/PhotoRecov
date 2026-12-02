// SPDX-License-Identifier: Apache-2.0
// phoenix-cli: runs the same native engine the app uses, on a desktop host, for benchmarking.
//
//   phoenix-cli info    <image>
//   phoenix-cli analyze <file>
//   phoenix-cli recover <image> <outdir> [--mode fs|carve|both] [--threads N] [--all-space]
//                       [--align N] [--no-damaged]
//
// recover writes each result to <outdir>/files/ and one line per result to <outdir>/report.tsv
// (facts only; the confidence category is assigned by the Kotlin ConfidencePolicy in :benchmark,
// the same code the app runs). The image is opened O_RDONLY and never written.
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <set>
#include <string>

#include "../phoenix/carver.h"
#include "../phoenix/recover.h"

using namespace phoenix;

namespace {

int usage() {
    fprintf(stderr,
            "usage: phoenix-cli info <image>\n"
            "       phoenix-cli analyze <file>\n"
            "       phoenix-cli recover <image> <outdir> [--mode fs|carve|both] [--threads N] [--all-space] [--align N] [--no-damaged]\n");
    return 2;
}

bool copyRange(const ByteSource& src, const std::vector<Extent>& ext, uint64_t len, const std::string& path) {
    FILE* f = fopen(path.c_str(), "wbx");  // never overwrite
    if (!f) return false;
    std::vector<uint8_t> buf(1 << 20);
    uint64_t left = len;
    for (const Extent& e : ext) {
        uint64_t o = e.offset, n = std::min(e.length, left);
        while (n > 0) {
            size_t k = size_t(std::min<uint64_t>(n, buf.size()));
            int64_t r = src.read(o, buf.data(), k);
            if (r <= 0) { fclose(f); return false; }
            fwrite(buf.data(), 1, size_t(r), f);
            o += uint64_t(r);
            n -= uint64_t(r);
            left -= uint64_t(r);
        }
        if (left == 0) break;
    }
    fclose(f);
    return true;
}

std::string clean(std::string s) {
    for (char& c : s) if (c == '\t' || c == '\n' || c == '\r') c = ' ';
    return s;
}

struct Out {
    FILE* report;
    std::string dir;
    int n = 0;
};

void emit(Out& o, const ByteSource& src, const std::string& source, const std::string& origName, uint64_t offset,
          const std::vector<Extent>& ext, uint64_t len, const MediaInfo& mi, const FileEntry* fe) {
    char name[96];
    snprintf(name, sizeof name, "%s_%06d_%012llx.%s", source.c_str(), o.n++, (unsigned long long)offset,
             mi.integrity == Integrity::Invalid ? "bin" : formatExtension(mi.format));
    std::string path = o.dir + "/files/" + name;
    bool ok = len > 0 && copyRange(src, ext, len, path);
    fprintf(o.report,
            "%s\t%s\t%llu\t%llu\t%llu\t%zu\t%s\t%s\t%d\t%d\t%d\t%lld\t%llu\t%llu\t%d\t%d\t%d\t%d\t%d\t%d\t%s\t%s\t%s\n",
            name, source.c_str(), (unsigned long long)offset, (unsigned long long)len, (unsigned long long)mi.length, ext.size(), formatName(mi.format),
            integrityName(mi.integrity), mi.deepChecked ? 1 : 0, mi.width, mi.height, (long long)mi.durationMs,
            (unsigned long long)mi.unitsVerified, (unsigned long long)mi.unitsExpected, mi.hasEmbeddedThumbnail ? 1 : 0,
            mi.indexPresent ? 1 : 0, fe ? (fe->locationExact ? 1 : 0) : 0, fe ? (fe->overlapsAllocated ? 1 : 0) : 0,
            fe ? (fe->entryChecksumOk ? 1 : 0) : 0, ok ? 1 : 0, clean(origName).c_str(), clean(mi.detail).c_str(),
            clean(fe ? fe->note : "").c_str());
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) return usage();
    std::string cmd = argv[1];
    int fd = open(argv[2], O_RDONLY);
    if (fd < 0) { perror(argv[2]); return 1; }
    FdSource src(fd);

    if (cmd == "info") {
        printf("%s\n", volumeInfoJson(src).c_str());
        return 0;
    }
    if (cmd == "analyze") {
        Reader r(src);
        printf("%s\n", mediaInfoJson(analyzeAt(r, 0, src.size())).c_str());
        return 0;
    }
    if (cmd != "recover" || argc < 4) return usage();
    std::string outDir = argv[3], mode = "both";
    int threads = 4;
    bool allSpace = false, keepDamaged = true;
    uint32_t align = 0;
    for (int i = 4; i < argc; i++) {
        std::string a = argv[i];
        if (a == "--mode" && i + 1 < argc) mode = argv[++i];
        else if (a == "--threads" && i + 1 < argc) threads = atoi(argv[++i]);
        else if (a == "--all-space") allSpace = true;
        else if (a == "--no-damaged") keepDamaged = false;
        else if (a == "--align" && i + 1 < argc) align = uint32_t(atoi(argv[++i]));
        else return usage();
    }
    mkdir(outDir.c_str(), 0755);
    if (mkdir((outDir + "/files").c_str(), 0755) != 0 && errno != EEXIST) { perror("mkdir"); return 1; }
    Out o;
    o.dir = outDir;
    o.report = fopen((outDir + "/report.tsv").c_str(), "w");
    if (!o.report) { perror("report"); return 1; }
    fprintf(o.report,
            "file\tsource\toffset\tlength\tmediaLength\tpieces\tformat\tintegrity\tdeep\twidth\theight\tdurationMs\tunitsVerified\tunitsExpected\t"
            "embeddedThumb\tindexPresent\tlocationExact\toverlapsAllocated\tentryChecksumOk\twritten\toriginalName\tdetail\tfsNote\n");

    auto t0 = std::chrono::steady_clock::now();
    std::vector<Partition> parts = detectPartitions(src);
    if (parts.empty()) parts.push_back({0, src.size(), "raw", 0, FsType::Unknown});
    size_t fsCount = 0, carveCount = 0;
    for (const Partition& p : parts) {
        std::string err;
        std::unique_ptr<FatVolume> vol;
        if (p.fs == FsType::Fat12 || p.fs == FsType::Fat16 || p.fs == FsType::Fat32 || p.fs == FsType::ExFat)
            vol = FatVolume::open(src, p.offset, &err);
        std::set<uint64_t> exportedStarts;
        if (vol && (mode == "fs" || mode == "both")) {
            for (const FsResult& r : scanVolumeEntries(src, *vol, false, true, nullptr)) {
                if (r.entry.extents.empty()) continue;
                emit(o, src, "fs", r.entry.path + "/" + r.entry.name, r.entry.extents[0].offset, r.entry.extents, r.entry.size,
                     r.info, &r.entry);
                exportedStarts.insert(r.entry.extents[0].offset);
                fsCount++;
            }
        }
        if (mode == "carve" || mode == "both") {
            CarveOptions co;
            co.threads = threads;
            co.keepDamaged = keepDamaged;
            co.start = p.offset;
            co.end = p.offset + p.size;
            if (vol) {
                co.start = vol->heapOffset();
                co.end = std::min(vol->volumeEnd(), p.offset + p.size);
                co.alignment = align ? align : vol->clusterSize();
                co.alignBase = vol->heapOffset();
                if (!allSpace) co.freeMap = vol.get();
            } else if (align) {
                co.alignment = align;
                co.alignBase = p.offset;
            }
            Carver c(src, co);
            c.run();
            std::vector<CarveHit> hits = c.drain();
            dedupeHits(hits);
            for (const CarveHit& h : hits) {
                if (exportedStarts.count(h.offset)) continue;  // already exported with its name
                std::vector<Extent> ext = h.extents.empty() ? std::vector<Extent>{{h.offset, h.info.length}} : h.extents;
                emit(o, src, "carved", "", h.offset, ext, h.info.length, h.info, nullptr);
                carveCount++;
            }
        }
    }
    fclose(o.report);
    double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    fprintf(stderr, "partitions=%zu fs_results=%zu carved_results=%zu seconds=%.2f io_errors=%llu\n", parts.size(), fsCount,
            carveCount, secs, (unsigned long long)src.ioErrors.load());
    close(fd);
    return 0;
}
