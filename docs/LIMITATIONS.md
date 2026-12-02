# Limitations and unfinished work

Phoenix never claims 100 % recovery and never estimates a recovery percentage. These are the known
limits, by cause.

## Imposed by Android / hardware (cannot be fixed by an app)

* **Internal storage deleted blocks are unrecoverable** on Android 10+ devices: file-based
  encryption + TRIM. Root does not change this.
* **`Android/data` and `Android/obb` of other apps** are inaccessible on Android 11+ without adb/root,
  so vendor bins stored there (e.g. some ColorOS galleries) cannot be scanned.
* **MediaProvider's own thumbnail cache** on modern Android is private; only legacy/public thumbnail
  stores are readable.
* **A mounted SD card's block device** cannot be read without root. Use a card image, a USB OTG
  reader, or root.
* **All-files access** (`MANAGE_EXTERNAL_STORAGE`) is needed for bins/hidden/caches. Google Play
  restricts this permission to qualifying app categories; a Play listing must justify it (file
  recovery is a recognised use case, but approval is Google's decision).

## Engine limits

* File-system undelete only for FAT12/16/32 and exFAT. NTFS/ext4/F2FS volumes are detected and
  carved (raw, labelled "allocation unknown"), without directory-entry recovery.
* Fragment reassembly needs a content check with a failure position: JPEG (baseline), PNG, MP4/MOV/3GP
  with H.264/H.265. **HEIC, WebP, GIF, MKV/WebM, AVI and progressive JPEG** fragmented files are not
  reassembled; contiguous ones are recovered normally.
* **Progressive JPEG, HEIC, WebP, GIF, MKV, AVI** get structural checks only; carved ones are labelled
  `Unverified candidate`, not `Verified original`, unless their location is exact.
* HEIC deep check is deliberately not claimed: an image item is a few huge NAL units, so a NAL-chain
  check cannot detect damage inside them.
* MP4 without its `moov` index (interrupted recording, or index overwritten) is reported as an
  unverified candidate; no automatic index repair (that needs a reference file from the same camera).
* MP4 `moov` placed after `mdat` in a fragmented file usually cannot be reassembled (the index itself
  is in a later fragment).
* JPEG 12-bit and arithmetic-coded JPEG: structure only.
* Reassembly search is bounded (gap ≤ 64 clusters, ≤ 6 fragments, ≤ 600 decodes per file for deleted
  entries; ≤ 48/200 when carving) to keep scans tractable.
* FAT timestamps have no time zone; reported as stored.
* FAT32 maximum supported cluster count: 64 Mi (cards up to 2 TiB at 32 KiB clusters).

## App limits / not yet validated

* **No physical device was available.** The app was exercised on an Android emulator only (see
  TEST_RESULTS.md). Vendor recycle-bin paths come from public documentation and the audited MIT
  project, not from devices tested here.
* **USB OTG acquisition is experimental** — written against libaums' public API and the USB mass-
  storage spec, never run against a real card reader in this project.
* **Root acquisition** was not exercised on a rooted device.
* Acquisition needs free internal space equal to the card size (no streaming analysis of a live
  block device).
* Previews: carved videos above 512 MB and images above 96 MB are not previewed (restore to view).
* The release APK is signed with a **development key generated in the build container** — see
  BUILD_AND_RELEASE.md. It is not a production signing key.
* SQLite (gallery database) record recovery, cloud-provider-specific APIs (Google Photos trash etc.)
  and network backups are not implemented (by design: no network permission).
