#!/usr/bin/env bash
# Rail8 bench harness (WORKFLOW §4 `bench` job; ARCHITECTURE §13 Phase 0 spike 1).
# Builds rail8-bench, runs the batched-persistence benchmark against a NATIVE PostgreSQL (never a
# container: CLAUDE.md), writes bench/out/<name>.json per configuration and checks for regressions
# against the baselines recorded in bench/RESULTS.md. Only numbers from native Linux runs are
# recorded in RESULTS.md, by hand, with machine, date, configuration and commit.
#
# Environment: PGHOST (localhost — loopback: the node benches start nodes with RAIL8_PG_SSL_MODE's loopback default disable;
# a remote PGHOST defaults to verify-full for the nodes, but the bench's own migration and pool links carry no TLS — FIX-166, D-124), PGPORT (5432), PGUSER (rail8), PGPASSWORD (rail8),
# BENCH_DB (rail8_bench — created if missing, via psql as PGUSER), BENCH_MESSAGES (20000),
# BENCH_WARMUP (1000), BENCH_CONCURRENCY (64), BENCH_MACHINE (the machine label the run is judged
# against in RESULTS.md, D-037; unset → "host:<hostname>", which no baseline matches: set it on purpose,
# e.g. BENCH_MACHINE="cloud VM, 4 vCPU" on the coordinator's VM), BENCH_SCENARIOS (batched — what runs, space-separated:
# `batched` the BatchingWriter pair, the CI regression job's; the node bench (NodeBenchMain, P1-10a): `sync` keep and
# metadata-only against the raw echo, `ack` the at-least-once 202 at c=1, c=8 and c=64, `exclusive` the bench's own input that
# receives on one node at a time (FeedAdapter, at-least-once) at c=64 alone, beside the http input (half each) and beside it with the
# node's fence closed once mid-window (node-exclusive-c64, -mixed-c64, -fenced-c64), `worker` passthrough, xslt and mapping (the
# same ~100 KB invoice to the same partner invoice), each keep and metadata-only, `at-most-once` keep and metadata-only (the 202s and the runs behind them; its 503s stand as the cpu scenario's do), `cpu` (FIX-108) the sync flow passthrough and xslt at c=1 and c=64, each with --cpu-sampling off, PT0.004S and
# PT0.002S one after the other, BENCH_CPU_ROUNDS (3) rounds, runs named node-cpu-<step>-c<c>-<sampling>-r<round>;
# BENCH_MESSAGES / BENCH_WARMUP / BENCH_CONCURRENCY apply to every run but ack's and cpu's concurrency), BENCH_COMMIT_DELAY (unset —
# the server's own: a commit_delay in µs, 0 to 100000; set server-wide with ALTER SYSTEM + pg_reload_conf() before the first
# ack run, checked in pg_settings, and in force for every run after it, later scenarios included, until the EXIT trap resets
# it (ALTER SYSTEM RESET + pg_reload_conf()) when the script exits, failed or not; the ack runs are named node-ack-c<c>-cd<µs>. NodeBenchMain never sets it. The role needs, from a superuser, Postgres 15+:
# `GRANT ALTER SYSTEM ON PARAMETER commit_delay TO <role>` and `GRANT EXECUTE ON FUNCTION pg_reload_conf() TO <role>`).
# A node run that exits non-zero stops the script, with one exception: in the cpu and at-most-once scenarios (refusals_ok=1) an exit 3 whose record
# counts no error (errors 0: every failure is the flow's admission refusing, 503) stands — refusals occur even at 1 in flight against
# the default limit 64×c, a permit outliving its reply (FIX-113), and FIX-112 judges their share. Every node run's summary names its
# refused and warm-up failures ("refused R of M", "warm-up failed W"); the flow's limit stays NodeBenchMain's default (no --max-in-flight)
# but in the open scenario with BENCH_MAX_IN_FLIGHT set.
# `clickhouse` (CORE-2, needs Docker, not Postgres): ClickHouseCompressionMain against clickhouse/clickhouse-server:25.8.33.6 (the compose
# pin) started with `docker run` on 127.0.0.1:BENCH_CH_PORT (18123), default server settings, data inside the container on the host's
# disk; stopped and removed with its data when the scenario ends, failed or not. BENCH_CH_ARGS (unset: the full matrix) passes harness
# arguments, e.g. "--sizes 100 --counts 50 --levels 1 --runs 1". Writes bench/out/clickhouse-compression.{json,log}, prints the table.
# `open` (CORE-15): one NodeBenchMain run open loop (requests sent at times fixed in advance, whatever the answers) of
# BENCH_OPEN_SCENARIO (ack; sync, at-most-once, or echo — the raw echo alone, the harness' own ceiling) at BENCH_RATE msg/s (5000, passed through:
# NodeBenchMain refuses a value outside 1..100000), after a linear BENCH_RAMP (NodeBenchMain's PT1M unless set) for BENCH_WINDOW
# (PT10M unless set); BENCH_PG_CPU (unset) names Postgres' cgroup v2 directory or pid for its CPU over the window
# (--pg-cpu-source). BENCH_RECORDING_LEVEL (unset: NodeBenchMain's all) is passed as --recording-level (none|all, FIX-124: the
# CORE-GATE cell runs none; NodeBenchMain refuses none for sync and at-most-once), BENCH_MAX_IN_FLIGHT (unset: NodeBenchMain's default) as
# --max-in-flight, each as given for NodeBenchMain to judge. Named node-open-<scenario>-r<rate>, with -<level> appended when
# BENCH_RECORDING_LEVEL is set (an all and a none run never share a file); its summary prints the record's open fields, its
# recording level and whether it settled (bench/RESULTS.md, "Harness: open loop (CORE-15)"). A run whose settle did not land
# within PT10M writes its record and exits 4 (FIX-124), which stops the script as any non-zero exit does.
# `feed` (needs Docker and Postgres): the http `ack` at c=64 with its node's feed of message history in five states, in
# BENCH_FEED_ROUNDS (3) rounds, each round starting one state later so none always runs first: node-feed-off-c64-<round> without
# ClickHouse; node-feed-healthy-c64-<round> shipping to clickhouse/clickhouse-server:25.8.33.6 started with `docker run` on
# 127.0.0.1:BENCH_CH_PORT (18123) with a database rail8, emptied before each run that ships; node-feed-refused-c64-<round> to a
# port nothing listens on;
# node-feed-silent-c64-<round> to a listener that takes each connection and never answers (RAIL8_FEED_TIMEOUT PT30S, the default);
# node-feed-waiting-c64-<round> to the healthy ClickHouse with BENCH_FEED_WAITING (2000000) rows of history waiting when the node
# starts, its record's feedDrainSeconds the time they took to ship (null: not within 5 minutes). RAIL8_FEED_CATCH_UP, when set,
# reaches the node. Then the median of each state's rounds is compared with the median of the off rounds in the band of
# check_regression.py (msg/s more than 20 % lower, p50 or p99 more than 50 % higher fails), each state's spread (highest minus lowest
# over the median) is printed, and a drain past 5 minutes fails.
# `access` (needs Postgres): the http `ack` at c=64 with admin requests sent beside it by two senders in a closed loop, in
# BENCH_ACCESS_ROUNDS (3) rounds, each round starting one state later: node-access-off-c64-<round> with none; for each caller of the
# access bench (whole, prefix-few, prefix-none, many-groups, at-limit: seeded with their roles, groups, teams and marks before the
# run) node-access-<caller>-c64-<round> alternating that caller's GET /admin/me and a refused POST /admin/me/logout, so both the
# reading and the changing statement run; node-access-counts-c64-<round> the whole caller's GET /admin/message-status-counts. Each
# state's median is compared with the off median in the band of check_regression.py, and an admin answer other than the expected
# fails. Then AccessBenchMain (BENCH_ACCESS_REQUESTS, 1000) measures each caller's authentication alone and 16 at once on two
# nodes, its pool wait and the bytes its statement returns, and a revoke on one node read on the other (bench/out/access.json).
# CORE-15b: BENCH_IO_DEVICE (unset) names the block device of Postgres' data directory as /proc/diskstats lists it (--io-device,
# the record's per-second `io` series); BENCH_PG_STATEMENTS=1 (unset/0: off) creates the pg_stat_statements extension in BENCH_DB
# before the run (the server must preload it, shared_preload_libraries; a refusal is printed and the run goes on, its record
# then says the statements are unknown). The summary adds the window's totals from the record's `db` series: commits/s and WAL
# syncs/s (the series summed, over scheduled / offered rate seconds) and the top statement by execution time; n/a when unknown.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${PGHOST:=localhost}" "${PGPORT:=5432}" "${PGUSER:=rail8}" "${PGPASSWORD:=rail8}" "${BENCH_DB:=rail8_bench}"
: "${BENCH_MESSAGES:=20000}" "${BENCH_WARMUP:=1000}" "${BENCH_CONCURRENCY:=64}" "${BENCH_SCENARIOS:=batched}"
export PGPASSWORD
commit="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
# a record names the commit it measured: a tree with changes (tracked or untracked, bench/out is ignored) is not that commit
if [[ -n "$(git status --porcelain 2>/dev/null)" ]]; then commit="$commit+dirty"; fi
ack_suffix=""
if [[ -n "${BENCH_COMMIT_DELAY:-}" ]]; then
  if ! [[ "$BENCH_COMMIT_DELAY" =~ ^[0-9]+$ ]] || (( BENCH_COMMIT_DELAY > 100000 )); then
    echo "BENCH_COMMIT_DELAY: a commit_delay in µs, 0 to 100000, was '$BENCH_COMMIT_DELAY'" >&2
    exit 2
  fi
  ack_suffix="-cd$BENCH_COMMIT_DELAY"
