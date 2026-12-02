# Phoenix Recovery

An Android photo & video recovery app that recovers what is technically recoverable, **verifies every
result**, and tells you exactly what each result is — never claiming more than the data supports.

* Kotlin + Jetpack Compose app, Room, WorkManager (pause / resume / crash-resumable scans)
* Native C++17 recovery engine (NDK/JNI), the same code benchmarked on the host
* Offline: **no INTERNET permission**; scans are read-only; restores copy, with SHA-256 read-back

## What it recovers

| Engine | Module | Where |
|---|---|---|
| System deletion recovery | MediaStore trash (Android 11+), `.trashed-` files, vendor recycle bins, LOST.DIR; untrash in place | `scan/TrashScanner.kt`, `scan/StorageScanner.kt` |
| Hidden media discovery | Hidden & `.nomedia` folders, caches, extension-less files (magic bytes), orphan thumbnails, `.thumbdata` blobs, duplicates | `scan/StorageScanner.kt`, `scan/DuplicateMarker.kt` |
| File carving | JPEG, PNG, GIF, WebP, HEIC, AVIF, MP4, MOV, 3GP, MKV, WebM, AVI — exact length from structure | `engine/.../carver.cpp`, validators |
| SD card forensics | MBR/GPT, FAT12/16/32, exFAT; deleted entries with names; free-space-only carving; fragment reconstruction | `volume.cpp`, `recover.cpp`, `reassemble.cpp` |
| Root-enabled recovery | Read-only `dd` acquisition of a block device into a hashed image | `device/RootAccess.kt`, `scan/Acquisition.kt` |
| USB OTG acquisition (no root, experimental) | libaums SCSI reads into a hashed image | `device/UsbImager.kt` |
| Backup intelligence | Folders, ZIP archives, SAF cloud providers | `scan/BackupScanner.kt` |
| Media reconstruction | JPEG Huffman decode of every MCU, PNG CRCs, MP4 sample tables + NAL chains, truncation/partial detection, free-cluster skipping, validation-guided multi-fragment reassembly | `jpeg.cpp`, `containers.cpp`, `isobmff.cpp`, `reassemble.cpp` |
| Recovery intelligence | Original vs thumbnail, integrity, 5 confidence categories with justifying sentences, deleted vs existing, provenance | `core/.../ConfidencePolicy.kt` |

Every result shows: source, original/thumbnail classification, integrity, size, format, resolution,
confidence category and the validation result. Categories: **Verified original · Valid but
incomplete · Thumbnail/cache · Unverified candidate · Invalid/corrupted**. Existing hidden files are
never counted as deleted.

## What it cannot do

Recover deleted photos from the *internal* storage of modern phones by carving — it is encrypted per
file and trimmed; root does not help. Phoenix says this in the app. Full list:
[docs/LIMITATIONS.md](docs/LIMITATIONS.md).

## Measured results

Aged 512 MiB SD-card images built through real FAT32/exFAT drivers ([docs/BENCHMARK.md](docs/BENCHMARK.md)):

| Image | Intact deleted files | Phoenix exact | PhotoRec 7.1 exact | Phoenix "Verified original" that are byte-exact | Thumbnails labelled original | Live files returned as deleted (Phoenix / PhotoRec) |
|---|---|---|---|---|---|---|
| exfat-camera | 86 | 105 | 112 | 89/89 | 0 | 0 / 0 |
| fat32-camera | 177 | 192 | 210 | 143/143 | 0 | 0 / 215 |
| fat32-fragmented | 93 | **118** | 107 | 81/81 | 0 | 0 / 111 |

## Project layout

```
core/       pure Kotlin: models, ConfidencePolicy, path classifier, JSON, metrics (JVM-tested)
engine/     NDK library: C++ engine (src/main/cpp/phoenix), JNI bridge, Kotlin wrapper
            src/main/cpp/host: host CLI + tests; src/test: fixtures (real encoders), native tests
app/        Android app: scanners, WorkManager worker, Room, restore, reports, Compose UI
benchmark/  dataset generator, scorer, :benchmark JVM tool, results/
docs/       audit, feasibility, benchmark, limitations, build & release, test results
```

## Build

See [docs/BUILD_AND_RELEASE.md](docs/BUILD_AND_RELEASE.md). `./gradlew :app:assembleDebug`.

## Documents

* [Repository audit](docs/REPOSITORY_AUDIT.md) — TestDisk, android-file-recovery, Android-Forensic-Analysis-Toolkit, RELIC
* [Technical feasibility report](docs/FEASIBILITY.md)
* [Benchmark](docs/BENCHMARK.md)
* [Test results](docs/TEST_RESULTS.md)
* [Limitations](docs/LIMITATIONS.md)

## License

Phoenix code: Apache-2.0. Third-party: AndroidX, Compose, Room, WorkManager, Coil, libaums
(Apache-2.0). No GPL code is linked (TestDisk/PhotoRec was used only as an external benchmark).
