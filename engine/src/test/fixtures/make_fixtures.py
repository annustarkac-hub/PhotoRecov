#!/usr/bin/env python3
"""Regenerates the small native-test fixtures in this directory (committed; ~1 MB total).

    python3 engine/src/test/fixtures/make_fixtures.py
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "..", "..", "benchmark"))
import mediagen as g  # noqa: E402

FIXTURES = {
    "baseline_420.jpg": lambda: g.jpeg(640, 480, 1, exif_thumb=True),
    "baseline_444.jpg": lambda: g.jpeg(333, 251, 2, subsampling=0),
    "gray.jpg": lambda: g.jpeg(301, 199, 3, gray=True),
    "restart.jpg": lambda: g.jpeg_restart(400, 300, 4, interval=7),
    "progressive.jpg": lambda: g.jpeg(500, 375, 5, progressive=True),
    "image.png": lambda: g.png(320, 200, 6),
    "anim.gif": lambda: g.gif(120, 90, 7),
    "lossy.webp": lambda: g.webp(320, 240, 8),
    "lossless.webp": lambda: g.webp(160, 120, 9, lossless=True),
    "image.heic": lambda: g.heic(512, 384, 10),
    "image.avif": lambda: g.avif(256, 192, 11),
    "video.mp4": lambda: g.mp4(2, 320, 240, 12),
    "hevc.mp4": lambda: g.mp4_hevc(1, 320, 240, 13),
    "video.mov": lambda: g.mov(1, 320, 240, 14),
    "video.3gp": lambda: g.threegp(1, 15),
    "video.mkv": lambda: g.mkv(1, 320, 240, 16),
    "video.webm": lambda: g.webm(1, 320, 240, 17),
    "video.avi": lambda: g.avi(1, 320, 240, 18),
    "motion.jpg": lambda: g.motion_photo(400, 300, 19),
}

if __name__ == "__main__":
    for name, make in FIXTURES.items():
        data = make()
        if data is None:
            print("skip", name)
            continue
        with open(os.path.join(HERE, name), "wb") as f:
            f.write(data)
        print(f"{name:20s} {len(data):8d}")
