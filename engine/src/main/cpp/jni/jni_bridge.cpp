// SPDX-License-Identifier: Apache-2.0
// JNI bridge. The boundary is deliberately narrow: file descriptors in, JSON strings out.
// Every function dup()s the descriptor it is given, so the Kotlin side may close its
// ParcelFileDescriptor at any time. Descriptors must be opened read-only ("r").
#include <android/log.h>
#include <jni.h>
#include <unistd.h>

#include <mutex>

#include "carver.h"
#include "recover.h"

using namespace phoenix;

#define JNI_FN(name) Java_com_phoenix_recovery_engine_NativeEngine_##name
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PhoenixEngine", __VA_ARGS__)

namespace {

jstring str(JNIEnv* env, const std::string& s) { return env->NewStringUTF(s.c_str()); }

std::string errorJson(const std::string& msg) { return "{\"error\":\"" + Json::escape(msg) + "\"}"; }

struct OwnedFd {
    int fd;
    explicit OwnedFd(int f) : fd(f >= 0 ? dup(f) : -1) {}
    ~OwnedFd() { if (fd >= 0) close(fd); }
};

struct CarveHandle {
    OwnedFd fd;
    FdSource src;
    std::unique_ptr<FatVolume> volume;
    std::unique_ptr<Carver> carver;
    std::vector<CarveHit> pending;
    std::mutex mu;
    explicit CarveHandle(int f, uint64_t size) : fd(f), src(fd.fd, size) {}
};

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL JNI_FN(version)(JNIEnv* env, jobject) {
    return str(env, "phoenix-engine 1.0 (" __DATE__ ")");
}

/** Validates the media that starts at `offset` (length <= 0: to the end). */
JNIEXPORT jstring JNICALL JNI_FN(analyzeFd)(JNIEnv* env, jobject, jint fd, jlong offset, jlong length) {
    OwnedFd f(fd);
    if (f.fd < 0) return str(env, errorJson("bad fd"));
    FdSource src(f.fd, 0, false);
    uint64_t off = uint64_t(offset);
    uint64_t max = length > 0 ? uint64_t(length) : (src.size() > off ? src.size() - off : 0);
    Reader r(src);
    return str(env, mediaInfoJson(analyzeAt(r, off, max)));
}

/** Partition table + file systems of a raw image / block device. */
JNIEXPORT jstring JNICALL JNI_FN(volumeInfo)(JNIEnv* env, jobject, jint fd) {
    OwnedFd f(fd);
    if (f.fd < 0) return str(env, errorJson("bad fd"));
    FdSource src(f.fd);
    return str(env, volumeInfoJson(src));
}

/** Deleted (and optionally live) entries of the FAT/exFAT volume at partitionOffset, validated. */
JNIEXPORT jstring JNICALL JNI_FN(scanVolume)(JNIEnv* env, jobject, jint fd, jlong partitionOffset, jboolean includeLive) {
    OwnedFd f(fd);
    if (f.fd < 0) return str(env, errorJson("bad fd"));
    FdSource src(f.fd);
    std::string err;
    auto vol = FatVolume::open(src, uint64_t(partitionOffset), &err);
    if (!vol) return str(env, errorJson(err));
    auto results = scanVolumeEntries(src, *vol, includeLive, true, nullptr);
    LOGI("scanVolume: %zu entries", results.size());
    return str(env, fsResultsJson(results, *vol, uint64_t(partitionOffset)));
}

/**
 * Starts a background carve. partitionOffset >= 0 restricts candidates to that FAT/exFAT volume's
 * free clusters (and aligns to its cluster size) unless allSpace is true. Returns a handle or 0.
 */
JNIEXPORT jlong JNICALL JNI_FN(carveStart)(JNIEnv* env, jobject, jint fd, jlong start, jlong end, jint alignment,
                                           jint threads, jlong partitionOffset, jboolean allSpace, jboolean keepDamaged) {
    auto* h = new CarveHandle(fd, 0);
    if (h->fd.fd < 0) { delete h; return 0; }
    CarveOptions o;
    o.start = uint64_t(start);
    o.end = uint64_t(end > 0 ? end : 0);
    o.alignment = uint32_t(alignment > 0 ? alignment : 512);
    o.threads = threads;
    o.keepDamaged = keepDamaged;
    if (partitionOffset >= 0) {
        std::string err;
        h->volume = FatVolume::open(h->src, uint64_t(partitionOffset), &err);
        if (h->volume) {
            if (o.start < h->volume->heapOffset()) o.start = h->volume->heapOffset();
            if (o.end == 0 || o.end > h->volume->volumeEnd()) o.end = h->volume->volumeEnd();
            o.alignment = h->volume->clusterSize();
            o.alignBase = h->volume->heapOffset();
            if (!allSpace) o.freeMap = h->volume.get();
        }
    }
    h->carver.reset(new Carver(h->src, o));
    h->carver->start();
    return reinterpret_cast<jlong>(h);
}

/** Progress plus up to maxHits newly found results. */
JNIEXPORT jstring JNICALL JNI_FN(carvePoll)(JNIEnv* env, jobject, jlong handle, jint maxHits) {
    auto* h = reinterpret_cast<CarveHandle*>(handle);
    if (!h) return str(env, errorJson("no handle"));
    std::lock_guard<std::mutex> g(h->mu);
    bool finished = h->carver->finished();
    for (auto& x : h->carver->drain()) h->pending.push_back(std::move(x));
    size_t n = std::min(h->pending.size(), size_t(maxHits > 0 ? maxHits : 256));
    std::vector<CarveHit> out(std::make_move_iterator(h->pending.begin()), std::make_move_iterator(h->pending.begin() + long(n)));
    h->pending.erase(h->pending.begin(), h->pending.begin() + long(n));
    Json j;
    j.open('{')
        .unum("bytesDone", h->carver->bytesDone())
        .unum("total", h->carver->total())
        .unum("checkpoint", h->carver->checkpoint())
        .unum("candidates", h->carver->candidates())
        .boolean("finished", finished && h->pending.empty())
        .key("hits")
        .raw(carveHitsJson(out))
        .close('}');
    return str(env, j.str());
}

/** state: 0 run, 1 pause, 2 cancel. throttleMs: sleep per 4 MiB read (thermal management). */
JNIEXPORT void JNICALL JNI_FN(carveControl)(JNIEnv*, jobject, jlong handle, jint state, jint throttleMs) {
    auto* h = reinterpret_cast<CarveHandle*>(handle);
    if (!h) return;
    h->carver->setState(Carver::State(state));
    h->carver->setThrottleMs(throttleMs);
}

JNIEXPORT void JNICALL JNI_FN(carveRelease)(JNIEnv*, jobject, jlong handle) {
    auto* h = reinterpret_cast<CarveHandle*>(handle);
    if (!h) return;
    h->carver->setState(Carver::Cancelled);
    h->carver->join();
    delete h;
}

}  // extern "C"
