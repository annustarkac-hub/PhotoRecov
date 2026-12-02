# Technical feasibility report

What a photo/video recovery app can and cannot do on Android in 2026, and the design that follows.

## 1. Internal storage: block-level recovery is not feasible

* **File-based encryption (FBE)** is mandatory for devices launched with Android 10+. Each file's
  contents are encrypted with a per-file key derived from the user's credential-encrypted key.
  When a file is deleted, its key material is discarded with its inode; the freed blocks hold
  ciphertext that cannot be decrypted by anyone, including root.
* **TRIM / discard**: f2fs and ext4 on Android issue discard for freed blocks; the flash
  translation layer unmaps them and reads typically return zeros.
* **Raw block devices** (`/dev/block/...`) are readable only by root/system.

Consequence: no app can carve deleted photos out of internal storage on a modern phone. Phoenix
says so on the dashboard and never offers "deep scan internal storage" as block recovery. Its Deep
Scan is a deep *file-level* scan (everything below).

## 2. What does survive deletion on internal storage

| Source | Availability | Phoenix module |
|---|---|---|
| MediaStore trash (`IS_TRASHED`, `QUERY_ARG_MATCH_TRASHED`) | Android 11+, ~30 days | `TrashScanner`; restore in place via `MediaStore.createTrashRequest` |
| `.trashed-<expiry>-<name>` files behind it | Android 11+ | `StorageScanner` (deduplicated against the query) |
| Vendor gallery recycle bins (Samsung `Android/.Trash`, Huawei `.Gallery2/recycle`, Xiaomi `.trashBin`/`.globalTrash`, …) | When stored in shared storage; needs All-files access | `StorageScanner` + `PathClassifier` |
| `Android/data/<pkg>` bins | **Not accessible** to apps on Android 11+ (only via adb/root) | documented, not attempted |
| Thumbnails (`.thumbnails/<id>.jpg`, legacy `.thumbdata*` blobs) | Older devices / some galleries; modern MediaProvider thumbnails are private | orphan detection against MediaStore ids; blob carving |
| Hidden / `.nomedia` folders, app caches, extension-less media | Shared storage with All-files access | `StorageScanner` (labelled EXISTING, never DELETED) |
| Backups (local folders, ZIP archives, cloud providers via SAF) | User-selected | `BackupScanner` |

## 3. SD cards: block-level recovery IS feasible

SD cards use FAT32 (≤32 GB) or exFAT (SDXC) without per-file encryption (unless adopted as internal
storage, which is then encrypted and out of scope). FAT does not TRIM by default on most phones.
Deleted directory entries and data clusters survive until reused.

Raw access paths, all read-only:

1. **Card image** (made on a PC, or by Phoenix) opened through SAF → `pread` on a descriptor.
2. **USB OTG card reader**: Android USB host API + libaums SCSI driver → image → analysis. No root.
3. **Root**: `su -c dd if=/dev/block/mmcblk1` streamed into an image on *internal* storage.

A mounted SD card's block device is not readable by apps without root (`vold` owns it); Phoenix
does not try to bypass this.

## 4. Recovery techniques implemented (native engine, C++17)

* FAT12/16/32/exFAT parsing: live and **deleted** entries, LFN reconstruction (first 8.3 character
  recovered from the LFN checksum when possible), exFAT entry-set checksum verification, deleted
  directories descended, FAT32 high-word reconstruction.
* exFAT `NoFatChain` deleted files: exact location (contiguous by definition).
* Contiguous assumption for zeroed FAT chains, then **free-cluster skipping** (file written around
  live files), then **validation-guided multi-fragment reassembly** (file written around since-deleted
  files).
* Signature carving of free clusters only (cluster-aligned), multithreaded, pausable, resumable.
* Format validators that determine exact length from structure and run content checks:
  JPEG (full baseline Huffman decode of every MCU, restart-marker sequencing, MPF, motion photos),
  PNG (CRC of every chunk), GIF, WebP, AVI, MKV/WebM, MP4/MOV/3GP (every sample inside `mdat`,
  NAL-length chain of every H.264/H.265 sample), HEIC/AVIF (`iloc` bounds).

## 5. Feasibility verdicts

| Requirement | Verdict |
|---|---|
| System trash, recycle bins, hidden media, backups | Implemented |
| SD card FAT32/exFAT recovery, carving, fragments | Implemented and benchmarked |
| Root raw acquisition | Implemented (read-only); not exercised on a rooted device here |
| USB OTG raw acquisition | Implemented (experimental); not exercised on hardware here |
| Internal-storage carving | Not feasible (FBE + TRIM) — stated in-app |
| `Android/data` of other apps | Not feasible without root/adb on Android 11+ |
| NTFS / ext4 / F2FS file-system undelete | Detected; carving only (no entry-level undelete) |
| SQLite (gallery DB) record recovery | Not implemented (no media content in those DBs beyond paths/thumbnail refs) |
