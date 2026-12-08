#!/usr/bin/env bash
# Compares the node's messages under the same admin load on a base commit and on this checkout: the http ack at c=64 with no
# admin request, the whole caller's GET /admin/message-status-counts, the typical caller's and the caller at every limit's
# GET /admin/me and refused POST /admin/me/logout, in ROUNDS (5) rounds whose runs alternate base and checkout and start one
# run later each round. The base gets bench/compare/base.patch (the admin load, and callers that hold the developer and the
# operator directly: all a store before the access model grants) and runs on its own database. Then each version's
# authentication statement alone, per caller: bytes, rows, buffers and time from EXPLAIN (ANALYZE, BUFFERS).
#
# Environment: PGHOST (localhost), PGPORT (5432), PGUSER (rail8), PGPASSWORD (rail8), BASE (origin/main), BASE_DIR (a worktree
# of BASE, made if missing), ROUNDS (5), BENCH_MESSAGES (20000), BENCH_WARMUP (1000). Writes bench/out/compare-*.json.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
: "${PGHOST:=localhost}" "${PGPORT:=5432}" "${PGUSER:=rail8}" "${PGPASSWORD:=rail8}" "${BASE:=origin/main}" "${ROUNDS:=5}"
: "${BENCH_MESSAGES:=20000}" "${BENCH_WARMUP:=1000}" "${BASE_DIR:=../rail8-base}"
export PGPASSWORD
if [[ ! -d "$BASE_DIR" ]]; then
  git worktree add -q "$BASE_DIR" "$BASE"
  git -C "$BASE_DIR" apply "$PWD/bench/compare/base.patch"
fi
(cd "$BASE_DIR" && ./mvnw -B -ntp -q -pl bench -am -DskipTests -Djacoco.skip=true package)
./mvnw -B -ntp -q -pl bench -am -DskipTests -Djacoco.skip=true package
classpath() { echo "$(ls "$1"/bench/target/rail8-bench-*.jar | grep -v -E 'sources|javadoc' | head -1):$1/bench/target/lib/*"; }
declare -A cp=([base]="$(classpath "$BASE_DIR")" [head]="$(classpath "$PWD")") db=([base]=rail8_bench_base [head]=rail8_bench_head)
for v in base head; do
  psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d postgres -tAc "select 1 from pg_database where datname = '${db[$v]}'" | grep -q 1 ||
    psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d postgres -qc "create database ${db[$v]}"
done
node() { # version, state, name, messages
  java -cp "${cp[$1]}" dev.rail8.bench.NodeBenchMain --host "$PGHOST" --port "$PGPORT" --db "${db[$1]}" --user "$PGUSER" --password "$PGPASSWORD" \
    --messages "$4" --warmup "$BENCH_WARMUP" --concurrency 64 --name "$3" --out "bench/out/$3.json" --commit "$1" \
    --scenario ack --admin-load "$2" > "bench/out/$3.log" 2>&1 || { echo "$3: NodeBenchMain failed (bench/out/$3.log)" >&2; exit 1; }
}
mkdir -p bench/out
runs=()
for v in base head; do for s in off counts typical at-limit; do runs+=("$v:$s"); done; done
for round in $(seq "$ROUNDS"); do
  for shift in $(seq 0 $(( ${#runs[@]} - 1 ))); do
    run="${runs[$(( (round - 1 + shift) % ${#runs[@]} ))]}"; v="${run%%:*}"; s="${run#*:}"
    node "$v" "$s" "compare-$v-$s-$round" "$BENCH_MESSAGES"
    echo "compare-$v-$s-$round: $(python3 -c "import json; d = json.load(open('bench/out/compare-$v-$s-$round.json')); print(round(d['throughputPerSecond']), 'msg/s, p50', round(d['p50Ms'], 2), 'ms, p99', round(d['p99Ms'], 2), 'ms, admin', d['admin']['requests'], 'unexpected', d['admin']['unexpected'])")"
  done
done
ROUNDS="$ROUNDS" python3 - <<'PY'
import json, os, statistics
rounds = range(1, int(os.environ["ROUNDS"]) + 1)
runs = {(v, s): [json.load(open(f"bench/out/compare-{v}-{s}-{r}.json")) for r in rounds] for v in ("base", "head") for s in ("off", "counts", "typical", "at-limit")}
med = lambda k, m: statistics.median(r[m] for r in runs[k])
spread = lambda k, m: 100.0 * (max(r[m] for r in runs[k]) - min(r[m] for r in runs[k])) / med(k, m)
for k, rs in runs.items():
    bad = sum(r["admin"]["unexpected"] for r in rs)
    adm = "" if k[1] == "off" else f"; admin {sum(r['admin']['requests'] for r in rs)} requests, p50 {statistics.median(r['admin']['p50Ms'] for r in rs):.2f} ms, p99 {statistics.median(r['admin']['p99Ms'] for r in rs):.2f} ms, unexpected {bad}"
    print(f"{k[0]} {k[1]}: msg/s {med(k, 'throughputPerSecond'):.0f} (spread {spread(k, 'throughputPerSecond'):.1f} %), p50 {med(k, 'p50Ms'):.2f} ms ({spread(k, 'p50Ms'):.1f} %), p99 {med(k, 'p99Ms'):.2f} ms ({spread(k, 'p99Ms'):.1f} %){adm}")
for s in ("off", "counts", "typical", "at-limit"):
    d = {m: 100.0 * (med(("head", s), m) - med(("base", s), m)) / med(("base", s), m) for m in ("throughputPerSecond", "p50Ms", "p99Ms")}
    print(f"head against base, {s}: msg/s {d['throughputPerSecond']:+.1f} %, p50 {d['p50Ms']:+.1f} %, p99 {d['p99Ms']:+.1f} %")
PY
for v in base head; do node "$v" counts "compare-$v-seed" 2000; done   # leaves each database with its callers for the statements
bash bench/compare/statements.sh
