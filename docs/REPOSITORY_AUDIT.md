# Repository audit

Each repository named in the brief was cloned, read and (where possible) run before deciding how to
use it. Audit date: November 2026. "Run" means executed in this project's build environment, not
taken from a README.

| Repository | License | Maintained | What it actually does | Decision |
|---|---|---|---|---|
| [cgsecurity/testdisk](https://github.com/cgsecurity/testdisk) (TestDisk / PhotoRec) | **GPL-2.0-or-later** | Yes (commits Nov 2026) | 353 `file_*.c` signature modules, FAT/exFAT/NTFS/ext undelete, fragmentation handling for some formats. Has an `Android.mk`/`jni` build for a CLI binary. | **Not linked.** Linking GPL code into the APK would make the whole app GPL. Used (a) as the external baseline in the benchmark (Ubuntu `testdisk` 7.1 package, `photorec /cmd`), and (b) as a reference for *which* behaviours matter (free-space-only carving, skipping allocated clusters). No source was copied. |
| [eslamfaisal/android-file-recovery](https://github.com/eslamfaisal/android-file-recovery) | MIT | Yes (Sep 2026) | Non-root Kotlin/Compose app: MediaStore `.trashed-` files, recycle-bin folders by name, thumbnails, hidden/cache media, segment-aware JPEG carving of `.thumbdata`. ~2.7 k lines, 7 unit-test files. Honest scope statement. | **Ideas reused, code not copied.** Confirmed which vendor bin folders exist and the `.trashed-<expiry>-<name>` convention (also documented by MediaProvider). Phoenix's `PathClassifier`, `TrashedName` and storage walker are independent implementations with their own tests. It has no block-level recovery, no FAT/exFAT parsing and no content verification — Phoenix adds those. |
| [MithranHarsha/Android-Forensic-Analysis-Toolkit](https://github.com/MithranHarsha/Android-Forensic-Analysis-Toolkit) | MIT | Yes (Nov 2026) | Python (~22 k lines) desktop/server toolkit: acquisitions, ext4/f2fs parsers, **SQLite** deleted-record recovery, carving of text artefacts, confidence scoring, signed reports. | **Methodology adopted, code not used** (Python, desktop, targets SMS/call-log SQLite, not media). Adopted principles: read-only acquisition with SHA-256 chain of custody, deterministic explainable confidence (no ML score), a carved candidate is never "confirmed", explicit "not performed" instead of silence. |
| [jlerouge/relic-dataset](https://github.com/jlerouge/relic-dataset) | CC0-1.0 | Yes (Nov 2026) | Five aged 2 GB disk images (NTFS/exFAT/FAT32) with full ground truth and a scorer; published PhotoRec 7.2 / Open Recovr scores. | **Method adopted.** The image files are release assets that this build environment could not download (proxy 403). Phoenix therefore ships `benchmark/make_dataset.py`, which builds images the same way (real FS drivers, 12→10 aging rounds, 25 % deletion per round, final 15 % deletion, ground truth recorded before each deletion) and a compatible scorer. RELIC's exFAT/FAT32 images can be scored with `benchmark/score.py` when available. |

## Additional components evaluated

| Component | License | Use |
|---|---|---|
| [magnusja/libaums](https://github.com/magnusja/libaums) 0.10.0 | Apache-2.0 | **Integrated** for raw, read-only USB-OTG card-reader access without root (SCSI READ(10) via `BlockDeviceDriverFactory`). API verified by disassembling the published AAR (parameter order, block-addressed `read`). Experimental: not validated on hardware here. |
| AndroidX (Compose, Room, WorkManager, Navigation, DocumentFile), Kotlin coroutines | Apache-2.0 | Integrated. |
| Coil 2.7 (+ coil-video) | Apache-2.0 | Integrated (image + video-frame previews). |
| Microsoft FAT32 spec 1.03, exFAT spec (2019, public) | Specifications | Phoenix's FAT12/16/32/exFAT parser is written from these. |
| ITU T.81 (JPEG), PNG spec, ISO/IEC 14496-12 (ISOBMFF), HEIF (ISO/IEC 23008-12), Matroska/EBML, RIFF (WebP/AVI), GIF89a | Specifications | Validators written from these. |
| Garfinkel 2007 (bifragment gap carving, fast object validation); Pal & Memon 2006/2008 (sequential hypothesis testing) | Papers | Basis of `reassemble.cpp`. |

## Security notes on dependencies

* No dependency requires network access; the app declares **no INTERNET permission**, and the
  WorkManager-merged `ACCESS_NETWORK_STATE` permission is removed in the manifest.
* All native parsing is Phoenix's own code, fuzzed (3 150 mutated inputs per run, ASan + UBSan).
* No GPL code is linked; the APK is Apache-2.0-compatible throughout.
