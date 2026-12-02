// SPDX-License-Identifier: Apache-2.0
// Native engine unit tests (host). Run under ASan/UBSan with -DPHOENIX_SANITIZE=ON.
#include <cstdio>
#include <fstream>
#include <functional>
#include <map>
#include <random>
#include <sstream>

#include "carver.h"
#include "formats.h"
#include "recover.h"

using namespace phoenix;

static int g_failed = 0, g_passed = 0;
#define CHECK(cond, ...)                                                   \
    do {                                                                   \
        if (cond) { g_passed++; }                                          \
        else {                                                             \
            g_failed++;                                                    \
            fprintf(stderr, "FAIL %s:%d: %s — ", __FILE__, __LINE__, #cond); \
            fprintf(stderr, __VA_ARGS__);                                  \
            fprintf(stderr, "\n");                                         \
        }                                                                  \
    } while (0)

static std::vector<uint8_t> load(const std::string& name) {
    std::ifstream f(std::string(FIXTURE_DIR) + "/" + name, std::ios::binary);
    return std::vector<uint8_t>((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
}

static MediaInfo analyzeBytes(const std::vector<uint8_t>& d, uint64_t off = 0) {
    MemSource s(d);
    Reader r(s);
    return analyzeAt(r, off, d.size() - off);
}

struct Expect {
    Format format;
    int w, h;
    bool deep;
};

static const std::map<std::string, Expect> kFixtures = {
    {"baseline_420.jpg", {Format::Jpeg, 640, 480, true}},
    {"baseline_444.jpg", {Format::Jpeg, 333, 251, true}},
    {"gray.jpg", {Format::Jpeg, 301, 199, true}},
    {"restart.jpg", {Format::Jpeg, 400, 300, true}},
    {"progressive.jpg", {Format::Jpeg, 500, 375, false}},
    {"image.png", {Format::Png, 320, 200, true}},
    {"anim.gif", {Format::Gif, 120, 90, false}},
    {"lossy.webp", {Format::WebP, 320, 240, false}},
    {"lossless.webp", {Format::WebP, 160, 120, false}},
    {"image.heic", {Format::Heic, 512, 384, false}},
    {"image.avif", {Format::Avif, 256, 192, false}},
    {"video.mp4", {Format::Mp4, 320, 240, true}},
    {"hevc.mp4", {Format::Mp4, 320, 240, true}},
    {"video.mov", {Format::Mov, 320, 240, true}},
    {"video.3gp", {Format::ThreeGp, 176, 144, true}},
    {"video.mkv", {Format::Mkv, 320, 240, false}},
    {"video.webm", {Format::WebM, 320, 240, false}},
    {"video.avi", {Format::Avi, 320, 240, false}},
    {"motion.jpg", {Format::Jpeg, 400, 300, true}},
};

static void testCompleteFixtures() {
    for (auto& [name, ex] : kFixtures) {
        auto d = load(name);
        if (d.empty()) { fprintf(stderr, "skip %s (missing)\n", name.c_str()); continue; }
        MediaInfo mi = analyzeBytes(d);
        CHECK(mi.integrity == Integrity::Complete, "%s: integrity %s (%s)", name.c_str(), integrityName(mi.integrity), mi.detail.c_str());
        CHECK(mi.format == ex.format, "%s: format %s", name.c_str(), formatName(mi.format));
        CHECK(mi.length == d.size(), "%s: length %llu != %zu (%s)", name.c_str(), (unsigned long long)mi.length, d.size(), mi.detail.c_str());
        CHECK(mi.width == ex.w && mi.height == ex.h, "%s: %dx%d", name.c_str(), mi.width, mi.height);
        CHECK(mi.deepChecked == ex.deep, "%s: deepChecked %d", name.c_str(), mi.deepChecked);
        if (mi.deepChecked) CHECK(mi.unitsVerified == mi.unitsExpected && mi.unitsExpected > 0, "%s: units %llu/%llu", name.c_str(),
                                  (unsigned long long)mi.unitsVerified, (unsigned long long)mi.unitsExpected);
    }
    MediaInfo mi = analyzeBytes(load("baseline_420.jpg"));
    CHECK(mi.hasEmbeddedThumbnail, "EXIF thumbnail not detected");
    mi = analyzeBytes(load("motion.jpg"));
    CHECK(mi.detail.find("motion") != std::string::npos, "motion photo video not included: %s", mi.detail.c_str());
    mi = analyzeBytes(load("video.mp4"));
    CHECK(mi.hasVideo && mi.hasAudio && mi.durationMs >= 1900 && mi.durationMs <= 2100, "mp4 facts: v%d a%d %lld", mi.hasVideo, mi.hasAudio,
          (long long)mi.durationMs);
}

static void testTruncation() {
    for (auto& [name, ex] : kFixtures) {
        auto d = load(name);
        if (d.empty()) continue;
        for (double frac : {0.5, 0.9, 0.99}) {
            std::vector<uint8_t> t(d.begin(), d.begin() + long(d.size() * frac));
            MediaInfo mi = analyzeBytes(t);
            if (name == "motion.jpg" && mi.integrity == Integrity::Complete) {
                // The still image is intact; only the appended clip was cut, and it must be left out.
                CHECK(mi.length < t.size() && mi.detail.find("incomplete") != std::string::npos, "motion truncated: %s", mi.detail.c_str());
                continue;
            }
            CHECK(mi.integrity != Integrity::Complete, "%s truncated to %.0f%% still Complete", name.c_str(), frac * 100);
        }
    }
}

static void testOverwrite() {
    // Overwriting a 4 KiB block in the middle of compressed data must be detected by deep checks.
    for (const char* name : {"baseline_420.jpg", "restart.jpg", "image.png", "video.mp4", "hevc.mp4", "video.mov"}) {
        auto d = load(name);
        if (d.empty()) continue;
        std::mt19937 rng(42);
        size_t at = d.size() / 2;
        for (size_t i = 0; i < 4096 && at + i < d.size(); i++) d[at + i] = uint8_t(rng());
        MediaInfo mi = analyzeBytes(d);
        CHECK(mi.integrity != Integrity::Complete, "%s with overwritten middle still Complete", name);
        if (std::string(name).find(".jpg") != std::string::npos)
            CHECK(mi.unitsVerified > 0 && mi.unitsVerified < mi.unitsExpected, "%s: partial units %llu/%llu", name,
                  (unsigned long long)mi.unitsVerified, (unsigned long long)mi.unitsExpected);
    }
}

static std::vector<uint8_t> noise(size_t n, uint32_t seed) {
    std::vector<uint8_t> v(n);
    std::mt19937 rng(seed);
    for (auto& b : v) b = uint8_t(rng());
    return v;
}

static void testExactLengthInGarbage() {
    // A file followed by unrelated data (as on a disk) must be cut at its own end.
    for (auto& [name, ex] : kFixtures) {
        auto d = load(name);
        if (d.empty()) continue;
        std::vector<uint8_t> blob = noise(4096, 1);
        size_t off = blob.size();
        blob.insert(blob.end(), d.begin(), d.end());
        auto tail = noise(65536, 2);
        blob.insert(blob.end(), tail.begin(), tail.end());
        MediaInfo mi = analyzeBytes(blob, off);
        CHECK(mi.integrity == Integrity::Complete && mi.length == d.size(), "%s inside garbage: %s length %llu != %zu (%s)", name.c_str(),
              integrityName(mi.integrity), (unsigned long long)mi.length, d.size(), mi.detail.c_str());
        // Followed by zeros (fresh card): same.
        std::vector<uint8_t> z(d);
        z.resize(d.size() + 32768, 0);
        mi = analyzeBytes(z);
        CHECK(mi.integrity == Integrity::Complete && mi.length == d.size(), "%s before zeros: length %llu", name.c_str(),
              (unsigned long long)mi.length);
    }
}

static void testCarver() {
    std::vector<uint8_t> img = noise(1 << 16, 3);
    std::vector<std::pair<uint64_t, size_t>> placed;
    uint32_t seed = 10;
    for (auto& [name, ex] : kFixtures) {
        auto d = load(name);
        if (d.empty()) continue;
        while (img.size() % 512) img.push_back(uint8_t(seed++));
        placed.push_back({img.size(), d.size()});
        img.insert(img.end(), d.begin(), d.end());
        auto gap = noise(512 * (1 + seed % 7), seed);
        img.insert(img.end(), gap.begin(), gap.end());
        seed++;
    }
    MemSource src(img);
    for (int threads : {1, 3}) {
        CarveOptions o;
        o.threads = threads;
        o.chunkSize = 1 << 20;
        Carver c(src, o);
        c.run();
        auto hits = c.drain();
        dedupeHits(hits);
        size_t found = 0;
        for (auto& [off, len] : placed) {
            bool ok = false;
            for (auto& h : hits) if (h.offset == off && h.info.length == len && h.info.integrity == Integrity::Complete) ok = true;
            CHECK(ok, "carver(threads=%d) missed file at %llu len %zu", threads, (unsigned long long)off, len);
            if (ok) found++;
        }
        size_t completeJunk = 0;
        for (auto& h : hits) {
            bool real = false;
            for (auto& [off, len] : placed) if (h.offset == off) real = true;
            if (!real && h.info.integrity == Integrity::Complete) completeJunk++;
        }
        CHECK(completeJunk == 0, "carver reported %zu Complete results that are not real files", completeJunk);
        CHECK(c.checkpoint() == src.size(), "checkpoint %llu", (unsigned long long)c.checkpoint());
        fprintf(stderr, "carver threads=%d: %zu/%zu found, %zu hits total\n", threads, found, placed.size(), hits.size());
    }
}

static void testFuzz() {
    // Mutated inputs must never crash or hang (run under ASan/UBSan).
    std::mt19937 rng(7);
    int runs = 0;
    for (auto& [name, ex] : kFixtures) {
        auto d = load(name);
        if (d.empty()) continue;
        for (int i = 0; i < 150; i++) {
            auto m = d;
            int flips = 1 + int(rng() % 16);
            for (int k = 0; k < flips; k++) {
                size_t pos = (k == 0 && rng() % 2) ? rng() % std::min<size_t>(m.size(), 512) : rng() % m.size();
                m[pos] = uint8_t(rng());
            }
            if (rng() % 4 == 0) m.resize(rng() % m.size() + 1);
            MediaInfo mi = analyzeBytes(m);
            CHECK(mi.length <= m.size(), "%s fuzz: length %llu beyond input %zu (%s %s %s)", name.c_str(), (unsigned long long)mi.length, m.size(),
                  formatName(mi.format), integrityName(mi.integrity), mi.detail.c_str());
            runs++;
        }
    }
    for (int i = 0; i < 300; i++) {
        auto m = noise(4096 + rng() % 8192, uint32_t(i));
        const uint8_t* sigs[] = {(const uint8_t*)"\xFF\xD8\xFF\xE0", (const uint8_t*)"\x00\x00\x00\x18" "ftyp",
                                 (const uint8_t*)"RIFF", (const uint8_t*)"\x1A\x45\xDF\xA3", (const uint8_t*)"\x89PNG\r\n\x1a\n"};
        size_t lens[] = {4, 8, 4, 4, 8};
        int s = i % 5;
        memcpy(m.data(), sigs[s], lens[s]);
        if (s == 2) memcpy(m.data() + 8, (i & 1) ? "WEBP" : "AVI ", 4);
        MediaInfo mi = analyzeBytes(m);
        CHECK(mi.integrity != Integrity::Complete, "random data after signature %d accepted as Complete", s);
        runs++;
    }
    fprintf(stderr, "fuzz: %d runs\n", runs);
}

static void testJson() {
    MediaInfo mi;
    mi.detail = "quote\" back\\ ctl\x01";
    std::string j = mediaInfoJson(mi);
    CHECK(j.find("\\\"") != std::string::npos && j.find("\\u0001") != std::string::npos, "escaping: %s", j.c_str());
}

int main() {
    testCompleteFixtures();
    testTruncation();
    testOverwrite();
    testExactLengthInGarbage();
    testCarver();
    testFuzz();
    testJson();
    fprintf(stderr, "%d passed, %d failed\n", g_passed, g_failed);
    return g_failed ? 1 : 0;
}
