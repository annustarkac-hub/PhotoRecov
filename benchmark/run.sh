#!/usr/bin/env bash
# Reproducible benchmark: build the host engine, (re)generate the aged images if missing, recover,
# classify with the app's ConfidencePolicy, score against the ground truth, optionally run PhotoRec.
#
#   benchmark/run.sh [data dir] [runs dir]
#
# Defaults: benchmark/data and benchmark/runs (both git-ignored; images are 512 MiB each).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/.." && pwd)
data=${1:-$here/data}
runs=${2:-$here/runs}
mkdir -p "$data" "$runs"

cmake -S "$root/engine/src/main/cpp/host" -B "$root/build/native" -G Ninja -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build "$root/build/native" >/dev/null
cli=$root/build/native/phoenix-cli

if [ ! -f "$data/fat32-camera.img" ]; then
    python3 "$here/make_dataset.py" "$data" --size-mib 512 --seed 1
fi
(cd "$root" && ./gradlew -q :benchmark:installDist)
classify=$root/benchmark/build/install/benchmark/bin/benchmark

for img in "$data"/*.img; do
    name=$(basename "$img" .img)
    out=$runs/phoenix-$name
    rm -rf "$out"
    start=$(date +%s.%N)
    "$cli" recover "$img" "$out" --threads 4 2>"$out.log" || { echo "recover failed for $name"; cat "$out.log"; exit 1; }
    end=$(date +%s.%N)
    secs=$(python3 -c "print(round($end - $start, 2))")
    cs=$("$cli" info "$img" | python3 -c "import json,sys; p=[x for x in json.load(sys.stdin)['partitions'] if x.get('clusterSize')]; print(p[0]['clusterSize'] if p else 32768)")
    "$classify" "$out" "$cs"
    python3 "$here/score.py" "$data/$name.truth.tsv" "$img" "$out" --cli "$cli" --label "phoenix/$name" \
        --classified "$out/report.classified.tsv" --seconds "$secs" --json "$runs/phoenix-$name.json" >/dev/null
    echo "scored $name in ${secs}s -> $runs/phoenix-$name.json"
    if command -v photorec >/dev/null && [ ! -f "$runs/photorec-$name.json" ]; then
        pr=$runs/photorec-$name
        rm -rf "$pr" && mkdir -p "$pr"
        start=$(date +%s.%N)
        photorec /log /d "$pr/recup" /cmd "$img" partition_none,fileopt,everything,enable,freespace,search >/dev/null 2>&1 || true
        end=$(date +%s.%N)
        mkdir -p "$pr/files"
        find "$pr" -path "$pr/files" -prune -o -type f -name 'f*' -print0 | xargs -0 -r mv -t "$pr/files" 2>/dev/null || true
        python3 "$here/score.py" "$data/$name.truth.tsv" "$img" "$pr" --cli "$cli" --label "photorec/$name" \
            --seconds "$(python3 -c "print(round($end - $start, 2))")" --json "$runs/photorec-$name.json" >/dev/null || true
    fi
done
python3 "$here/summarize.py" "$runs" > "$runs/SUMMARY.md"
cat "$runs/SUMMARY.md"
