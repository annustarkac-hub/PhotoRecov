#!/usr/bin/env python3
"""Builds the Phoenix benchmark: aged SD-card images with known deleted media and full ground truth.

Method (modelled on the RELIC dataset, https://github.com/jlerouge/relic-dataset, CC0):
  * a blank volume is formatted by the real tool (mformat / mkfs.exfat) and written through the real
    file-system driver (mtools for FAT32; the exFAT FUSE driver over a loop device for exFAT);
  * it is aged in ROUNDS rounds: each round writes new, unique media into phone-like folders until a
    fill target (rising from 30 % to 85 %) is reached, then deletes each file with probability 1/4;
  * after the last round 15 % of the remaining files are deleted with nothing written after;
  * every file's SHA-256, size, kind and path is recorded just before deletion (state=deleted) or at
    the end (state=live).
Later writes overwrite part of what was deleted, exactly as on a phone's SD card. Which deleted files
are still intact is decided by the scorer from the final image, not assumed here.

Scenarios:
  fat32-camera      MBR + FAT32, 16 KiB clusters, camera/phone folder mix
  exfat-camera      exFAT (superfloppy, like SDXC cards), 32 KiB clusters
  fat32-fragmented  like fat32-camera, but free space is first cut into holes by random filler
                    files (not in the truth) so later files are fragmented

Usage: make_dataset.py <outdir> [--size-mib 512] [--seed 1] [--only scenario]
Requires: mtools, exfatprogs + exfat-fuse + root (for exFAT), ffmpeg, Pillow, numpy, pillow-heif.
"""
import argparse
import hashlib
import multiprocessing as mp
import os
import random
import shutil
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mediagen as g  # noqa: E402

ROUNDS = 10
FOLDERS = {
    "photo": ["DCIM/Camera", "Pictures", "WhatsApp/Media/WhatsApp Images"],
    "screenshot": ["Pictures/Screenshots"],
    "video": ["DCIM/Camera", "Movies", "WhatsApp/Media/WhatsApp Video"],
    "thumbnail": ["DCIM/.thumbnails"],
    "other": ["Download"],
}


# ------------------------------------------------------------------------------------ media pool

def make_one(args):
    """Generates one unique media file. Returns (kind, ext, bytes)."""
    seed, choice = args
    rnd = random.Random(seed)
    if choice == "jpeg":
        w, h = rnd.choice([(1600, 1200), (2048, 1536), (2592, 1944), (3000, 2000)])
        if rnd.random() < 0.3:
            w, h = h, w
        return "photo", "jpg", g.jpeg(w, h, seed, quality=rnd.choice([85, 90, 95]), exif_thumb=True, fast=True)
    if choice == "jpeg_prog":
        return "photo", "jpg", g.jpeg(1920, 1080, seed, quality=85, progressive=True, fast=True)
    if choice == "heic":
        return "photo", "heic", g.encode(g.picture_fast(2016, 1512, seed), "HEIF", quality=75)
    if choice == "png":
        return "screenshot", "png", g.encode(g.picture_fast(1080, 1920, seed).quantize(64).convert("RGB"), "PNG")
    if choice == "webp":
        return "photo", "webp", g.encode(g.picture_fast(1600, 1200, seed), "WEBP", quality=80)
    if choice == "gif":
        return "photo", "gif", g.gif(240, 180, seed, frames=4)
    if choice == "thumb":
        return "thumbnail", "jpg", g.jpeg(256, 192, seed, quality=75, fast=True)
    secs = rnd.randint(3, 10)
    w, h = rnd.choice([(640, 360), (1280, 720)])
    if choice == "mp4":
        return "video", "mp4", g.mp4(secs, w, h, seed)
    if choice == "mp4_hevc":
        return "video", "mp4", g.mp4_hevc(secs, w, h, seed)
    if choice == "mov":
        return "video", "mov", g.mov(secs, w, h, seed)
    if choice == "3gp":
        return "video", "3gp", g.threegp(secs, seed)
    if choice == "mkv":
        return "video", "mkv", g.mkv(secs, w, h, seed)
    if choice == "webm":
        return "video", "webm", g.webm(secs, w, h, seed)
    if choice == "avi":
        return "video", "avi", g.avi(secs, w, h, seed)
    raise ValueError(choice)


MIX = [("jpeg", 52), ("jpeg_prog", 4), ("heic", 8), ("png", 7), ("webp", 4), ("gif", 2), ("thumb", 8),
       ("mp4", 7), ("mp4_hevc", 2), ("mov", 2), ("3gp", 1), ("mkv", 1), ("webm", 1), ("avi", 1)]


