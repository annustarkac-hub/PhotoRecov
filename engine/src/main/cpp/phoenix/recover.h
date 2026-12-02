// SPDX-License-Identifier: Apache-2.0
// Glue used by both the JNI bridge and the host CLI: deleted-entry recovery with content validation,
// and JSON serialization of results (the JNI boundary is JSON strings, parsed on the Kotlin side).
#pragma once

#include "carver.h"
#include "formats.h"
#include "volume.h"

namespace phoenix {

/** A file assembled from extents of another source (a file inside a volume). */
class ExtentSource : public ByteSource {
public:
    ExtentSource(const ByteSource& parent, std::vector<Extent> extents);
    uint64_t size() const override { return size_; }
    int64_t read(uint64_t off, void* buf, size_t n) const override;

private:
    const ByteSource& parent_;
    std::vector<Extent> ext_;
    std::vector<uint64_t> starts_;
    uint64_t size_ = 0;
};

struct FsResult {
    FileEntry entry;
    MediaInfo info;
};

/**
 * Enumerates deleted (and optionally live) regular files of the volume and validates the content
 * at their recorded location. Live files are reported only when includeLive is set, flagged
 * entry.deleted == false, and never as recovered deleted media.
 */
std::vector<FsResult> scanVolumeEntries(const ByteSource& src, FatVolume& vol, bool includeLive,
                                        bool mediaOnly, const std::atomic<int>* cancel);

class Json {
public:
    Json& raw(const std::string& s) { out_ += s; return *this; }
    Json& key(const char* k);
    Json& str(const char* k, const std::string& v);
    Json& num(const char* k, int64_t v);
    Json& unum(const char* k, uint64_t v);
    Json& boolean(const char* k, bool v);
    Json& open(char c) { comma(); out_ += c; first_ = true; return *this; }
    Json& openKey(const char* k, char c) { key(k); out_ += c; first_ = true; return *this; }
    Json& close(char c) { out_ += c; first_ = false; return *this; }
    const std::string& str() const { return out_; }
    static std::string escape(const std::string& s);

private:
    void comma() { if (!first_) out_ += ','; first_ = false; }
    std::string out_;
    bool first_ = true;
};

void writeMediaInfo(Json& j, const MediaInfo& mi);
std::string mediaInfoJson(const MediaInfo& mi);
std::string volumeInfoJson(const ByteSource& src);
std::string fsResultsJson(const std::vector<FsResult>& rs, const FatVolume& vol, uint64_t partitionOffset);
std::string carveHitsJson(const std::vector<CarveHit>& hits);

}  // namespace phoenix
