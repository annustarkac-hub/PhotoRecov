#!/usr/bin/env python3
"""Scores a recovery run against the ground truth of an aged image.

    score.py <truth.tsv> <image> <run dir> [--cli phoenix-cli] [--label name] [--classified report.classified.tsv]

<run dir> holds recovered files in files/ (any names). If a classified report (written by the Kotlin
:benchmark ConfidencePolicy run) is given, label-level metrics are computed as well.

Definitions (all counts are of distinct truth files, matched by SHA-256 of the whole file):
  deleted            files deleted during aging
  intact             deleted files whose exact bytes still lie contiguously at a cluster boundary of
                     the final image (found by scanning the image). A file whose clusters were reused
                     cannot be recovered by anyone; a fragmented intact file is not counted here, so
                     "intact" is the ceiling for contiguous recovery, and recall is also given vs all
                     deleted files (a lower bound, as in RELIC for FAT/exFAT).
  exact              deleted files recovered byte-for-byte
  junk               outputs that match no truth file at all (partial, overwritten, or false positive)
  live_returned      outputs that are a live (not deleted) file — must be 0 for "deleted" results
  precision          exact / (exact + junk)            (outputs that are real deleted files)
  recall_intact      exact_of_intact / intact
  recall_all         exact / deleted
  f1                 harmonic mean of precision and recall_intact
Label metrics (classified report):
  verified_precision fraction of results labelled VERIFIED_ORIGINAL that are byte-exact originals
  thumb_false_original  thumbnails (truth kind) labelled as an original category
  original_as_thumb  original photos labelled THUMBNAIL_CACHE
  video_play_ok      recovered videos (exact or not) that ffmpeg decodes end-to-end without error
"""
import argparse
import csv
import hashlib
import json
import os
import subprocess
import sys
from collections import Counter, defaultdict


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def intact_set(truth, image, cli):
    info = json.loads(subprocess.run([cli, "info", image], check=True, capture_output=True, text=True).stdout)
    deleted = [t for t in truth if t["state"] == "deleted"]
    by_head = defaultdict(list)
    for t in deleted:
        by_head[t["head"]].append(t)
    intact = set()
    with open(image, "rb") as f:
        for p in info["partitions"]:
            cs = p.get("clusterSize")
            if not cs:
                continue
            heap, n = p["heapOffset"], p["clusterCount"]
            for c in range(n):
                off = heap + c * cs
                f.seek(off)
                head = f.read(4096)
                cand = by_head.get(hashlib.sha256(head).hexdigest(), [])
                for t in cand:
                    if t["sha256"] in intact:
                        continue
                    f.seek(off)
                    if hashlib.sha256(f.read(int(t["size"]))).hexdigest() == t["sha256"]:
                        intact.add(t["sha256"])
            small = [t for t in deleted if int(t["size"]) < 4096]
            for t in small:
                for c in range(n):
                    f.seek(heap + c * cs)
                    if hashlib.sha256(f.read(int(t["size"]))).hexdigest() == t["sha256"]:
                        intact.add(t["sha256"])
                        break
    return intact


