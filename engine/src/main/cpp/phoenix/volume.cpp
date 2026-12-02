// SPDX-License-Identifier: Apache-2.0
// Implemented from the Microsoft FAT32 File System Specification (1.03) and the Microsoft exFAT
// File System Specification (2019, public). Read-only: nothing here ever writes to the source.
#include "volume.h"

#include <algorithm>
#include <ctime>
#include <deque>
#include <set>

#include "formats.h"

namespace phoenix {

const char* fsName(FsType t) {
    switch (t) {
        case FsType::Fat12: return "FAT12";
        case FsType::Fat16: return "FAT16";
        case FsType::Fat32: return "FAT32";
        case FsType::ExFat: return "exFAT";
        case FsType::Ntfs: return "NTFS";
        case FsType::Ext4: return "ext4";
        case FsType::F2fs: return "F2FS";
        default: return "unknown";
    }
}

namespace {

bool pow2(uint32_t v) { return v && !(v & (v - 1)); }

struct FatBpb {
    uint32_t bps, spc, reserved, nfats, rootEnt, fatSz, total;
    bool fat32Layout;  // BPB_FATSz16 == 0: the FAT32 BPB layout (how Linux and Windows decide)
};

bool parseFatBpb(const uint8_t* b, FatBpb& o) {
    if (!(b[0] == 0xEB || b[0] == 0xE9)) return false;
    if (b[510] != 0x55 || b[511] != 0xAA) return false;
    o.bps = rd_le16(b + 11);
    o.spc = b[13];
    o.reserved = rd_le16(b + 14);
    o.nfats = b[16];
    o.rootEnt = rd_le16(b + 17);
    uint32_t t16 = rd_le16(b + 19), f16 = rd_le16(b + 22);
    o.total = t16 ? t16 : rd_le32(b + 32);
    o.fatSz = f16 ? f16 : rd_le32(b + 36);
    o.fat32Layout = f16 == 0 && o.rootEnt == 0;
    if (o.bps < 512 || o.bps > 4096 || !pow2(o.bps)) return false;
    if (!pow2(o.spc) || o.reserved == 0 || o.nfats < 1 || o.nfats > 2 || o.fatSz == 0 || o.total == 0) return false;
    return true;
}

uint64_t fatClusterCount(const FatBpb& o) {
    uint64_t rootSec = (uint64_t(o.rootEnt) * 32 + o.bps - 1) / o.bps;
    uint64_t meta = uint64_t(o.reserved) + uint64_t(o.nfats) * o.fatSz + rootSec;
    if (meta >= o.total) return 0;
    return (o.total - meta) / o.spc;
}

std::string utf16ToUtf8(const std::vector<uint16_t>& in) {
    std::string out;
    for (size_t i = 0; i < in.size(); i++) {
        uint32_t c = in[i];
        if (c == 0) break;
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < in.size() && in[i + 1] >= 0xDC00 && in[i + 1] <= 0xDFFF) {
            c = 0x10000 + ((c - 0xD800) << 10) + (in[i + 1] - 0xDC00);
            i++;
        } else if (c >= 0xD800 && c <= 0xDFFF) {
            c = 0xFFFD;
        }
        if (c == '/' || c < 0x20) c = '_';  // never let a stored name create path components
        if (c < 0x80) out += char(c);
        else if (c < 0x800) { out += char(0xC0 | (c >> 6)); out += char(0x80 | (c & 0x3F)); }
        else if (c < 0x10000) { out += char(0xE0 | (c >> 12)); out += char(0x80 | ((c >> 6) & 0x3F)); out += char(0x80 | (c & 0x3F)); }
        else { out += char(0xF0 | (c >> 18)); out += char(0x80 | ((c >> 12) & 0x3F)); out += char(0x80 | ((c >> 6) & 0x3F)); out += char(0x80 | (c & 0x3F)); }
    }
    return out;
}

int64_t dosToEpoch(uint32_t date, uint32_t time) {
    if (date == 0) return 0;
    struct tm t {};
    t.tm_year = int((date >> 9) & 0x7F) + 80;
    t.tm_mon = int((date >> 5) & 0x0F) - 1;
    t.tm_mday = int(date & 0x1F);
    t.tm_hour = int((time >> 11) & 0x1F);
    t.tm_min = int((time >> 5) & 0x3F);
    t.tm_sec = int(time & 0x1F) * 2;
    if (t.tm_mon < 0 || t.tm_mon > 11 || t.tm_mday < 1) return 0;
    // Stored as local wall-clock time with no zone; reported as if UTC (documented).
    return int64_t(timegm(&t));
}

uint8_t lfnChecksum(const uint8_t* sfn) {
    uint8_t s = 0;
    for (int i = 0; i < 11; i++) s = uint8_t(((s & 1) << 7) + (s >> 1) + sfn[i]);
    return s;
}

std::string sfnToName(const uint8_t* e, bool deleted) {
    std::string base, ext;
    for (int i = 0; i < 8; i++) {
        char c = char(e[i]);
        if (i == 0 && deleted) c = '_';
        else if (i == 0 && e[0] == 0x05) c = char(0xE5);
        if (c == ' ') continue;
        if ((uint8_t)c < 0x20 || c == '/') c = '_';
        base += (e[12] & 0x08) ? char(tolower(c)) : c;
    }
    for (int i = 8; i < 11; i++) {
        char c = char(e[i]);
        if (c == ' ') continue;
        if ((uint8_t)c < 0x20 || c == '/') c = '_';
        ext += (e[12] & 0x10) ? char(tolower(c)) : c;
    }
    return ext.empty() ? base : base + "." + ext;
}

Format formatForName(const std::string& n) {
    auto dot = n.find_last_of('.');
    if (dot == std::string::npos) return Format::Unknown;
    std::string e = n.substr(dot + 1);
    for (auto& c : e) c = char(tolower(c));
    if (e == "jpg" || e == "jpeg") return Format::Jpeg;
    if (e == "png") return Format::Png;
    if (e == "gif") return Format::Gif;
    if (e == "webp") return Format::WebP;
    if (e == "heic" || e == "heif" || e == "avif" || e == "mp4" || e == "mov" || e == "3gp" || e == "m4v") return Format::Mp4;
    if (e == "avi") return Format::Avi;
    if (e == "mkv" || e == "webm") return Format::Mkv;
    return Format::Unknown;
}

}  // namespace