class Pool:
    """Unique media generated in parallel batches, consumed once each."""

    def __init__(self, seed, workers):
        self.rnd = random.Random(seed)
        self.seed = seed * 1000003
        self.queue = []
        self.pool = mp.Pool(workers)

    def take(self):
        if not self.queue:
            kinds = [k for k, w in MIX for _ in range(w)]
            batch = [(self.seed + i, self.rnd.choice(kinds)) for i in range(48)]
            self.seed += 48
            self.queue = self.pool.map(make_one, batch)
        return self.queue.pop()

    def close(self):
        self.pool.terminate()


# ----------------------------------------------------------------------------------- volume ops

class FatVolume:
    """FAT32 inside an MBR partition, written with mtools (no mount needed)."""

    def __init__(self, path, size_mib, cluster_kib):
        self.offset = 1 << 20
        with open(path, "wb") as f:
            f.truncate(size_mib << 20)
        sectors = ((size_mib << 20) - self.offset) // 512
        mbr = bytearray(512)
        mbr[446:462] = bytes([0x00, 0, 0, 0, 0x0C, 0, 0, 0]) + (self.offset // 512).to_bytes(4, "little") + sectors.to_bytes(4, "little")
        mbr[510:512] = b"\x55\xaa"
        with open(path, "r+b") as f:
            f.write(mbr)
        self.img = f"{path}@@{self.offset}"
        os.environ["MTOOLS_SKIP_CHECK"] = "1"
        os.environ["MTOOLS_NO_VFAT"] = "0"
        subprocess.run(["mformat", "-i", self.img, "-F", "-T", str(sectors), "-h", "64", "-s", "32",
                        "-c", str(cluster_kib * 2), "-v", "PHOENIX", "::"], check=True, capture_output=True)
        self.capacity = sectors * 512
        self.cluster = cluster_kib * 1024
        self.dirs = set()

    def mkdirs(self, d):
        parts = d.split("/")
        for i in range(1, len(parts) + 1):
            p = "/".join(parts[:i])
            if p not in self.dirs:
                subprocess.run(["mmd", "-i", self.img, "::/" + p], capture_output=True)
                self.dirs.add(p)

    def write(self, d, name, data, tmp):
        self.mkdirs(d)
        local = os.path.join(tmp, name)
        with open(local, "wb") as f:
            f.write(data)
        r = subprocess.run(["mcopy", "-i", self.img, "-o", local, f"::/{d}/{name}"], capture_output=True)
        os.unlink(local)
        if r.returncode != 0:  # disk full: never leave a partial file behind
            subprocess.run(["mdel", "-i", self.img, f"::/{d}/{name}"], capture_output=True)
        return r.returncode == 0

    def delete(self, d, name):
        subprocess.run(["mdel", "-i", self.img, f"::/{d}/{name}"], check=True, capture_output=True)

    def finish(self):
        pass


class ExfatVolume:
    """exFAT through the FUSE driver over a loop device (needs root)."""

    def __init__(self, path, size_mib, cluster_kib, mnt):
        with open(path, "wb") as f:
            f.truncate(size_mib << 20)
        subprocess.run(["mkfs.exfat", "-c", f"{cluster_kib}K", "-L", "PHOENIX", path], check=True, capture_output=True)
        self.loop = subprocess.run(["losetup", "-f", "--show", path], check=True, capture_output=True, text=True).stdout.strip()
        os.makedirs(mnt, exist_ok=True)
        subprocess.run(["mount.exfat-fuse", self.loop, mnt], check=True, capture_output=True)
        self.mnt = mnt
        st = os.statvfs(mnt)
        self.capacity = st.f_blocks * st.f_frsize
        self.cluster = cluster_kib * 1024

    def write(self, d, name, data, tmp):
        os.makedirs(os.path.join(self.mnt, d), exist_ok=True)
        try:
            with open(os.path.join(self.mnt, d, name), "wb") as f:
                f.write(data)
            return True
        except OSError:
            try:
                os.unlink(os.path.join(self.mnt, d, name))
            except OSError:
                pass
            return False

    def delete(self, d, name):
        os.unlink(os.path.join(self.mnt, d, name))
        # Deletions and writes are interleaved; flush so the on-disk order matches the truth.
        os.sync()

    def finish(self):
        os.sync()
        subprocess.run(["umount", self.mnt], check=True)
        subprocess.run(["losetup", "-d", self.loop], check=True)


# ---------------------------------------------------------------------------------------- aging

def sha(b):
    return hashlib.sha256(b).hexdigest()


def build(scenario, out, size_mib, seed, workers):
    rnd = random.Random(seed)
    img = os.path.join(out, scenario + ".img")
    tmp = os.path.join(out, "tmp-" + scenario)
    os.makedirs(tmp, exist_ok=True)
    if scenario.startswith("exfat"):
        vol = ExfatVolume(img, size_mib, 32, os.path.join(tmp, "mnt"))
    else:
        vol = FatVolume(img, size_mib, 16)
    pool = Pool(seed, workers)
    live = {}  # (dir, name) -> (data hash, head hash, size, kind, ext)
    truth = []
    used = 0
    counter = [0]

    def alloc(n):
        return (n + vol.cluster - 1) // vol.cluster * vol.cluster

    def name_for(kind, ext):
        counter[0] += 1
        if kind == "thumbnail":
            return f"{100000 + counter[0]}.{ext}"
        if kind == "screenshot":
            return f"Screenshot_{20240000 + counter[0]}.{ext}"
        prefix = "VID" if kind == "video" else "IMG"
        return f"{prefix}_{20240101 + counter[0] // 50}_{counter[0]:06d}.{ext}"

    if scenario == "fat32-fragmented":
        # Cut free space into holes: fill 80 % with random filler, delete half of it.
        filler = []
        while used < 0.80 * vol.capacity:
            n = rnd.randint(64 << 10, 4 << 20)
            name = f"fill{len(filler):05d}.bin"
            if not vol.write("filler", name, os.urandom(n), tmp):
                break
            filler.append(name)
            used += alloc(n)
        for name in filler:
            if rnd.random() < 0.5:
                vol.delete("filler", name)
                used -= alloc(1)  # approximate; refined below
        used = int(0.40 * vol.capacity)

    t0 = time.time()
    for r in range(ROUNDS):
        target = 0.30 + (0.85 - 0.30) * r / (ROUNDS - 1)
        if scenario == "fat32-fragmented":
            target = min(0.92, 0.40 + target * 0.55)
        while used < target * vol.capacity:
            kind, ext, data = pool.take()
            d = rnd.choice(FOLDERS[kind])
            name = name_for(kind, ext)
            if not vol.write(d, name, data, tmp):
                break
            live[(d, name)] = (sha(data), sha(data[:4096]), len(data), kind, ext)
            used += alloc(len(data))
        for key in list(live):
            if rnd.random() < 0.25:
                h, hh, n, kind, ext = live.pop(key)
                truth.append((h, hh, n, "deleted", kind, ext, "/".join(key), r))
                vol.delete(*key)
                used -= alloc(n)
        print(f"  {scenario} round {r + 1}/{ROUNDS}: {len(live)} live, {len(truth)} deleted, "
              f"{used / vol.capacity:.0%} used, {time.time() - t0:.0f}s", flush=True)
    for key in list(live):
        if rnd.random() < 0.15:
            h, hh, n, kind, ext = live.pop(key)
            truth.append((h, hh, n, "deleted", kind, ext, "/".join(key), ROUNDS))
            vol.delete(*key)
    for key, (h, hh, n, kind, ext) in live.items():
        truth.append((h, hh, n, "live", kind, ext, "/".join(key), -1))
    vol.finish()
    pool.close()
    shutil.rmtree(tmp, ignore_errors=True)
    with open(os.path.join(out, scenario + ".truth.tsv"), "w") as f:
        f.write("sha256\thead\tsize\tstate\tkind\text\tname\tround\n")
        for row in truth:
            f.write("\t".join(str(x) for x in row) + "\n")
    with open(img, "rb") as f:
        digest = hashlib.sha256()
        for chunk in iter(lambda: f.read(1 << 22), b""):
            digest.update(chunk)
    with open(os.path.join(out, "SHA256SUMS"), "a") as f:
        f.write(f"{digest.hexdigest()}  {scenario}.img\n")
    dels = sum(1 for t in truth if t[3] == "deleted")
    print(f"{scenario}: {dels} deleted, {len(truth) - dels} live, image sha256 {digest.hexdigest()[:16]}…")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("--size-mib", type=int, default=512)
    ap.add_argument("--seed", type=int, default=1)
    ap.add_argument("--workers", type=int, default=max(1, os.cpu_count() or 1))
    ap.add_argument("--only")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    scenarios = ["fat32-camera", "exfat-camera", "fat32-fragmented"]
    for i, s in enumerate(scenarios):
        if a.only and s != a.only:
            continue
        if s.startswith("exfat") and os.geteuid() != 0:
            print("skip exfat-camera: needs root for the FUSE loop mount")
            continue
        build(s, a.out, a.size_mib, a.seed + i, a.workers)
