// SPDX-License-Identifier: Apache-2.0
// Read-only partition and FAT12/16/32 / exFAT parsing, including deleted directory entries.
#pragma once

#include <functional>

#include "common.h"

namespace phoenix {

enum class FsType : int { Unknown = 0, Fat12, Fat16, Fat32, ExFat, Ntfs, Ext4, F2fs };
const char* fsName(FsType t);

struct Partition {
    uint64_t offset = 0;
    uint64_t size = 0;
    std::string scheme;  // "mbr", "gpt", "none" (filesystem starts at sector 0)
    int index = 0;
    FsType fs = FsType::Unknown;
};

/** Partition table (MBR / GPT) or a superfloppy volume at offset 0. Never fails: may be empty. */
std::vector<Partition> detectPartitions(const ByteSource& src);
FsType detectFs(const ByteSource& src, uint64_t off);

struct Extent {
    uint64_t offset;  // absolute in the source
    uint64_t length;
};

struct FileEntry {
    std::string path;  // directory path, '/'-separated, without the name
    std::string name;
    uint64_t size = 0;
    uint32_t firstCluster = 0;
    bool deleted = false;
    bool directory = false;
    /** Data location is exact: live FAT chain, or exFAT NoFatChain stream (contiguous by definition). */
    bool locationExact = false;
    /** FAT: the first character of the 8.3 name was erased by deletion and is not recoverable. */
    bool firstCharLost = false;
    /** At least one cluster of this deleted file is currently allocated to something else. */
    bool overlapsAllocated = false;
    /** exFAT entry-set checksum verified (proves the deleted directory entry itself is intact). */
    bool entryChecksumOk = false;
    int64_t modifiedEpoch = 0;  // seconds, local time as stored (FAT has no time zone)
    std::vector<Extent> extents;
    std::string note;
};

class FatVolume {
public:
    /** Opens a FAT12/16/32 or exFAT volume at partition offset `base`. nullptr if not one. */
    static std::unique_ptr<FatVolume> open(const ByteSource& src, uint64_t base, std::string* error);

    FsType type() const { return type_; }
    uint32_t clusterSize() const { return clusterSize_; }
    uint32_t clusterCount() const { return clusterCount_; }
    uint64_t heapOffset() const { return heapOffset_; }  // absolute offset of cluster 2
    uint64_t volumeEnd() const { return volumeEnd_; }
    std::string label() const { return label_; }

    bool validCluster(uint64_t c) const { return c >= 2 && c < uint64_t(clusterCount_) + 2; }
    uint64_t clusterOffset(uint32_t c) const { return heapOffset_ + uint64_t(c - 2) * clusterSize_; }
    bool isFree(uint32_t c) const;
    /**
     * Extents of `bytes` bytes starting at `startCluster` and continuing through FREE clusters only,
     * skipping clusters currently allocated (to live files). This reconstructs a deleted file that was
     * written around files that still exist — the common fragmentation pattern on FAT/exFAT.
     */
    std::vector<Extent> freeRunExtents(uint32_t startCluster, uint64_t bytes, bool partialOk = false) const;
    /** First allocated cluster after c (c excluded), or 0 if none before the end. Bounded scan. */
    uint32_t nextAllocated(uint32_t c, uint32_t limit) const;
    /** Fraction of clusters free, from the allocation structures. */
    uint64_t freeClusters() const;

    /**
     * Enumerates live and deleted entries (deleted directories are descended where their content is
     * still a valid directory). Callback returns false to stop. `cancel` may be null.
     */
    void walk(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel = nullptr);

private:
    FatVolume(const ByteSource& src) : src_(src) {}
    bool load(uint64_t base, std::string* error);
    uint32_t next(uint32_t c) const;
    bool isEoc(uint32_t v) const;
    std::vector<uint32_t> chain(uint32_t first, uint64_t maxClusters) const;
    std::vector<uint8_t> readClusters(const std::vector<uint32_t>& cl, uint64_t maxBytes) const;
    std::vector<Extent> extentsFor(const std::vector<uint32_t>& cl, uint64_t size) const;
    void walkFat(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel);
    void walkExFat(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel);
    uint32_t guessDeletedStart(uint32_t lo, const std::string& name) const;

    const ByteSource& src_;
    FsType type_ = FsType::Unknown;
    uint64_t base_ = 0;
    uint32_t bytesPerSector_ = 512;
    uint32_t clusterSize_ = 0;
    uint32_t clusterCount_ = 0;
    uint64_t fatOffset_ = 0;
    uint64_t heapOffset_ = 0;
    uint64_t volumeEnd_ = 0;
    uint64_t rootDirOffset_ = 0;  // FAT12/16 fixed root
    uint32_t rootDirBytes_ = 0;
    uint32_t rootCluster_ = 0;
    std::vector<uint32_t> fat_;
    std::vector<uint8_t> bitmap_;  // exFAT allocation bitmap
    std::string label_;
};

}  // namespace phoenix