FsType detectFs(const ByteSource& src, uint64_t off) {
    uint8_t b[2048];
    if (src.read(off, b, sizeof b) < 1100) return FsType::Unknown;
    if (memcmp(b + 3, "EXFAT   ", 8) == 0) return FsType::ExFat;
    if (memcmp(b + 3, "NTFS    ", 8) == 0) return FsType::Ntfs;
    if (rd_le16(b + 1024 + 56) == 0xEF53) return FsType::Ext4;
    if (rd_le32(b + 1024) == 0xF2F52010u) return FsType::F2fs;
    FatBpb o;
    if (parseFatBpb(b, o)) {
        uint64_t n = fatClusterCount(o);
        if (n == 0) return FsType::Unknown;
        if (o.fat32Layout) return FsType::Fat32;
        if (n < 4085) return FsType::Fat12;
        if (n < 65525) return FsType::Fat16;
        return FsType::Fat32;
    }
    return FsType::Unknown;
}

std::vector<Partition> detectPartitions(const ByteSource& src) {
    std::vector<Partition> out;
    uint64_t size = src.size();
    FsType whole = detectFs(src, 0);
    if (whole != FsType::Unknown) {
        out.push_back({0, size, "none", 0, whole});
        return out;
    }
    uint8_t mbr[512];
    if (src.read(0, mbr, 512) != 512 || mbr[510] != 0x55 || mbr[511] != 0xAA) return out;
    bool gpt = false;
    for (int i = 0; i < 4; i++) if (mbr[446 + i * 16 + 4] == 0xEE) gpt = true;
    if (gpt) {
        for (uint32_t sector : {512u, 4096u}) {
            uint8_t h[92];
            if (src.read(sector, h, 92) != 92 || memcmp(h, "EFI PART", 8) != 0) continue;
            uint64_t lba = rd_le64(h + 72);
            uint32_t n = rd_le32(h + 80), esz = rd_le32(h + 84);
            if (esz < 128 || esz > 4096 || n > 1024) continue;
            for (uint32_t i = 0; i < n; i++) {
                uint8_t e[128];
                if (src.read(lba * sector + uint64_t(i) * esz, e, 128) != 128) break;
                bool used = false;
                for (int k = 0; k < 16; k++) if (e[k]) used = true;
                if (!used) continue;
                uint64_t first = rd_le64(e + 32), last = rd_le64(e + 40);
                if (last < first || (last + 1) * sector > size) continue;
                Partition p{first * sector, (last - first + 1) * sector, "gpt", int(i) + 1, FsType::Unknown};
                p.fs = detectFs(src, p.offset);
                out.push_back(p);
            }
            return out;
        }
        return out;
    }
    std::function<void(uint64_t, uint64_t, int)> ebr;
    int index = 0;
    for (int i = 0; i < 4; i++) {
        const uint8_t* e = mbr + 446 + i * 16;
        uint8_t type = e[4];
        uint64_t lba = rd_le32(e + 8), cnt = rd_le32(e + 12);
        if (!type || !cnt) continue;
        if (type == 0x05 || type == 0x0F || type == 0x85) {
            // Logical partitions: follow the EBR chain (bounded).
            uint64_t extBase = lba, cur = lba;
            for (int k = 0; k < 64; k++) {
                uint8_t b[512];
                if (src.read(cur * 512, b, 512) != 512 || b[510] != 0x55 || b[511] != 0xAA) break;
                const uint8_t* l = b + 446;
                if (l[4] && rd_le32(l + 12)) {
                    Partition p{(cur + rd_le32(l + 8)) * 512, uint64_t(rd_le32(l + 12)) * 512, "mbr", 5 + k, FsType::Unknown};
                    if (p.offset + p.size <= size) { p.fs = detectFs(src, p.offset); out.push_back(p); }
                }
                const uint8_t* nx = b + 446 + 16;
                if (!(nx[4] == 0x05 || nx[4] == 0x0F) || !rd_le32(nx + 8)) break;
                cur = extBase + rd_le32(nx + 8);
            }
            continue;
        }
        Partition p{lba * 512, cnt * 512, "mbr", ++index, FsType::Unknown};
        if (p.offset >= size) continue;
        if (p.offset + p.size > size) p.size = size - p.offset;
        p.fs = detectFs(src, p.offset);
        out.push_back(p);
    }
    return out;
}

