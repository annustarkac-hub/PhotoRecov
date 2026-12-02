# Benchmark

All numbers below were measured in this repository's build environment (4 vCPU Linux host) with the
same native engine the APK contains, and the confidence labels were assigned by the app's own
`ConfidencePolicy` (`:benchmark` runs it on the host). Raw per-run JSON is in
[`benchmark/results/`](../benchmark/results).

## Dataset

`benchmark/make_dataset.py` (seed 1) builds three 512 MiB SD-card images through the **real**
file-system drivers, RELIC-style:

| Image | File system | Scenario |
|---|---|---|
| fat32-camera | MBR + FAT32, 16 KiB clusters (mtools) | 10 aging rounds: fill 30→85 %, delete each file with p = 1/4; final 15 % deleted |
| exfat-camera | exFAT, 32 KiB clusters (exfat-fuse over a loop device) | same |
| fat32-fragmented | FAT32 | free space first cut into holes by random filler (not in the truth) |

Media are produced by real encoders with unique content per file: JPEG (baseline with EXIF
thumbnail, and progressive), HEIC (libheif), PNG, WebP, GIF, H.264/H.265 MP4, MOV, 3GP, MKV, WebM,
AVI, plus 256×192 thumbnails in `DCIM/.thumbnails`. Ground truth (`*.truth.tsv`) records SHA-256,
size, kind and path of every file *before* it is deleted. Image hashes: `benchmark/results/dataset-SHA256SUMS`.

**Intact (contig.)** = deleted files whose exact bytes still lie contiguously at a cluster boundary of
the final image (found by scanning the image). Most deleted files were overwritten by later rounds —
no tool can return them. Fragmented-but-intact files are *not* counted in this ceiling, so tools can
exceed it ("Exact" > "Intact").

## Results

| Run | Deleted | Intact (contig.) | Outputs | Exact | Junk | Live files returned | Recall (intact) | Recall (all deleted) | Video playback (exact) | Time |
|---|---|---|---|---|---|---|---|---|---|---|
| **Phoenix** exfat-camera | 733 | 86 | 160 | **105** | 55 | **0** | 1.000 | 0.143 | 12/12 | 39 s |
| **Phoenix** fat32-camera | 760 | 177 | 232 | **192** | 40 | **0** | 0.994 | 0.253 | 35/35 | 30 s |
| **Phoenix** fat32-fragmented | 432 | 93 | 155 | **118** | 37 | **0** | 0.989 | 0.273 | 14/14 | 9 s |
| PhotoRec 7.1 exfat-camera | 733 | 86 | 115 | 112 | 3 | 0 | 1.000 | 0.153 | 13/13 | 4 s |
| PhotoRec 7.1 fat32-camera | 760 | 177 | 433 | 210 | 8 | **215** | 1.000 | 0.276 | 38/38 | 14 s |
| PhotoRec 7.1 fat32-fragmented | 432 | 93 | 229 | 107 | 11 | **111** | 1.000 | 0.248 | 13/13 | 7 s |

PhotoRec ran with `partition_none,fileopt,everything,enable,freespace,search`.

### Label quality (Phoenix only — PhotoRec has no labels)

| Image | Labelled "Verified original" | of which byte-exact | Wrong files labelled Verified | Thumbnails recovered | Thumbnails labelled as original | Originals labelled thumbnail |
|---|---|---|---|---|---|---|
| exfat-camera | 89 | 89 (**100 %**) | 0 | 13 | **0** | 0 |
| fat32-camera | 143 | 143 (**100 %**) | 0 | 18 | **0** | 0 |
| fat32-fragmented | 81 | 81 (**100 %**) | 0 | 12 | **0** | 0 |

## Honest reading

* **Where Phoenix is better:** it never returns existing (live) files as "recovered deleted files"
  (PhotoRec returned 215 and 111 files that still exist on those FAT32 volumes; the cause was not
  investigated); it names files recovered from directory entries; every result carries a measured
  confidence label, and on all three images **every "Verified original" was byte-exact**; no
  thumbnail was ever labelled an original. On the fragmented image it recovered more exact deleted
  files than PhotoRec (118 vs 107).
* **Where PhotoRec is better:** raw output precision (it discards damaged candidates; Phoenix keeps
  them and labels them `Valid but incomplete` / `Invalid`), slightly more exact files on the camera
  images (112 vs 105, 210 vs 192 — PhotoRec has more format-specific fragment heuristics), and speed
  (Phoenix's reassembly costs time).
* **"Junk"** for Phoenix is mostly deleted directory entries whose clusters were later overwritten.
  They are reported, not hidden, and labelled: `Precision (excluding results labelled Invalid)` is
  0.70 / 0.84 / 0.84. Of the remaining junk, many are honest partial recoveries (`Valid but
  incomplete`: 33 / 22 / 11), which byte-exact scoring counts as junk.
* Missed intact files: 1 JPEG on fat32-camera, 1 MP4 on fat32-fragmented.
* Video playback: every byte-exact recovered video decodes end-to-end with `ffmpeg -xerror`.
  Damaged videos mostly do not (0/6, 0/9, 1/4) and are labelled accordingly.

## Engineering history (each step measured on this benchmark)

| Change | exFAT exact | FAT32 exact | Fragmented exact | Verified precision |
|---|---|---|---|---|
| Contiguous FS entries + free-space carving | 86 | 176 | 92 | 1.0 / 1.0 / 0.966 |
| + name/content mismatch rule, media length in reports | 86 | 176 | 92 | 1.0 / 1.0 / 1.0 |
| + skip allocated clusters (written around live files) | 98 | 185 | 116 | 1.0 / 1.0 / 1.0 |
| + validation-guided multi-fragment reassembly | 104 | 192 | 118 | **0.978 / 0.966** / 1.0 ✗ |
| + "entropy data after last MCU" = corruption, size sanity | **105** | **192** | **118** | **1.0 / 1.0 / 1.0** |

The regression in row 4 (a wrong reassembly passing the JPEG check) was caught by this benchmark
and fixed before release — which is why the benchmark exists.

## Reproduce

```bash
sudo apt-get install mtools dosfstools exfatprogs exfat-fuse ffmpeg libjpeg-turbo-progs testdisk
pip install pillow pillow-heif numpy piexif
benchmark/run.sh            # builds, generates (needs root for the exFAT loop mount), recovers, scores
```

## Not measured here (needs hardware)

Different Android versions/manufacturers, real SD cards, rooted vs non-rooted devices, USB OTG
readers. See [TEST_RESULTS.md](TEST_RESULTS.md) for what was executed on an emulator.
