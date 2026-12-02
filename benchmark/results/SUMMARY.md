| Run | Deleted | Intact (contig.) | Outputs | Exact | Junk | Live returned | Precision | Recall (intact) | Recall (all deleted) | F1 | Original rate | Video play OK | Seconds |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| phoenix/exfat-camera | 733 | 86 | 160 | 105 | 55 | 0 | 0.6562 | 1.0 | 0.1432 | 0.7925 | 1.0 | 12/12 | 39.09 |
| phoenix/fat32-camera | 760 | 177 | 232 | 192 | 40 | 0 | 0.8276 | 0.9944 | 0.2526 | 0.9033 | 0.9937 | 35/35 | 29.9 |
| phoenix/fat32-fragmented | 432 | 93 | 155 | 118 | 37 | 0 | 0.7613 | 0.9892 | 0.2731 | 0.8604 | 0.9877 | 14/14 | 8.72 |
| photorec/exfat-camera | 733 | 86 | 115 | 112 | 3 | 0 | 0.9739 | 1.0 | 0.1528 | 0.9868 | 1.0 | 13/13 | 3.57 |
| photorec/fat32-camera | 760 | 177 | 433 | 210 | 8 | 215 | 0.9633 | 1.0 | 0.2763 | 0.9813 | 1.0 | 38/38 | 14.01 |
| photorec/fat32-fragmented | 432 | 93 | 229 | 107 | 11 | 111 | 0.9068 | 1.0 | 0.2477 | 0.9511 | 1.0 | 13/13 | 6.59 |

| Run | Labelled Verified | Verified precision | Junk labelled Verified | Thumbnails out | Thumb labelled original | Thumb FP rate | Original labelled thumb | Precision (excl. INVALID) | Categories |
|---|---|---|---|---|---|---|---|---|---|
| phoenix/exfat-camera | 89 | 1.0 | 0 | 13 | 0 | 0.0 | 0 | 0.7047 | {'VERIFIED_ORIGINAL': 89, 'VALID_INCOMPLETE': 33, 'UNVERIFIED_CANDIDATE': 14, 'INVALID_CORRUPTED': 11, 'THUMBNAIL_CACHE': 13} |
| phoenix/fat32-camera | 143 | 1.0 | 0 | 18 | 0 | 0.0 | 0 | 0.8384 | {'VALID_INCOMPLETE': 22, 'UNVERIFIED_CANDIDATE': 46, 'VERIFIED_ORIGINAL': 143, 'INVALID_CORRUPTED': 3, 'THUMBNAIL_CACHE': 18} |
| phoenix/fat32-fragmented | 81 | 1.0 | 0 | 12 | 0 | 0.0 | 0 | 0.8369 | {'UNVERIFIED_CANDIDATE': 37, 'VALID_INCOMPLETE': 11, 'VERIFIED_ORIGINAL': 81, 'INVALID_CORRUPTED': 14, 'THUMBNAIL_CACHE': 12} |

- phoenix/exfat-camera per-format exact/intact: 3gp 3/3, gif 3/3, heic 4/4, jpg 57/57, mp4 6/6, png 7/7, webm 1/1, webp 5/5
- phoenix/fat32-camera per-format exact/intact: 3gp 2/2, avi 3/3, gif 2/2, heic 4/4, jpg 112/113, mkv 1/1, mov 4/4, mp4 19/19, png 18/18, webm 3/3, webp 8/8
- phoenix/fat32-fragmented per-format exact/intact: 3gp 1/1, gif 7/7, heic 4/4, jpg 61/61, mkv 1/1, mp4 6/7, png 5/5, webm 1/1, webp 6/6
- photorec/exfat-camera per-format exact/intact: 3gp 3/3, gif 3/3, heic 4/4, jpg 57/57, mp4 6/6, png 7/7, webm 1/1, webp 5/5
- photorec/fat32-camera per-format exact/intact: 3gp 2/2, avi 3/3, gif 2/2, heic 4/4, jpg 113/113, mkv 1/1, mov 4/4, mp4 19/19, png 18/18, webm 3/3, webp 8/8
- photorec/fat32-fragmented per-format exact/intact: 3gp 1/1, gif 7/7, heic 4/4, jpg 61/61, mkv 1/1, mp4 7/7, png 5/5, webm 1/1, webp 6/6