// ------------------------------------------------------------------------------------- FatVolume

std::unique_ptr<FatVolume> FatVolume::open(const ByteSource& src, uint64_t base, std::string* error) {
    std::unique_ptr<FatVolume> v(new FatVolume(src));
    if (!v->load(base, error)) return nullptr;
    return v;
}

bool FatVolume::load(uint64_t base, std::string* error) {
    base_ = base;
    uint8_t b[512];
    if (src_.read(base, b, 512) != 512) { if (error) *error = "cannot read boot sector"; return false; }
    constexpr uint64_t kMaxClusters = 64u * 1024u * 1024u;
    if (memcmp(b + 3, "EXFAT   ", 8) == 0) {
        type_ = FsType::ExFat;
        uint32_t bpsShift = b[108], spcShift = b[109];
        if (bpsShift < 9 || bpsShift > 12 || spcShift > 25 - bpsShift) { if (error) *error = "bad exFAT geometry"; return false; }
        bytesPerSector_ = 1u << bpsShift;
        clusterSize_ = 1u << (bpsShift + spcShift);
        fatOffset_ = base + uint64_t(rd_le32(b + 80)) * bytesPerSector_;
        heapOffset_ = base + uint64_t(rd_le32(b + 88)) * bytesPerSector_;
        clusterCount_ = rd_le32(b + 92);
        rootCluster_ = rd_le32(b + 96);
        volumeEnd_ = base + rd_le64(b + 72) * bytesPerSector_;
        if (clusterCount_ == 0 || clusterCount_ > kMaxClusters) { if (error) *error = "unsupported cluster count"; return false; }
    } else {
        FatBpb o;
        if (!parseFatBpb(b, o)) { if (error) *error = "not a FAT volume"; return false; }
        uint64_t n = fatClusterCount(o);
        if (n == 0 || n > kMaxClusters) { if (error) *error = "unsupported cluster count"; return false; }
        type_ = o.fat32Layout ? FsType::Fat32 : n < 4085 ? FsType::Fat12 : n < 65525 ? FsType::Fat16 : FsType::Fat32;
        bytesPerSector_ = o.bps;
        clusterSize_ = o.bps * o.spc;
        clusterCount_ = uint32_t(n);
        fatOffset_ = base + uint64_t(o.reserved) * o.bps;
        rootDirOffset_ = fatOffset_ + uint64_t(o.nfats) * o.fatSz * o.bps;
        rootDirBytes_ = ((o.rootEnt * 32u + o.bps - 1) / o.bps) * o.bps;
        heapOffset_ = rootDirOffset_ + rootDirBytes_;
        volumeEnd_ = base + uint64_t(o.total) * o.bps;
        rootCluster_ = type_ == FsType::Fat32 ? rd_le32(b + 44) : 0;
        const uint8_t* lab = b + (type_ == FsType::Fat32 ? 71 : 43);
        std::string l(reinterpret_cast<const char*>(lab), 11);
        while (!l.empty() && l.back() == ' ') l.pop_back();
        if (l != "NO NAME") label_ = l;
    }
    // Load the first FAT.
    uint64_t entries = uint64_t(clusterCount_) + 2;
    fat_.assign(size_t(entries), 0);
    if (type_ == FsType::Fat12) {
        std::vector<uint8_t> raw(size_t(entries * 3 / 2 + 2));
        src_.read(fatOffset_, raw.data(), raw.size());
        for (uint64_t c = 0; c < entries; c++) {
            uint64_t o = c + c / 2;
            uint32_t v = rd_le16(raw.data() + o);
            fat_[c] = (c & 1) ? (v >> 4) : (v & 0xFFF);
        }
    } else {
        size_t w = type_ == FsType::Fat16 ? 2 : 4;
        std::vector<uint8_t> raw(size_t(entries) * w);
        if (src_.read(fatOffset_, raw.data(), raw.size()) != int64_t(raw.size())) { if (error) *error = "cannot read FAT"; return false; }
        for (uint64_t c = 0; c < entries; c++)
            fat_[c] = w == 2 ? rd_le16(raw.data() + c * 2) : (rd_le32(raw.data() + c * 4) & (type_ == FsType::Fat32 ? 0x0FFFFFFFu : 0xFFFFFFFFu));
    }
    if (type_ == FsType::ExFat) {
        // Find the allocation bitmap (0x81) and label (0x83) in the root directory.
        std::vector<uint32_t> rc = chain(rootCluster_, 4096);
        std::vector<uint8_t> root = readClusters(rc, 4u << 20);
        for (size_t i = 0; i + 32 <= root.size(); i += 32) {
            const uint8_t* e = root.data() + i;
            if (e[0] == 0x00) break;
            if (e[0] == 0x81 && bitmap_.empty()) {
                uint32_t first = rd_le32(e + 20);
                uint64_t len = rd_le64(e + 24);
                if (len < (uint64_t(clusterCount_) + 7) / 8 || len > (64u << 20)) continue;
                uint64_t ncl = (len + clusterSize_ - 1) / clusterSize_;
                std::vector<uint32_t> bc = chain(first, ncl);
                if (bc.size() < ncl) { bc.clear(); for (uint64_t k = 0; k < ncl; k++) bc.push_back(first + uint32_t(k)); }
                bitmap_ = readClusters(bc, len);
                bitmap_.resize(size_t(len));
            } else if (e[0] == 0x83) {
                std::vector<uint16_t> u;
                for (int k = 0; k < std::min<int>(e[1], 11); k++) u.push_back(uint16_t(rd_le16(e + 2 + k * 2)));
                label_ = utf16ToUtf8(u);
            }
        }
        if (bitmap_.empty()) { if (error) *error = "exFAT allocation bitmap not found"; return false; }
    }
    return true;
}

