// SPDX-License-Identifier: Apache-2.0
// Signature carver with structural validation.
//
// Candidate starts are tested only at `alignment` boundaries (512 bytes by default; the cluster size
// when the volume is known), because a file system always starts a file at an allocation-unit
// boundary. Every candidate is validated by the format analyzers, which also determine its exact
// length from its own structure — no "max size" padding is ever written out as part of a file.
//
// Threads take fixed-size chunks from a shared counter. Pause/cancel/throttle are atomics checked
// between 4 MiB reads. `checkpoint()` is an offset below which every chunk is finished, so a scan can
// be resumed after the app is killed.
#pragma once

#include <mutex>
#include <thread>

#include "common.h"
#include "formats.h"
#include "volume.h"

namespace phoenix {

struct CarveOptions {
    uint64_t start = 0;
    uint64_t end = 0;  // 0 = end of source
    uint32_t alignment = 512;
    uint64_t alignBase = 0;  // offsets tested are alignBase + k * alignment
    int threads = 2;
    uint64_t chunkSize = 32u << 20;
    uint64_t minSize = 512;
    uint64_t maxImageSize = 512u << 20;
    uint64_t maxVideoSize = 64ull << 30;
    /** Bit (1 << int(Format)) per format to report. */
    uint32_t formatMask = 0xFFFFFFFFu & ~(1u << int(Format::M4a));
    /** When set, only start candidates inside clusters this volume marks free. Not owned. */
    const FatVolume* freeMap = nullptr;
    /** Report candidates that failed validation as well (integrity Corrupt/Truncated). */
    bool keepDamaged = true;
};

struct CarveHit {
    uint64_t offset = 0;
    MediaInfo info;
    /** Empty: contiguous [offset, offset + info.length). Otherwise the physical pieces, in order. */
    std::vector<Extent> extents;
};

class Carver {
public:
    Carver(const ByteSource& src, CarveOptions opt);
    ~Carver();

    /** Blocking scan. Safe to call once. */
    void run();
    /** Starts run() on a background thread. */
    void start();
    void join();

    enum State : int { Running = 0, Paused = 1, Cancelled = 2 };
    void setState(State s) { state_.store(s); }
    void setThrottleMs(int ms) { throttleMs_.store(ms); }

    uint64_t total() const { return end_ - start_; }
    uint64_t bytesDone() const { return bytesDone_.load(); }
    uint64_t checkpoint() const;
    bool finished() const { return finished_.load(); }
    uint64_t candidates() const { return candidates_.load(); }

    /** Removes and returns hits found since the last call. Thread-safe. */
    std::vector<CarveHit> drain();

private:
    void worker();
    void scanChunk(Reader& reader, uint64_t cs, uint64_t ce, std::vector<uint8_t>& buf);
    uint64_t alignUp(uint64_t v) const;
    void retryThroughFreeClusters(uint64_t o, uint64_t maxLen, Format f, MediaInfo& mi, std::vector<Extent>& pieces);
    void tryReassembly(uint32_t startCluster, Format f, MediaInfo& mi, std::vector<Extent>& pieces);
    static constexpr uint64_t kFreeRunMax = 1ull << 30;  // reassemble files up to 1 GiB this way
    bool allowed(uint64_t off) const;

    const ByteSource& src_;
    CarveOptions opt_;
    uint64_t start_, end_;
    uint64_t chunks_;
    std::atomic<uint64_t> nextChunk_{0};
    std::unique_ptr<std::atomic<uint8_t>[]> done_;
    std::atomic<uint64_t> bytesDone_{0};
    std::atomic<uint64_t> candidates_{0};
    std::atomic<int> state_{Running};
    std::atomic<int> throttleMs_{0};
    std::atomic<bool> finished_{false};
    std::mutex mu_;
    std::vector<CarveHit> hits_;
    std::thread runner_;
};

/**
 * Removes hits fully contained in a Complete hit that starts earlier (embedded thumbnails, frames
 * inside videos, duplicates from chunk overlap) and exact duplicates. Input order irrelevant.
 */
void dedupeHits(std::vector<CarveHit>& hits);

}  // namespace phoenix