fi

open_scenario="${BENCH_OPEN_SCENARIO:-ack}"
case "$open_scenario" in
  ack|sync|at-most-once|echo) ;;
  *) echo "BENCH_OPEN_SCENARIO: unknown open-loop scenario '$open_scenario' (ack, sync, at-most-once, echo)" >&2
     exit 2 ;;
esac

needs_pg=0   # every scenario but clickhouse runs against Postgres
for scenario in $BENCH_SCENARIOS; do
  if [[ "$scenario" != clickhouse ]]; then needs_pg=1; fi
done
if (( needs_pg )) && ! psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d postgres -tAc "select 1 from pg_database where datname = '$BENCH_DB'" | grep -q 1; then
  psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d postgres -v ON_ERROR_STOP=1 -c "create database $BENCH_DB"
fi

./mvnw -B -ntp -q -pl :rail8-bench -am -DskipTests package
jar="$(ls bench/target/rail8-bench-*.jar | grep -v -E 'sources|javadoc' | head -1)"
cp="$jar:bench/target/lib/*"
mkdir -p bench/out

pg_admin() { # statement — one autocommit statement on the postgres database (ALTER SYSTEM refuses a transaction block)
  psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d postgres -v ON_ERROR_STOP=1 -tAc "$1"
}

