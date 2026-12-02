#!/usr/bin/env python3
"""Deterministic media generator shared by the native test fixtures and the benchmark corpus.

Every file is produced by a real encoder (libjpeg via Pillow/cjpeg, libpng, libwebp, libheif,
libx264/libx265/libvpx/libaom via ffmpeg) so validators are tested against what real software
writes, not against hand-made byte strings. Content is seeded noise + gradients so JPEG entropy
data is realistic (not trivially compressible).
"""
import io
import os
import random
import subprocess
import tempfile

from PIL import Image, ImageDraw, ImageFilter

try:
    import piexif
except ImportError:  # optional: EXIF thumbnails
    piexif = None

try:
    import pillow_heif
    pillow_heif.register_heif_opener()
except ImportError:
    pillow_heif = None


def picture(w, h, seed):
    """A photo-like picture: gradients, shapes and noise, so compression behaves like a photo."""
    rnd = random.Random(seed)
    img = Image.new("RGB", (w, h))
    px = img.load()
    a, b, c = rnd.random() * 255, rnd.random() * 255, rnd.random() * 255
    for y in range(0, h, 4):
        for x in range(0, w, 4):
            col = (int(a + x * 255 / w) % 256, int(b + y * 255 / h) % 256, int(c + (x + y) * 128 / (w + h)) % 256)
            for dy in range(4):
                for dx in range(4):
                    if x + dx < w and y + dy < h:
                        px[x + dx, y + dy] = col
    d = ImageDraw.Draw(img)
    for _ in range(40):
        x0, y0 = rnd.randrange(w), rnd.randrange(h)
        d.ellipse([x0, y0, x0 + rnd.randrange(w // 3 + 1), y0 + rnd.randrange(h // 3 + 1)],
                  fill=(rnd.randrange(256), rnd.randrange(256), rnd.randrange(256)))
    img = img.filter(ImageFilter.GaussianBlur(1.2))
    noise = Image.effect_noise((w, h), 24).convert("RGB")
    return Image.blend(img, noise, 0.18)


def picture_fast(w, h, seed):
    """numpy version for full-size benchmark photos (12 MP in well under a second)."""
    import numpy as np
    rng = np.random.default_rng(seed)
    y, x = np.mgrid[0:h, 0:w].astype(np.float32)
    base = np.stack([
        (x / w * 255 + rng.uniform(0, 255)) % 256,
        (y / h * 255 + rng.uniform(0, 255)) % 256,
        ((x + y) / (w + h) * 200 + rng.uniform(0, 255)) % 256], axis=-1)
    for _ in range(25):
        cx, cy, r = rng.uniform(0, w), rng.uniform(0, h), rng.uniform(w / 30, w / 5)
        mask = ((x - cx) ** 2 + (y - cy) ** 2) < r * r
        base[mask] = rng.uniform(0, 255, 3)
    img = Image.fromarray(base.astype(np.uint8)).filter(ImageFilter.GaussianBlur(1.5))
    arr = np.asarray(img).astype(np.int16) + rng.normal(0, 9, (h, w, 3)).astype(np.int16)
    return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8))


def encode(img, fmt, **kw):
    out = io.BytesIO()
    img.save(out, fmt, **kw)
    return out.getvalue()


def jpeg(w, h, seed, quality=88, progressive=False, subsampling=2, exif_thumb=False, gray=False, fast=False):
    img = picture_fast(w, h, seed) if fast else picture(w, h, seed)
    if gray:
        img = img.convert("L")
    kw = dict(quality=quality, progressive=progressive, subsampling=subsampling, optimize=False)
    if exif_thumb and piexif is not None:
        t = img.copy()
        t.thumbnail((160, 120))
        tb = io.BytesIO()
        t.save(tb, "JPEG", quality=70)
        exif = {"0th": {piexif.ImageIFD.Make: b"Phoenix", piexif.ImageIFD.Model: b"Synthetic"},
                "Exif": {}, "1st": {piexif.ImageIFD.Compression: 6}, "thumbnail": tb.getvalue()}
        kw["exif"] = piexif.dump(exif)
    out = io.BytesIO()
    img.save(out, "JPEG", **kw)
    return out.getvalue()


