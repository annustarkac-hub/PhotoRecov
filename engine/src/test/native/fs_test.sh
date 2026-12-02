#!/usr/bin/env bash
# File-system recovery test: builds small FAT16/FAT32 images with mtools (no mount needed) and an
# exFAT image (FUSE over a loop device, only when running as root with exfat-fuse installed), deletes
# known files, and checks that `phoenix-cli recover --mode fs` returns those exact files (SHA-256).
set -euo pipefail
cli=$1
fixtures=$2
command -v mformat >/dev/null || { echo "SKIP: mtools not installed"; exit 0; }
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fail=0

check_recovered() {  # label outdir file...
    local label=$1 out=$2; shift 2
    local have
    have=$(cd "$out/files" && sha256sum -- * 2>/dev/null || true)
    for f in "$@"; do
        local want
        want=$(sha256sum < "$fixtures/$f" | cut -d' ' -f1)
        if ! grep -q "^$want" <<<"$have"; then
            echo "FAIL [$label]: deleted $f not recovered exactly"; fail=1
        else
            echo "ok   [$label]: $f"
        fi
    done
    # A live (not deleted) file must never be reported as recovered.
    if grep -P '\tfs\t' "$out/report.tsv" | grep -q "KEEP.PNG\|keep.png"; then
        echo "FAIL [$label]: live file reported as deleted"; fail=1
    fi
}

for fat in 16 32; do
    img=$tmp/fat$fat.img
    size=$([ "$fat" = 32 ] && echo 40960 || echo 16384)   # KiB
    mformat -C -T $((size * 2)) -h 2 -s 32 $([ "$fat" = 32 ] && echo -F) -i "$img" ::
    export MTOOLS_SKIP_CHECK=1
    mmd -i "$img" ::/DCIM ::/DCIM/Camera
    for f in baseline_420.jpg video.mp4 image.png restart.jpg; do mcopy -i "$img" "$fixtures/$f" "::/DCIM/Camera/$f"; done
    mcopy -i "$img" "$fixtures/image.png" ::/keep.png
    mdel -i "$img" ::/DCIM/Camera/baseline_420.jpg ::/DCIM/Camera/video.mp4 ::/DCIM/Camera/restart.jpg
    "$cli" recover "$img" "$tmp/out$fat" --mode fs >/dev/null 2>&1
    check_recovered "FAT$fat" "$tmp/out$fat" baseline_420.jpg video.mp4 restart.jpg
    # Long names survive deletion (first char recovered via LFN checksum).
    grep -q "baseline_420.jpg" "$tmp/out$fat/report.tsv" || { echo "FAIL [FAT$fat]: long name lost"; fail=1; }
done

# Fragmented around a live file: holes [A][live][B]; a file bigger than hole A is written (FAT fills
# A, skips the live file, continues in B), then deleted. It must come back byte-exact.
img=$tmp/frag.img
mformat -C -T 81920 -h 2 -s 32 -F -c 8 -i "$img" ::
head -c 20000 /dev/urandom > "$tmp/a.bin"; head -c 30000 /dev/urandom > "$tmp/live.bin"; head -c 200000 /dev/urandom > "$tmp/b.bin"
mcopy -i "$img" "$tmp/a.bin" ::/a.bin; mcopy -i "$img" "$tmp/live.bin" ::/live.bin; mcopy -i "$img" "$tmp/b.bin" ::/b.bin
# Fill the rest of the volume so the two holes are the only free space (mtools allocates after the
# last used cluster otherwise).
free=$(mdir -i "$img" :: | grep 'bytes free' | tr -cd '0-9')
head -c "$free" /dev/zero > "$tmp/fill.bin"
mcopy -i "$img" "$tmp/fill.bin" ::/fill.bin
mdel -i "$img" ::/a.bin ::/b.bin
mcopy -i "$img" "$fixtures/baseline_420.jpg" ::/frag.jpg
mdel -i "$img" ::/frag.jpg
"$cli" recover "$img" "$tmp/outfrag" --mode both >/dev/null 2>&1
check_recovered "FAT32 fragmented-around-live" "$tmp/outfrag" baseline_420.jpg
grep -q "allocated clusters skipped" "$tmp/outfrag/report.tsv" || { echo "FAIL [frag]: reconstruction not reported"; fail=1; }

# Fragmented around a file that was deleted too: the gap is now FREE, so only validation-guided
# reassembly can find the second fragment (FAT chain zeroed on delete).
img=$tmp/frag2.img
mformat -C -T 81920 -h 2 -s 32 -F -c 8 -i "$img" ::
mcopy -i "$img" "$tmp/a.bin" ::/a.bin; mcopy -i "$img" "$tmp/live.bin" ::/x.bin; mcopy -i "$img" "$tmp/b.bin" ::/b.bin
free=$(mdir -i "$img" :: | grep 'bytes free' | tr -cd '0-9')
mcopy -i "$img" "$tmp/fill.bin" ::/fill.bin 2>/dev/null || { head -c "$free" /dev/zero > "$tmp/fill2.bin"; mcopy -i "$img" "$tmp/fill2.bin" ::/fill.bin; }
mdel -i "$img" ::/a.bin ::/b.bin
mcopy -i "$img" "$fixtures/baseline_420.jpg" ::/frag.jpg
mdel -i "$img" ::/frag.jpg ::/x.bin
"$cli" recover "$img" "$tmp/outfrag2" --mode fs >/dev/null 2>&1
check_recovered "FAT32 fragmented-around-deleted" "$tmp/outfrag2" baseline_420.jpg
grep -q "reassembled" "$tmp/outfrag2/report.tsv" || { echo "FAIL [frag2]: reassembly not reported"; fail=1; }

if [ "$(id -u)" = 0 ] && command -v mount.exfat-fuse >/dev/null && command -v mkfs.exfat >/dev/null; then
    img=$tmp/exfat.img
    truncate -s 48M "$img"
    mkfs.exfat "$img" >/dev/null
    loop=$(losetup -f --show "$img" 2>/dev/null || true)
    if [ -n "$loop" ]; then
        mkdir -p "$tmp/mnt"
        if mount.exfat-fuse "$loop" "$tmp/mnt" 2>/dev/null; then
            mkdir -p "$tmp/mnt/DCIM"
            for f in baseline_420.jpg video.mov image.heic; do cp "$fixtures/$f" "$tmp/mnt/DCIM/"; done
            cp "$fixtures/image.png" "$tmp/mnt/keep.png"
            sync
            rm "$tmp/mnt/DCIM/baseline_420.jpg" "$tmp/mnt/DCIM/video.mov" "$tmp/mnt/DCIM/image.heic"
            sync
            umount "$tmp/mnt"
            "$cli" recover "$loop" "$tmp/outex" --mode fs >/dev/null 2>&1 || true
            "$cli" recover "$img" "$tmp/outex2" --mode fs >/dev/null 2>&1
            check_recovered "exFAT" "$tmp/outex2" baseline_420.jpg video.mov image.heic
        else
            echo "SKIP exFAT: FUSE mount failed"
        fi
        losetup -d "$loop" || true
    fi
else
    echo "SKIP exFAT: needs root + exfat-fuse"
fi
exit $fail