reset_commit_delay() {
  pg_admin "alter system reset commit_delay" > /dev/null
  pg_admin "select pg_reload_conf()" > /dev/null
}

set_commit_delay() { # µs — in force for every later run of the script, reset when it exits; runs start once a new session sees it
  trap reset_commit_delay EXIT
  pg_admin "alter system set commit_delay = $1" > /dev/null
  pg_admin "select pg_reload_conf()" > /dev/null
  for _ in $(seq 50); do
    [[ "$(pg_admin "select setting from pg_settings where name = 'commit_delay'")" == "$1" ]] && return 0
    sleep 0.1
  done
  echo "commit_delay did not become $1 after pg_reload_conf()" >&2
  exit 4
}

clickhouse_run() { # CORE-2, in a subshell: its EXIT trap stops and removes the container (and its data) however the run ends
  local image="clickhouse/clickhouse-server:25.8.33.6" name="rail8-bench-clickhouse" port="${BENCH_CH_PORT:-18123}" password="rail8-bench"
  trap "docker rm -f -v $name > /dev/null" EXIT
  docker run -d --name "$name" -p "127.0.0.1:$port:8123" -e CLICKHOUSE_PASSWORD="$password" "$image" > /dev/null
  for _ in $(seq 120); do
    if curl -sf "http://127.0.0.1:$port/ping" > /dev/null; then break; fi
    sleep 0.5
  done
  curl -sf "http://127.0.0.1:$port/ping" > /dev/null || { echo "ClickHouse ($image) did not answer on port $port" >&2; exit 5; }
  # shellcheck disable=SC2086 # BENCH_CH_ARGS is a list of harness arguments, split on purpose
  java -Xmx2g -cp "$cp" dev.rail8.bench.ClickHouseCompressionMain --url "http://127.0.0.1:$port" --password "$password" --image "$image" \
    --out bench/out/clickhouse-compression.json --commit "$commit" ${BENCH_CH_ARGS:-} > bench/out/clickhouse-compression.log
  grep '^|' bench/out/clickhouse-compression.log
}