bool FatVolume::isFree(uint32_t c) const {
    if (!validCluster(c)) return false;
    if (type_ == FsType::ExFat) {
        uint32_t i = c - 2;
        return (i / 8 < bitmap_.size()) && !(bitmap_[i / 8] & (1u << (i % 8)));
    }
    return fat_[c] == 0;
}

std::vector<Extent> FatVolume::freeRunExtents(uint32_t startCluster, uint64_t bytes, bool partialOk) const {
    std::vector<Extent> ex;
    if (!validCluster(startCluster)) return ex;
    uint64_t left = bytes;
    uint64_t guard = 0;
    for (uint64_t c = startCluster; left > 0 && validCluster(c) && guard++ <= clusterCount_; c++) {
        if (c != startCluster && !isFree(uint32_t(c))) continue;
        uint64_t n = std::min<uint64_t>(left, clusterSize_);
        uint64_t o = clusterOffset(uint32_t(c));
        if (!ex.empty() && ex.back().offset + ex.back().length == o) ex.back().length += n;
        else ex.push_back({o, n});
        left -= n;
    }
    if (left > 0 && !partialOk) ex.clear();  // ran off the end of the volume
    return ex;
}

uint32_t FatVolume::nextAllocated(uint32_t c, uint32_t limit) const {
    for (uint64_t k = uint64_t(c) + 1; k < uint64_t(c) + 1 + limit && validCluster(k); k++)
        if (!isFree(uint32_t(k))) return uint32_t(k);
    return 0;
}

