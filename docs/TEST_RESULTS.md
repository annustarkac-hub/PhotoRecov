# Test results

Executed in this repository's build environment (Linux x86_64, 4 vCPU, no KVM). Nothing below is
copied from elsewhere; commands are listed so every number can be reproduced.

## Native engine (host build, AddressSanitizer + UndefinedBehaviorSanitizer)

`ctest --test-dir build/native-asan` → **2/2 suites passed**.

**validators** (`engine/src/test/native/tests.cpp`) — 3 404 checks, 0 failures:

* 19 real-encoder fixtures (baseline 4:2:0 / 4:4:4 / grayscale / restart-interval / progressive JPEG,
  motion photo, PNG, animated GIF, lossy & lossless WebP, HEIC, AVIF, H.264 & H.265 MP4, MOV, 3GP,
  MKV, WebM, AVI): each validated `COMPLETE`, exact length, correct format and dimensions, deep check
  as expected, all units verified.
* Every fixture truncated to 50 / 90 / 99 % → never `COMPLETE` (motion photo: still image complete,
  clip excluded and reported).
* 4 KiB of random bytes written into the middle of JPEG / PNG / MP4 / MOV → detected; partial JPEGs
  report measured MCU counts.
* Every fixture embedded between random data and before zero padding → exact length recovered.
* Carver on a blob with all 19 fixtures at 512-byte alignment, 1 and 3 threads → 19/19 found at the
  exact offset and length, 0 false `COMPLETE` results, checkpoint reaches the end.
* Fuzzing: 3 150 mutated inputs + 300 signature-prefixed random buffers → no crash, no sanitizer
  report, no length beyond the input, random data never `COMPLETE`.

**filesystems** (`engine/src/test/native/fs_test.sh`) — real images written with mtools / exfat-fuse,
deleted files recovered byte-exact (SHA-256):

| Case | Result |
|---|---|
| FAT16: 3 deleted files (JPEG, restart JPEG, MP4), long names | 3/3 exact, names restored |
| FAT32: same | 3/3 exact |
| FAT32: file fragmented around a live file | exact, "allocated clusters skipped" |
| FAT32: file fragmented around a since-deleted file (free gap) | exact, "reassembled" |
| exFAT: deleted JPEG, MOV, HEIC | 3/3 exact |
| Live file never reported as deleted | holds in every case |

## JVM unit tests

`./gradlew :core:test :app:testDebugUnitTest` → **25 tests, 0 failures**

| Suite | Tests |
|---|---|
| core `ConfidencePolicyTest` | 13 (thumbnail never original, partial counts, size/name mismatch, reused space, video index…) |
| core `ParsingAndClassifierTest` | 8 (JSON boundary, trashed names, path classification, hidden ≠ deleted, duplicates, metrics) |
| app `ReportAndLocationTest` | 4 (item assessment, location de-duplication, report validity, escaping) |

## Lint

`./gradlew :app:lintRelease` → 0 errors (one `NewApi` error found and fixed).

## Benchmark

See [BENCHMARK.md](BENCHMARK.md): 3 aged SD-card images, Phoenix vs PhotoRec 7.1, every "Verified
original" byte-exact, 0 thumbnails labelled original, 0 live files returned.

## APK checks

| Check | Result |
|---|---|
| `assembleDebug` | `app-debug.apk` 32 MB (unstripped native libs) |
| `assembleRelease` | `app-release.apk` 3.2 MB, R8-minified, native symbols stripped |
| `apksigner verify` | Verified (APK Signature Scheme v2), development release key |
| Native libraries | arm64-v8a, armeabi-v7a, x86_64; LOAD segments 16 KiB aligned |
| Permissions | no INTERNET; `ACCESS_NETWORK_STATE` removed |
| minSdk / targetSdk | 26 / 36 |

## On-device (Android 14 emulator, x86_64, software CPU emulation — no physical device available)

**Instrumentation tests: 6/6 passed** (`am instrument`):

| Suite | Test | Result |
|---|---|---|
| engine | `validatesEveryFixture` — native engine via JNI on 9 real-encoder fixtures | pass |
| engine | `carvesFilesOutOfABlob` — multithreaded carve, exact offsets/lengths | pass |
| app | `daoIgnoresDuplicateLocations` — same bytes found twice → one row, named result wins | pass |
| app | `extentStreamReadsPiecesInOrder` — fragmented result read back in order | pass |
| app | `imageScanFindsDeletedJpeg` — FAT12 image with a deleted photo: found, `Verified original`, bytes identical to the original | pass |
| app | `UiSmokeTest.dashboardAndModes` — dashboard, Quick Scan, SD Card, Limits screens | pass (first run failed on a wrong assertion text in the test; fixed) |

**Manual end-to-end run of the release build through the UI** (screenshots in `docs/screenshots/`):

1. A JPEG was put into the **system trash** (MediaStore `is_trashed=1`; file became `.trashed-…-IMG_TRASH_TEST.jpg`).
2. Quick Scan from the dashboard → *Completed*: **1 result, System trash (MediaStore), Verified original** —
   the `.trashed-` file was not double-counted.
3. Gallery showed the thumbnail; preview showed the image and "All 1200 compressed blocks (MCUs) decode
   correctly…".
4. Restore → `Pictures/PhoenixRecovery/IMG_TRASH_TEST.jpg`; **SHA-256 identical to the original**
   (`568c59a1…84de9`). The trashed source was left untouched.
5. No `FATAL EXCEPTION` in logcat across all runs. (The emulator's own System UI showed "not responding"
   dialogs because of software emulation; unrelated to the app.)

## Delivered APK

`dist/PhoenixRecovery.apk` (release, 3 154 124 bytes) — SHA-256
`bc9a5050f28c85f9c8a83de46626c9e35dead100167b46939ff2aa505b1a7001`; apksigner verified (v2,
development release key `CN=Phoenix Recovery (development release key)`), zipalign 16 KB OK, installed
and launched on the emulator.

## Not executed (hardware unavailable)

Physical phones of different manufacturers/Android versions, real SD cards, rooted devices, USB OTG
card readers. These paths are implemented and covered by host/emulator tests of the same engine, but
have not been run on real hardware.
