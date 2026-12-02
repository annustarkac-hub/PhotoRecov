#!/usr/bin/env python3
"""Turns benchmark/runs/*.json into a Markdown table (benchmark/runs/SUMMARY.md)."""
import glob
import json
import os
import sys

runs = sys.argv[1]
rows = [json.load(open(f)) for f in sorted(glob.glob(os.path.join(runs, "*.json")))]
cols = [("label", "Run"), ("deleted", "Deleted"), ("intact", "Intact (contig.)"), ("outputs", "Outputs"),
        ("exact", "Exact"), ("junk", "Junk"), ("live_returned", "Live returned"), ("precision", "Precision"),
        ("recall_intact", "Recall (intact)"), ("recall_all", "Recall (all deleted)"), ("f1", "F1"),
        ("original_recovery_rate", "Original rate"), ("video_play_ok", "Video play OK"), ("seconds", "Seconds")]
print("| " + " | ".join(c[1] for c in cols) + " |")
print("|" + "---|" * len(cols))
for r in rows:
    print("| " + " | ".join(str(r.get(k, "")) for k, _ in cols) + " |")
print()
lab = [r for r in rows if "verified_count" in r]
if lab:
    lc = [("label", "Run"), ("verified_count", "Labelled Verified"), ("verified_precision", "Verified precision"),
          ("junk_labelled_verified", "Junk labelled Verified"), ("thumbnails_recovered", "Thumbnails out"),
          ("thumb_labelled_original", "Thumb labelled original"), ("thumb_false_positive_rate", "Thumb FP rate"),
          ("original_labelled_thumbnail", "Original labelled thumb"), ("precision_usable", "Precision (excl. INVALID)"),
          ("categories", "Categories")]
    print("| " + " | ".join(c[1] for c in lc) + " |")
    print("|" + "---|" * len(lc))
    for r in lab:
        print("| " + " | ".join(str(r.get(k, "")) for k, _ in lc) + " |")
    print()
for r in rows:
    if r.get("per_format"):
        print(f"- {r['label']} per-format exact/intact: " + ", ".join(f"{k} {v}" for k, v in r["per_format"].items()))