uint64_t FatVolume::freeClusters() const {
    uint64_t n = 0;
    for (uint32_t c = 2; c < clusterCount_ + 2; c++) if (isFree(c)) n++;
    return n;
}

bool FatVolume::isEoc(uint32_t v) const {
    switch (type_) {
        case FsType::Fat12: return v >= 0xFF8;
        case FsType::Fat16: return v >= 0xFFF8;
        case FsType::Fat32: return v >= 0x0FFFFFF8;
        default: return v >= 0xFFFFFFF8u;
    }
}

uint32_t FatVolume::next(uint32_t c) const { return c < fat_.size() ? fat_[c] : 0; }

std::vector<uint32_t> FatVolume::chain(uint32_t first, uint64_t maxClusters) const {
    std::vector<uint32_t> out;
    uint32_t c = first;
    while (validCluster(c) && out.size() < maxClusters && out.size() <= clusterCount_) {
        out.push_back(c);
        uint32_t n = next(c);
        if (isEoc(n) || n == 0 || !validCluster(n)) break;
        c = n;
    }
    return out;
}

std::vector<uint8_t> FatVolume::readClusters(const std::vector<uint32_t>& cl, uint64_t maxBytes) const {
    std::vector<uint8_t> out;
    for (uint32_t c : cl) {
        if (out.size() >= maxBytes) break;
        size_t at = out.size();
        out.resize(at + clusterSize_);
        if (src_.read(clusterOffset(c), out.data() + at, clusterSize_) != int64_t(clusterSize_)) {
            out.resize(at);
            break;
        }
    }
    if (out.size() > maxBytes) out.resize(size_t(maxBytes));
    return out;
}

std::vector<Extent> FatVolume::extentsFor(const std::vector<uint32_t>& cl, uint64_t size) const {
    std::vector<Extent> ex;
    uint64_t left = size;
    for (uint32_t c : cl) {
        if (left == 0) break;
        uint64_t n = std::min<uint64_t>(left, clusterSize_);
        uint64_t o = clusterOffset(c);
        if (!ex.empty() && ex.back().offset + ex.back().length == o) ex.back().length += n;
        else ex.push_back({o, n});
        left -= n;
    }
    return ex;
}

uint32_t FatVolume::guessDeletedStart(uint32_t lo, const std::string& name) const {
    Format want = formatForName(name);
    if (want == Format::Unknown) return lo;
    auto matches = [&](uint32_t c) {
        uint8_t h[16];
        if (!validCluster(c) || src_.read(clusterOffset(c), h, 16) != 16) return false;
        Format f = quickMatch(h, 16);
        return f == want || (want == Format::Mkv && f == Format::Mkv);
    };
    if (matches(lo)) return lo;
    uint32_t found = 0;
    int hits = 0;
    for (uint32_t hi = 1; hi <= (clusterCount_ + 1) >> 16; hi++) {
        uint32_t c = (hi << 16) | lo;
        if (isFree(c) && matches(c)) { found = c; hits++; }
    }
    return hits == 1 ? found : lo;
}

void FatVolume::walk(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel) {
    if (type_ == FsType::ExFat) walkExFat(cb, cancel);
    else walkFat(cb, cancel);
}