def plays(path):
    r = subprocess.run(["ffmpeg", "-v", "error", "-xerror", "-i", path, "-f", "null", "-"], capture_output=True, timeout=300)
    return r.returncode == 0 and not r.stderr.strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("truth")
    ap.add_argument("image")
    ap.add_argument("run")
    ap.add_argument("--cli", default="phoenix-cli")
    ap.add_argument("--label")
    ap.add_argument("--classified")
    ap.add_argument("--seconds", type=float)
    ap.add_argument("--json")
    a = ap.parse_args()

    truth = list(csv.DictReader(open(a.truth), delimiter="\t"))
    by_sha = {t["sha256"]: t for t in truth}
    deleted = {t["sha256"] for t in truth if t["state"] == "deleted"}
    intact = intact_set(truth, a.image, a.cli)

    files_dir = os.path.join(a.run, "files")
    out_sha = {}
    for name in sorted(os.listdir(files_dir)):
        out_sha[name] = sha_file(os.path.join(files_dir, name))
    exact = {h for h in out_sha.values() if h in deleted}
    junk = [n for n, h in out_sha.items() if h not in by_sha]
    live = [n for n, h in out_sha.items() if h in by_sha and by_sha[h]["state"] == "live"]
    exact_intact = exact & intact
    prec = len(exact) / max(1, len(exact) + len(junk))
    rec_i = len(exact_intact) / max(1, len(intact))
    rec_a = len(exact) / max(1, len(deleted))
    f1 = 2 * prec * rec_i / max(1e-9, prec + rec_i)
    orig_deleted = {h for h in deleted if by_sha[h]["kind"] != "thumbnail"}
    res = {
        "label": a.label or os.path.basename(a.run.rstrip("/")),
        "deleted": len(deleted),
        "intact": len(intact),
        "outputs": len(out_sha),
        "exact": len(exact),
        "exact_of_intact": len(exact_intact),
        "junk": len(junk),
        "live_returned": len(live),
        "precision": round(prec, 4),
        "recall_intact": round(rec_i, 4),
        "recall_all": round(rec_a, 4),
        "f1": round(f1, 4),
        "original_recovery_rate": round(len(exact & orig_deleted & intact) / max(1, len(orig_deleted & intact)), 4),
        "seconds": a.seconds,
    }
    per_ext = Counter(by_sha[h]["ext"] for h in intact)
    per_ext_ok = Counter(by_sha[h]["ext"] for h in exact_intact)
    res["per_format"] = {e: f"{per_ext_ok[e]}/{per_ext[e]}" for e in sorted(per_ext)}
    missed = [by_sha[h]["name"] for h in sorted(intact - exact)]
    res["missed_intact_examples"] = missed[:10]

    if a.classified:
        rows = list(csv.DictReader(open(a.classified), delimiter="\t"))
        cats = Counter(r["category"] for r in rows)
        res["categories"] = dict(cats)
        ver = [r for r in rows if r["category"] == "VERIFIED_ORIGINAL"]
        ver_ok = [r for r in ver if out_sha.get(r["file"]) in deleted and by_sha[out_sha[r["file"]]]["kind"] != "thumbnail"]
        res["verified_count"] = len(ver)
        res["verified_precision"] = round(len(ver_ok) / max(1, len(ver)), 4)
        original_cats = {"VERIFIED_ORIGINAL", "VALID_INCOMPLETE", "UNVERIFIED_CANDIDATE"}
        thumbs = [r for r in rows if out_sha.get(r["file"]) in by_sha and by_sha[out_sha[r["file"]]]["kind"] == "thumbnail"]
        res["thumbnails_recovered"] = len(thumbs)
        res["thumb_labelled_original"] = sum(1 for r in thumbs if r["category"] in {"VERIFIED_ORIGINAL"})
        res["thumb_false_positive_rate"] = round(res["thumb_labelled_original"] / max(1, len(thumbs)), 4)
        origs = [r for r in rows if out_sha.get(r["file"]) in by_sha and by_sha[out_sha[r["file"]]]["kind"] == "photo"]
        res["original_labelled_thumbnail"] = sum(1 for r in origs if r["category"] == "THUMBNAIL_CACHE")
        # Junk that was nevertheless labelled verified would be a false claim: must be 0.
        res["junk_labelled_verified"] = sum(1 for r in ver if out_sha.get(r["file"]) not in by_sha)
        res["invalid_labelled"] = cats.get("INVALID_CORRUPTED", 0)
        # Precision of what the app presents as usable (everything not labelled INVALID_CORRUPTED).
        usable = [r for r in rows if r["category"] != "INVALID_CORRUPTED"]
        u_exact = {out_sha[r["file"]] for r in usable if out_sha.get(r["file"]) in deleted}
        u_junk = [r for r in usable if out_sha.get(r["file"]) not in by_sha]
        res["usable_outputs"] = len(usable)
        res["precision_usable"] = round(len(u_exact) / max(1, len(u_exact) + len(u_junk)), 4)
        # Damaged-but-labelled-incomplete results are honest partial recoveries, not junk claims.
        res["junk_labelled_incomplete"] = sum(1 for r in u_junk if r["category"] == "VALID_INCOMPLETE")
        _ = original_cats

    videos = [n for n in out_sha if n.rsplit(".", 1)[-1] in ("mp4", "mov", "3gp", "mkv", "webm", "avi")]
    vid_exact = [n for n in videos if out_sha[n] in deleted]
    ok = sum(1 for n in vid_exact if plays(os.path.join(files_dir, n)))
    res["videos_exact"] = len(vid_exact)
    res["video_play_ok"] = f"{ok}/{len(vid_exact)}"
    other = [n for n in videos if out_sha[n] not in deleted]
    res["videos_damaged_playable"] = f"{sum(1 for n in other if plays(os.path.join(files_dir, n)))}/{len(other)}"

    print(json.dumps(res, indent=1))
    if a.json:
        with open(a.json, "w") as f:
            json.dump(res, f, indent=1)


if __name__ == "__main__":
    sys.exit(main())