feed_run() { # the feed scenario, in a subshell: its EXIT trap stops ClickHouse and the silent listener however the run ends
  local image="clickhouse/clickhouse-server:25.8.33.6" name="rail8-bench-feed-clickhouse" port="${BENCH_CH_PORT:-18123}" password="rail8-bench"
  local silent refused silent_pid
  silent=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
  refused=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
  # takes every connection, reads what comes and never answers
  python3 -c 'import socket, sys, threading
s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(("127.0.0.1", int(sys.argv[1]))); s.listen(64)
def hold(c):
    while c.recv(65536): pass
while True: threading.Thread(target=hold, args=(s.accept()[0],), daemon=True).start()' "$silent" &
  silent_pid=$!
  trap "kill $silent_pid 2> /dev/null; docker rm -f -v $name > /dev/null 2>&1" EXIT
  docker run -d --name "$name" -p "127.0.0.1:$port:8123" -e CLICKHOUSE_DB=rail8 -e CLICKHOUSE_USER=rail8 -e CLICKHOUSE_PASSWORD="$password" \
    "$image" > /dev/null
  for _ in $(seq 120); do
    if curl -sf "http://127.0.0.1:$port/ping" > /dev/null; then break; fi
    sleep 0.5
  done
  curl -sf "http://127.0.0.1:$port/ping" > /dev/null || { echo "ClickHouse ($image) did not answer on port $port" >&2; exit 5; }
  local waiting="${BENCH_FEED_WAITING:-2000000}"
  unset RAIL8_CLICKHOUSE_URL BENCH_FEED_WAITING
  export RAIL8_CLICKHOUSE_USER=rail8 RAIL8_CLICKHOUSE_PASSWORD="$password"
  local rounds="${BENCH_FEED_ROUNDS:-3}" states=(off healthy refused silent waiting) round shift state
  # each run that ships starts from an empty history in ClickHouse, as it starts from empty tables in Postgres: rows left from the run
  # before would hold transaction ids above what the new run's feed shipped, which the feed takes for a database restored to an
  # earlier state and removes before it ships
  empty_history() {
    curl -sf -u "rail8:$password" "http://127.0.0.1:$port/" --data-binary 'drop database if exists rail8 sync' > /dev/null &&
      curl -sf -u "rail8:$password" "http://127.0.0.1:$port/" --data-binary 'create database rail8' > /dev/null ||
      { echo "ClickHouse on port $port did not empty the database rail8" >&2; exit 5; }
  }
  for round in $(seq "$rounds"); do
    for shift in 0 1 2 3 4; do
      state="${states[$(( (round - 1 + shift) % 5 ))]}"
      case "$state" in
        off) run_node "node-feed-off-c64-$round" --scenario ack --concurrency 64 ;;
        healthy) empty_history; RAIL8_CLICKHOUSE_URL="http://127.0.0.1:$port/rail8" run_node "node-feed-healthy-c64-$round" --scenario ack --concurrency 64 ;;
        refused) RAIL8_CLICKHOUSE_URL="http://127.0.0.1:$refused/rail8" run_node "node-feed-refused-c64-$round" --scenario ack --concurrency 64 ;;
        silent) RAIL8_CLICKHOUSE_URL="http://127.0.0.1:$silent/rail8" run_node "node-feed-silent-c64-$round" --scenario ack --concurrency 64 ;;
        waiting) empty_history; RAIL8_CLICKHOUSE_URL="http://127.0.0.1:$port/rail8" BENCH_FEED_WAITING="$waiting" \
          run_node "node-feed-waiting-c64-$round" --scenario ack --concurrency 64 ;;
      esac
    done
  done
  BENCH_FEED_ROUNDS="$rounds" python3 - <<'PY'