namespace {
struct DirJob {
    std::vector<uint32_t> clusters;  // empty + fixedRoot = FAT12/16 root region
    bool fixedRoot = false;
    uint64_t bytes = 0;              // exFAT: directory data length
    std::string path;
    bool deleted = false;
    int depth = 0;
};
constexpr size_t kMaxDirBytes = 32u << 20;
constexpr int kMaxDepth = 64;
}  // namespace

void FatVolume::walkFat(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel) {
    std::deque<DirJob> q;
    std::set<uint32_t> visited;
    DirJob root;
    if (type_ == FsType::Fat32) { root.clusters = chain(rootCluster_, kMaxDirBytes / clusterSize_); visited.insert(rootCluster_); }
    else root.fixedRoot = true;
    q.push_back(root);
    while (!q.empty()) {
        if (cancel && cancel->load()) return;
        DirJob job = std::move(q.front());
        q.pop_front();
        std::vector<uint8_t> buf;
        if (job.fixedRoot) {
            buf.resize(rootDirBytes_);
            if (src_.read(rootDirOffset_, buf.data(), buf.size()) != int64_t(buf.size())) continue;
        } else {
            buf = readClusters(job.clusters, kMaxDirBytes);
        }
        std::vector<std::vector<uint16_t>> lfn;  // parts in on-disk order
        int lfnSum = -1;
        for (size_t i = 0; i + 32 <= buf.size(); i += 32) {
            const uint8_t* e = buf.data() + i;
            uint8_t b0 = e[0], attr = e[11];
            if (b0 == 0x00) break;
            bool del = b0 == 0xE5 || job.deleted;
            if ((attr & 0x3F) == 0x0F) {
                if (rd_le16(e + 26) != 0) { lfn.clear(); continue; }
                int sum = e[13];
                bool startNew = (b0 != 0xE5) ? (b0 & 0x40) != 0 : (lfn.empty() || sum != lfnSum);
                if (startNew) lfn.clear();
                if (!lfn.empty() && sum != lfnSum) lfn.clear();
                std::vector<uint16_t> part;
                for (int o : {1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30}) part.push_back(uint16_t(rd_le16(e + o)));
                lfn.push_back(part);
                lfnSum = sum;
                continue;
            }
            if (attr & 0x08) { lfn.clear(); continue; }
            if (b0 == '.' && !del) { lfn.clear(); continue; }  // "." and ".."
            if (b0 == '.' && (e[1] == ' ' || e[1] == '.')) { lfn.clear(); continue; }
            // Plausibility of the 8.3 name (deleted slots may hold garbage).
            bool plausible = true;
            for (int k = 1; k < 11; k++) if (e[k] < 0x20 && e[k] != 0x05) plausible = false;
            if (!plausible) { lfn.clear(); continue; }

            FileEntry fe;
            fe.deleted = del;
            fe.directory = attr & 0x10;
            fe.path = job.path;
            std::string longName;
            if (!lfn.empty()) {
                uint8_t sfn[11];
                memcpy(sfn, e, 11);
                bool sumOk = false;
                if (b0 == 0xE5) {
                    // The first 8.3 character was overwritten by 0xE5: recover it from the LFN checksum.
                    for (int ch = 0x20; ch < 0x100 && !sumOk; ch++) { sfn[0] = uint8_t(ch); sumOk = lfnChecksum(sfn) == lfnSum; }
                } else {
                    sumOk = lfnChecksum(sfn) == lfnSum;
                }
                if (sumOk) {
                    std::vector<uint16_t> all;
                    for (auto it = lfn.rbegin(); it != lfn.rend(); ++it)
                        for (uint16_t c : *it) { if (c == 0x0000 || c == 0xFFFF) break; all.push_back(c); }
                    longName = utf16ToUtf8(all);
                }
            }
            lfn.clear();
            if (!longName.empty()) fe.name = longName;
            else {
                fe.name = sfnToName(e, b0 == 0xE5);
                fe.firstCharLost = b0 == 0xE5;
            }
            fe.size = rd_le32(e + 28);
            uint32_t hi = type_ == FsType::Fat32 ? rd_le16(e + 20) : 0;
            uint32_t lo = rd_le16(e + 26);
            fe.firstCluster = (hi << 16) | lo;
            fe.modifiedEpoch = dosToEpoch(rd_le16(e + 24), rd_le16(e + 22));

            if (!del) {
                uint64_t need = fe.directory ? kMaxDirBytes / clusterSize_ : (fe.size + clusterSize_ - 1) / clusterSize_;
                std::vector<uint32_t> cl = chain(fe.firstCluster, need);
                fe.locationExact = true;
                if (!fe.directory) {
                    fe.extents = extentsFor(cl, fe.size);
                    if (uint64_t(cl.size()) * clusterSize_ < fe.size) fe.note = "FAT chain shorter than file size";
                }
                if (!cb(fe)) return;
                if (fe.directory && job.depth < kMaxDepth && !cl.empty() && visited.insert(cl[0]).second) {
                    DirJob d;
                    d.clusters = cl;
                    d.path = job.path + "/" + fe.name;
                    d.depth = job.depth + 1;
                    q.push_back(d);
                }
                continue;
            }
            // Deleted: the FAT chain was zeroed on deletion; assume the data was contiguous.
            if (type_ == FsType::Fat32 && hi == 0 && !fe.directory) {
                uint32_t g = guessDeletedStart(lo, fe.name);
                if (g != fe.firstCluster) { fe.firstCluster = g; fe.note = "start cluster high word reconstructed"; }
            }
            if (!validCluster(fe.firstCluster)) {
                if (fe.size > 0 || fe.directory) { fe.note = "no valid start cluster"; if (!cb(fe)) return; }
                continue;
            }
            if (fe.directory) {
                // Probe: a directory cluster starts with the "." entry.
                uint8_t d[64];
                if (src_.read(clusterOffset(fe.firstCluster), d, 64) == 64 && d[0] == '.' && d[1] == ' ' && (d[11] & 0x10) &&
                    job.depth < kMaxDepth && visited.insert(fe.firstCluster).second) {
                    if (!cb(fe)) return;
                    DirJob dj;
                    dj.clusters.push_back(fe.firstCluster);
                    for (uint32_t k = 1; k < 64; k++) {
                        uint32_t c = fe.firstCluster + k;
                        uint8_t x[32];
                        if (!validCluster(c) || !isFree(c) || src_.read(clusterOffset(c), x, 32) != 32) break;
                        if (x[0] == 0 || (x[11] & 0xC0)) break;
                        dj.clusters.push_back(c);
                    }
                    dj.path = job.path + "/" + fe.name;
                    dj.deleted = true;
                    dj.depth = job.depth + 1;
                    q.push_back(dj);
                }
                continue;
            }
            uint64_t n = (fe.size + clusterSize_ - 1) / clusterSize_;
            if (n == 0 || uint64_t(fe.firstCluster) + n > uint64_t(clusterCount_) + 2) {
                if (n) fe.note = "extends past end of volume";
                if (!cb(fe)) return;
                continue;
            }
            std::vector<uint32_t> cl;
            for (uint64_t k = 0; k < n; k++) {
                uint32_t c = fe.firstCluster + uint32_t(k);
                if (!isFree(c)) fe.overlapsAllocated = true;
                cl.push_back(c);
            }
            fe.extents = extentsFor(cl, fe.size);
            if (fe.note.empty()) fe.note = "contiguous allocation assumed (FAT chain erased on delete)";
            if (!cb(fe)) return;
        }
    }
}