def jpeg_restart(w, h, seed, interval=4):
    """libjpeg's cjpeg with a restart interval (in MCU rows when suffixed with nothing -> rows)."""
    with tempfile.TemporaryDirectory() as td:
        src = os.path.join(td, "in.ppm")
        picture(w, h, seed).save(src)
        return subprocess.run(["cjpeg", "-quality", "85", "-restart", str(interval) + "b", src],
                              check=True, capture_output=True).stdout


def png(w, h, seed):
    out = io.BytesIO()
    picture(w, h, seed).save(out, "PNG")
    return out.getvalue()


def gif(w, h, seed, frames=3):
    imgs = [picture(w, h, seed + i).convert("P", palette=Image.ADAPTIVE) for i in range(frames)]
    out = io.BytesIO()
    imgs[0].save(out, "GIF", save_all=True, append_images=imgs[1:], duration=100, loop=0)
    return out.getvalue()


def webp(w, h, seed, lossless=False):
    out = io.BytesIO()
    picture(w, h, seed).save(out, "WEBP", lossless=lossless, quality=80)
    return out.getvalue()


def heic(w, h, seed):
    if pillow_heif is None:
        return None
    out = io.BytesIO()
    picture(w, h, seed).save(out, "HEIF", quality=80)
    return out.getvalue()


def ffmpeg_video(ext, seconds, w, h, seed, vcodec, acodec=None, extra=()):
    """testsrc2 video with a seed-dependent pattern offset; optional sine audio."""
    with tempfile.TemporaryDirectory() as td:
        path = os.path.join(td, "out." + ext)
        cmd = ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
               f"testsrc2=size={w}x{h}:rate=25:duration={seconds},hue=h={seed % 360}"]
        if acodec:
            cmd += ["-f", "lavfi", "-i", f"sine=frequency={200 + seed % 800}:duration={seconds}"]
        cmd += ["-c:v", vcodec]
        if acodec:
            cmd += ["-c:a", acodec]
        cmd += list(extra) + ["-fflags", "+bitexact", "-flags:v", "+bitexact", path]
        subprocess.run(cmd, check=True)
        with open(path, "rb") as f:
            return f.read()


def mp4(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("mp4", seconds, w, h, seed, "libx264", "aac", ["-pix_fmt", "yuv420p", "-preset", "veryfast"])


def mp4_hevc(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("mp4", seconds, w, h, seed, "libx265", None, ["-pix_fmt", "yuv420p", "-tag:v", "hvc1", "-x265-params", "log-level=error"])


def mov(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("mov", seconds, w, h, seed, "libx264", "aac", ["-pix_fmt", "yuv420p", "-preset", "veryfast"])


def threegp(seconds=2, seed=1):
    return ffmpeg_video("3gp", seconds, 176, 144, seed, "libx264", "aac", ["-pix_fmt", "yuv420p", "-preset", "veryfast"])


def mkv(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("mkv", seconds, w, h, seed, "libx264", "aac", ["-pix_fmt", "yuv420p", "-preset", "veryfast"])


def webm(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("webm", seconds, w, h, seed, "libvpx", None, ["-b:v", "300k"])


def avi(seconds=2, w=320, h=240, seed=1):
    return ffmpeg_video("avi", seconds, w, h, seed, "mpeg4", None, ["-q:v", "5"])


def avif(w, h, seed):
    with tempfile.TemporaryDirectory() as td:
        src = os.path.join(td, "in.png")
        dst = os.path.join(td, "out.avif")
        picture(w, h, seed).save(src)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", src, "-c:v", "libaom-av1", "-still-picture", "1",
                        "-crf", "40", "-cpu-used", "8", dst], check=True)
        with open(dst, "rb") as f:
            return f.read()


def motion_photo(w, h, seed):
    """JPEG with a MotionPhoto XMP packet and an MP4 appended after EOI (Google motion-photo layout)."""
    j = jpeg(w, h, seed)
    video = mp4(1, 160, 120, seed)
    xmp = (b"http://ns.adobe.com/xap/1.0/\x00" +
           b'<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">'
           b'<rdf:Description xmlns:Camera="http://ns.google.com/photos/1.0/camera/" Camera:MotionPhoto="1" '
           b'Camera:MotionPhotoVersion="1"/></rdf:RDF></x:xmpmeta>')
    seg = b"\xff\xe1" + (len(xmp) + 2).to_bytes(2, "big") + xmp
    return j[:2] + seg + j[2:] + video