import json, os, statistics, sys
sys.path.insert(0, "bench")
from check_regression import THROUGHPUT_LIMIT, P99_LIMIT
rounds = range(1, int(os.environ["BENCH_FEED_ROUNDS"]) + 1)
runs = {s: [json.load(open(f"bench/out/node-feed-{s}-c64-{r}.json")) for r in rounds] for s in ("off", "healthy", "refused", "silent", "waiting")}
median = lambda state, m: statistics.median(run[m] for run in runs[state])
spread = lambda state, m: 100.0 * (max(run[m] for run in runs[state]) - min(run[m] for run in runs[state])) / median(state, m)
problems = []
for state in runs:
    print(f"node-feed-{state}-c64: median of {len(rounds)} msg/s {median(state, 'throughputPerSecond'):.0f} (spread {spread(state, 'throughputPerSecond'):.1f} %),"
          f" p50 {median(state, 'p50Ms'):.2f} ms (spread {spread(state, 'p50Ms'):.1f} %), p99 {median(state, 'p99Ms'):.2f} ms (spread {spread(state, 'p99Ms'):.1f} %)")
for state in ("healthy", "refused", "silent", "waiting"):
    drop = 100.0 * (median("off", "throughputPerSecond") - median(state, "throughputPerSecond")) / median("off", "throughputPerSecond")
    rises = {m: 100.0 * (median(state, m) - median("off", m)) / median("off", m) for m in ("p50Ms", "p99Ms")}
    print(f"node-feed-{state}-c64 against the feed off, medians: msg/s {-drop:+.1f} %, p50 {rises['p50Ms']:+.1f} %, p99 {rises['p99Ms']:+.1f} %")
    if drop > THROUGHPUT_LIMIT: problems.append(f"node-feed-{state}-c64: msg/s {drop:.1f} % below the feed off (limit {THROUGHPUT_LIMIT:.0f} %)")
    for m, rise in rises.items():
        if rise > P99_LIMIT: problems.append(f"node-feed-{state}-c64: {m} {rise:.1f} % above the feed off (limit {P99_LIMIT:.0f} %)")
for r, run in zip(rounds, runs["waiting"]):
    print(f"node-feed-waiting-c64-{r}: {run['feedWaiting']} rows waiting shipped in {run['feedDrainSeconds']} s")
    if run["feedDrainSeconds"] is None: problems.append(f"node-feed-waiting-c64-{r}: the waiting rows were not shipped within 5 minutes")
for p in problems: print(f"FEED GATE: {p}", file=sys.stderr)
sys.exit(1 if problems else 0)
PY
}