void FatVolume::walkExFat(const std::function<bool(const FileEntry&)>& cb, const std::atomic<int>* cancel) {
    std::deque<DirJob> q;
    std::set<uint32_t> visited;
    DirJob root;
    root.clusters = chain(rootCluster_, kMaxDirBytes / clusterSize_);
    visited.insert(rootCluster_);
    q.push_back(root);
    while (!q.empty()) {
        if (cancel && cancel->load()) return;
        DirJob job = std::move(q.front());
        q.pop_front();
        std::vector<uint8_t> buf = readClusters(job.clusters, job.bytes ? std::min<uint64_t>(job.bytes, kMaxDirBytes) : kMaxDirBytes);
        for (size_t i = 0; i + 32 <= buf.size(); i += 32) {
            const uint8_t* e = buf.data() + i;
            uint8_t t = e[0];
            if (t == 0x00) break;
            if (t != 0x85 && t != 0x05) continue;
            int sc = e[1];
            if (sc < 2 || sc > 18 || i + size_t(sc + 1) * 32 > buf.size()) continue;
            bool del = t == 0x05 || job.deleted;
            const uint8_t* s = e + 32;
            if ((s[0] & 0x7F) != 0x40) continue;  // stream extension must follow
            // All secondaries must agree with the primary's in-use state, or the slots were reused.
            bool consistent = true;
            for (int k = 1; k <= sc; k++) {
                uint8_t st = e[k * 32];
                if (((st & 0x80) != 0) != (t == 0x85)) consistent = false;
                if (k >= 2 && (st & 0x7F) != 0x41 && (st & 0x7F) != 0x42 && (st & 0x7F) != 0x60) consistent = false;
            }
            if (!consistent) continue;
            // Entry-set checksum, computed with the in-use bits as they were when the set was written.
            uint16_t sum = 0;
            for (int k = 0; k < (sc + 1) * 32; k++) {
                if (k == 2 || k == 3) continue;
                uint8_t byte = e[k];
                if (k % 32 == 0) byte |= 0x80;
                sum = uint16_t(((sum & 1) ? 0x8000 : 0) + (sum >> 1) + byte);
            }
            FileEntry fe;
            fe.entryChecksumOk = sum == rd_le16(e + 2);
            fe.deleted = del;
            fe.directory = rd_le16(e + 4) & 0x10;
            fe.path = job.path;
            uint32_t ts = rd_le32(e + 12);
            fe.modifiedEpoch = dosToEpoch(ts >> 16, ts & 0xFFFF);
            uint8_t flags = s[1];
            int nameLen = s[3];
            fe.firstCluster = rd_le32(s + 20);
            fe.size = rd_le64(s + 24);
            std::vector<uint16_t> name;
            for (int k = 2; k <= sc && int(name.size()) < nameLen; k++) {
                const uint8_t* ne = e + k * 32;
                if ((ne[0] & 0x7F) != 0x41) continue;
                for (int c = 0; c < 15 && int(name.size()) < nameLen; c++) name.push_back(uint16_t(rd_le16(ne + 2 + c * 2)));
            }
            fe.name = utf16ToUtf8(name);
            if (fe.name.empty()) fe.name = "_unnamed";
            i += size_t(sc) * 32;

            bool noFatChain = flags & 0x02;
            uint64_t n = (fe.size + clusterSize_ - 1) / clusterSize_;
            std::vector<uint32_t> cl;
            if (fe.size > 0 && validCluster(fe.firstCluster)) {
                if (noFatChain) {
                    if (uint64_t(fe.firstCluster) + n <= uint64_t(clusterCount_) + 2)
                        for (uint64_t k = 0; k < n; k++) cl.push_back(fe.firstCluster + uint32_t(k));
                    fe.locationExact = true;
                } else {
                    cl = chain(fe.firstCluster, n);
                    bool chainOk = cl.size() == n;
                    if (del && chainOk) for (uint32_t c : cl) if (!isFree(c)) { chainOk = false; break; }
                    if (chainOk) {
                        fe.locationExact = !del;
                        if (del) fe.note = "FAT chain still present after deletion";
                    } else if (del) {
                        cl.clear();
                        if (uint64_t(fe.firstCluster) + n <= uint64_t(clusterCount_) + 2)
                            for (uint64_t k = 0; k < n; k++) cl.push_back(fe.firstCluster + uint32_t(k));
                        fe.note = "fragmented file: FAT chain lost, contiguous allocation assumed";
                    } else if (cl.size() < n) {
                        fe.note = "FAT chain shorter than file size";
                    }
                }
            }
            if (del) for (uint32_t c : cl) if (!isFree(c)) { fe.overlapsAllocated = true; break; }
            if (!fe.directory) fe.extents = extentsFor(cl, fe.size);
            if (!cb(fe)) return;
            if (fe.directory && !cl.empty() && job.depth < kMaxDepth && visited.insert(cl[0]).second) {
                DirJob d;
                d.clusters = cl;
                d.bytes = fe.size;
                d.path = job.path + "/" + fe.name;
                d.deleted = del;
                d.depth = job.depth + 1;
                q.push_back(d);
            }
        }
    }
}

}  // namespace phoenix