access_run() { # the access scenario: message throughput with admin requests beside it, then the access statement alone
  local rounds="${BENCH_ACCESS_ROUNDS:-3}" states=(off whole prefix-few prefix-none many-groups at-limit counts) round shift state
  for round in $(seq "$rounds"); do
    for shift in $(seq 0 $(( ${#states[@]} - 1 ))); do
      state="${states[$(( (round - 1 + shift) % ${#states[@]} ))]}"
      run_node "node-access-$state-c64-$round" --scenario ack --concurrency 64 --admin-load "$state"
    done
  done
  java -cp "$cp" dev.rail8.bench.AccessBenchMain --host "$PGHOST" --port "$PGPORT" --db "$BENCH_DB" --user "$PGUSER" --password "$PGPASSWORD" \
    --requests "${BENCH_ACCESS_REQUESTS:-1000}" --out bench/out/access.json --commit "$commit" > bench/out/access.log
  BENCH_ACCESS_ROUNDS="$rounds" python3 - <<'PY'
import json, os, statistics, sys
sys.path.insert(0, "bench")
from check_regression import THROUGHPUT_LIMIT, P99_LIMIT
rounds = range(1, int(os.environ["BENCH_ACCESS_ROUNDS"]) + 1)
states = ("off", "whole", "prefix-few", "prefix-none", "many-groups", "at-limit", "counts")
runs = {s: [json.load(open(f"bench/out/node-access-{s}-c64-{r}.json")) for r in rounds] for s in states}
median = lambda state, m: statistics.median(run[m] for run in runs[state])
problems = []
for state in states:
    admin = [run["admin"] for run in runs[state]]
    sent = "" if state == "off" else (f"; admin requests {sum(a['requests'] for a in admin)}, p50 {statistics.median(a['p50Ms'] for a in admin):.2f} ms,"
                                      f" p99 {statistics.median(a['p99Ms'] for a in admin):.2f} ms")
    print(f"node-access-{state}-c64: median of {len(rounds)} msg/s {median(state, 'throughputPerSecond'):.0f}, p50 {median(state, 'p50Ms'):.2f} ms,"
          f" p99 {median(state, 'p99Ms'):.2f} ms{sent}")
    for r, a in zip(rounds, admin):
        if a["unexpected"]: problems.append(f"node-access-{state}-c64-{r}: {a['unexpected']} admin answers not as expected ({a['firstUnexpected']})")
for state in states[1:]:
    drop = 100.0 * (median("off", "throughputPerSecond") - median(state, "throughputPerSecond")) / median("off", "throughputPerSecond")
    rises = {m: 100.0 * (median(state, m) - median("off", m)) / median("off", m) for m in ("p50Ms", "p99Ms")}
    print(f"node-access-{state}-c64 against no admin requests, medians: msg/s {-drop:+.1f} %, p50 {rises['p50Ms']:+.1f} %, p99 {rises['p99Ms']:+.1f} %")
    if drop > THROUGHPUT_LIMIT: problems.append(f"node-access-{state}-c64: msg/s {drop:.1f} % below no admin requests (limit {THROUGHPUT_LIMIT:.0f} %)")
    for m, rise in rises.items():
        if rise > P99_LIMIT: problems.append(f"node-access-{state}-c64: {m} {rise:.1f} % above no admin requests (limit {P99_LIMIT:.0f} %)")
for p in problems: print(f"ACCESS GATE: {p}", file=sys.stderr)
sys.exit(1 if problems else 0)
PY
}

pg_statements() { # BENCH_PG_STATEMENTS: the extension in BENCH_DB, where the node's statements run; a refusal keeps the run going
  if ! psql -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$BENCH_DB" -v ON_ERROR_STOP=1 -tAc "create extension if not exists pg_stat_statements" > /dev/null; then
    echo "BENCH_PG_STATEMENTS: pg_stat_statements could not be created in $BENCH_DB (the error above); the run goes on, its statements unknown" >&2
  fi
}

# an open-loop record's summary line (CORE-15), nothing for a closed-loop record
OPEN_SUMMARY='
import json, sys
j = json.load(open(sys.argv[1]))
o = j.get("open")
if o:
    na = lambda v: "n/a" if v is None else str(v).lower()
    ms = lambda v: "n/a" if v is None else "%.2f ms" % v
    cpu = ", ".join(k + " " + ("n/a" if v is None else "%.0f ms" % v) for k, v in o["cpuMs"].items())
    pct = "n/a" if o["backlogGrowthPercent"] is None else "%.2f %%" % o["backlogGrowthPercent"]
    why = "" if o["valid"] else " (" + "; ".join(o["invalidReasons"]) + ")"
    db = o.get("db")
    seconds = o["scheduled"] / o["offeredRate"]
    per_second = lambda v: "n/a" if v is None or None in v else "%.0f/s" % (sum(v) / seconds)
    top = lambda s: "n/a" if s is None else "none" if not s else "%.0f ms in %d calls: %s" % (s[0]["totalExecTimeMs"], s[0]["calls"],
          " ".join(s[0]["query"].split())[:100])
    dbs = "" if db is None else "; db over the window: commits {0}, wal syncs {1}, top statement {2}".format(per_second(db.get("xactCommit")),
          per_second(db.get("walSync")), top(db.get("statements")))
    print(("open loop: offered {offeredRate:.0f} msg/s, achieved {achievedRate:.1f} msg/s, sent {sent} of {scheduled} scheduled,"
           " accepted {accepted}, refused 503 {refused503}, refused {refused}, timeouts {timeouts}, errors {errors},"
           " clientSaturated {clientSaturated}, p50 {p50}, p99 {p99}, p99.9 {p999}, max {max}, receipts {receipts},"
           " backlog growth {backlogGrowth} ({pct}), cpu over the window: {cpu}; valid {ok}{why}; recording level {level_shown},"
           " settled {settled_shown}{dbs}").format(**o, dbs=dbs, p50=ms(o["p50Ms"]), p99=ms(o["p99Ms"]), p999=ms(o["p999Ms"]), max=ms(o["maxMs"]), pct=pct,
          cpu=cpu, ok=str(o["valid"]).lower(), why=why, level_shown=na(j.get("recordingLevel")), settled_shown=na(o.get("settled"))))
'

summary() { # name
  local open
  open="$(python3 -c "$OPEN_SUMMARY" "bench/out/$1.json")"
  if [[ -n "$open" ]]; then echo "$1: $open"; return; fi
  echo "$1: $(python3 -c "import json,sys; j=json.load(open('bench/out/$1.json')); print(f\"{j['throughputPerSecond']:.0f} msg/s, p50 {j['p50Ms']:.2f} ms, p95 {j['p95Ms']:.2f} ms, p99 {j['p99Ms']:.2f} ms, max {j['maxMs']:.1f} ms\" + (f\", overhead p50 {j['overheadP50Ms']:.2f} ms\" if 'overheadP50Ms' in j else '') + (f\", process cpu {j['processCpuMsPerMessage']:.3f} ms/msg\" if 'processCpuMsPerMessage' in j else '') + (f\", allocated {j['allocatedBytesPerMessage'] / 1024:.1f} KiB/msg\" if 'allocatedBytesPerMessage' in j else '') + (f\", commits {j['commitsPerMessage']:.2f}/msg\" if 'commitsPerMessage' in j else '') + (f\", refused {j['refused']} of {j['messages']}\" if 'refused' in j else '') + (f\", refused busy {j['refusedBusy']}, arrive busy {j['arriveBusy']}, both inputs {j['totalThroughputPerSecond']:.0f} msg/s\" if 'refusedBusy' in j else '') + (f\"; http beside it {j['http']['throughputPerSecond']:.0f} msg/s, p50 {j['http']['p50Ms']:.2f} ms, p99 {j['http']['p99Ms']:.2f} ms\" if 'http' in j else '') + (f\", warm-up failed {j['warmupFailed']}\" if 'warmupFailed' in j else ''))")"
}

run() { # name sync-commit
  java -cp "$cp" dev.rail8.bench.BenchMain --host "$PGHOST" --port "$PGPORT" --db "$BENCH_DB" --user "$PGUSER" --password "$PGPASSWORD" \
    --messages "$BENCH_MESSAGES" --warmup "$BENCH_WARMUP" --concurrency "$BENCH_CONCURRENCY" \
    --batch-size 100 --window-ms 10 --commit-concurrency 4 --sync-commit "$2" --name "$1" --out "bench/out/$1.json" --commit "$commit" \
    > "bench/out/$1.log"
  summary "$1"
}

run_node() { # name, then NodeBenchMain's own arguments (--scenario ...); a later --concurrency overrides BENCH_CONCURRENCY
  # refusals_ok=1 (the cpu scenario) lets an exit 3 stand when the record counts no error, only refusals (header, FIX-113)
  local name="$1"; shift
  local code=0
  java -cp "$cp" dev.rail8.bench.NodeBenchMain --host "$PGHOST" --port "$PGPORT" --db "$BENCH_DB" --user "$PGUSER" --password "$PGPASSWORD" \
    --messages "$BENCH_MESSAGES" --warmup "$BENCH_WARMUP" --concurrency "$BENCH_CONCURRENCY" \
    --name "$name" --out "bench/out/$name.json" --commit "$commit" "$@" > "bench/out/$name.log" || code=$?
  if (( code != 0 )); then
    local errors=""
    if (( code == 3 )) && [[ "${refusals_ok:-0}" == 1 ]]; then
      errors="$(python3 -c "import json; print(json.load(open('bench/out/$name.json'))['errors'])" || true)"
    fi
    if [[ "$errors" != 0 ]]; then
      echo "$name: NodeBenchMain exited $code (errors in its record: ${errors:-not checked}; bench/out/$name.log)" >&2
      exit "$code"
    fi
  fi
  summary "$name"
}

for scenario in $BENCH_SCENARIOS; do
  case "$scenario" in
    batched)
      run batched-persistence-sync on
      run batched-persistence-async off ;;
    sync)
      for recording in keep metadata-only; do run_node "node-sync-$recording" --scenario sync --recording "$recording"; done ;;
    at-most-once)
      for recording in keep metadata-only; do
        refusals_ok=1 run_node "node-at-most-once-$recording" --scenario at-most-once --recording "$recording"
      done ;;
    ack)
      if [[ -n "$ack_suffix" ]]; then set_commit_delay "$BENCH_COMMIT_DELAY"; fi
      for c in 1 8 64; do run_node "node-ack-c$c$ack_suffix" --scenario ack --concurrency "$c"; done ;;
    exclusive)
      run_node node-exclusive-c64 --scenario exclusive --concurrency 64
      run_node node-exclusive-mixed-c64 --scenario exclusive-mixed --concurrency 64
      run_node node-exclusive-fenced-c64 --scenario exclusive-fenced --concurrency 64 ;;
    worker)
      for step in passthrough xslt mapping; do
        for recording in keep metadata-only; do run_node "node-worker-$step-$recording" --scenario worker --step "$step" --recording "$recording"; done
      done ;;
    cpu)
      for round in $(seq "${BENCH_CPU_ROUNDS:-3}"); do
        for step in passthrough xslt; do
          for c in 1 64; do
            for sampling in off PT0.004S PT0.002S; do
              refusals_ok=1 run_node "node-cpu-$step-c$c-${sampling,,}-r$round" --scenario sync --step "$step" --concurrency "$c" --cpu-sampling "$sampling"
            done
          done
        done
      done ;;
    clickhouse)
      (clickhouse_run) ;;
    feed)
      (feed_run) ;;
    access)
      access_run ;;
    open)
      open_args=(--scenario "$open_scenario" --rate "${BENCH_RATE:-5000}")
      if [[ -n "${BENCH_RAMP:-}" ]]; then open_args+=(--ramp "$BENCH_RAMP"); fi
      if [[ -n "${BENCH_WINDOW:-}" ]]; then open_args+=(--window "$BENCH_WINDOW"); fi
      if [[ -n "${BENCH_PG_CPU:-}" ]]; then open_args+=(--pg-cpu-source "$BENCH_PG_CPU"); fi
      if [[ -n "${BENCH_IO_DEVICE:-}" ]]; then open_args+=(--io-device "$BENCH_IO_DEVICE"); fi
      if [[ "${BENCH_PG_STATEMENTS:-0}" != 0 ]]; then pg_statements; fi
      if [[ -n "${BENCH_RECORDING_LEVEL:-}" ]]; then open_args+=(--recording-level "$BENCH_RECORDING_LEVEL"); fi
      if [[ -n "${BENCH_MAX_IN_FLIGHT:-}" ]]; then open_args+=(--max-in-flight "$BENCH_MAX_IN_FLIGHT"); fi
      run_node "node-open-$open_scenario-r${BENCH_RATE:-5000}${BENCH_RECORDING_LEVEL:+-$BENCH_RECORDING_LEVEL}" "${open_args[@]}" ;;
    *)
      echo "BENCH_SCENARIOS: unknown scenario '$scenario' (batched, sync, ack, exclusive, worker, at-most-once, cpu, clickhouse, feed, access, open)" >&2
      exit 2 ;;
  esac
done

python3 bench/check_regression.py --results bench/RESULTS.md --out bench/out
