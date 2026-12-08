# Bench results — Phase 2 (P2-08), Phase 1 (gate P1-10, P1-01, P1-02) and Phase 0 (gate, spikes, baselines)

## What the step-path write costs a message — Postgres 18.6, cloud VM, 4 vCPU @ 2.30 GHz

Date 2026-12-08. `main` at 5bfe6f4 (a step's row names it by its path of ids, `step_path`) against e692a78, the commit before
(its names, `step_name`). The gate: throughput and latency of messages at least as good as before.

Machine: the session's cloud VM, KVM, 4 vCPU Intel Xeon @ 2.30 GHz, 15.7 GB, kernel 6.18.44-fc-v1362, Docker 29.9.3. Postgres:
the image `postgres:18.6` with its own settings (`shared_buffers` 128 MB, synchronous commits, `fsync` on), a container of
its own; the node bench ran against it on the host network, not a native Postgres. Java 25.0.5.1. Nothing else ran during a run.

### pgbench: healthy intake, charged, alternating

`python3 bench/step_path_bench.py 8 100000`: per shape, two empty databases (V49 and V50, the only difference in
`deploy/postgres`), eight rounds of 100 000 messages a side with the first side alternating, each run after a checkpoint,
one client, the method of counts_bench.py (each side's vacuums charged to its own run). A transaction writes 100 messages
(one row per step into `messages`, a key each into `message_keys`). Old names: `ingress`, `transform`, `deliver` (bench);
`ingress`, `validate`, `extractKey`, `route`, `xslt`, `to` (invoice); `ingress`, `to`, `to2` … `to10` (ten `to`; names
must be unique, so the old side's are 2 to 4 bytes). New paths: `''` for the arrival, then a 6-character id.

| shape | msg/s charged, median old / new | new against old, median of 8 paired rounds (range) | runs alone | latency of a transaction | WAL B/msg, median old / new (paired difference, range) |
|---|---|---|---|---|---|
| bench, 3 steps | 8 283 / 7 746 | −1.3 % (−11.0 to +14.5) | +3.9 % | −3.8 % | 5 087 / 5 047 (−42 B, −72 to −31) |
| invoice, 6 steps | 4 880 / 5 037 | +1.4 % (−10.1 to +6.0) | +3.1 % | −3.0 % | 11 337 / 11 312 (−28 B, −139 to +36) |
| ten `to`, 11 steps (reported) | 2 948 / 2 980 | +1.3 % (−4.0 to +8.8) | +3.6 % | −3.5 % | 20 485 / 20 621 (+137 B, −332 to +188) |

The rate and WAL a message fall and rise over the rounds as each database grows; the paired difference of a round is what is
judged. The bench shape writes 31 to 72 B less a message in every round; the invoice shape's median is 28 B less; the ten
`to` shape's is 137 B (0.7 %) more, the shape the design expected to cost, with its sign changing across rounds.

Verdict against the gate (at least as good). Not every median is above zero: the bench shape's paired median is −1.3 % in
msg/s (8 283 against 7 746 by the side medians), the ten `to` shape writes 137 B (0.7 %) more a message, and `ack` is −0.6 %
in msg/s with a p99 14 % higher. Each lies inside the paired rounds' own range (−11 to +14 %, −332 to +188 B, −4 to +10 %,
−11 to +14 %), and the same measurements give the opposite sign in the other shapes and in the runs alone (+3 to +4 %); no
difference larger than the noise was seen, and none can be told apart from it with these rounds. The one effect the
design predicts, a few bytes more a row for a 2- or 3-character type, shows only in the ten `to` shape.

### The node bench: `NodeBenchMain`, http `sync` and `ack`, c=64

Each commit built with `mvn -pl :rail8-bench -am package` in its own worktree, 20 000 messages after 1 000 of warm-up,
`--recording keep`, one database a side, a checkpoint before each run, the first side alternating. `sync`: 12 rounds, `ack`: 5.

| scenario | msg/s median old / new | new against old, median of paired rounds (range) | p50 ms old / new | p99 ms old / new |
|---|---|---|---|---|
| sync | 1 795 / 1 854 | +2.6 % (−17.7 to +18.0), new ahead in 8 of 12 | 33.6 / 33.4 | 62.0 / 58.6 |
| ack | 2 470 / 2 396 | −0.6 % (−4.0 to +9.7) | 25.1 / 25.2 | 50.4 / 57.6 |

The WAL of a node run, from the server's position before to after (warm-up included, whatever else wrote), was 3 430 / 3 322
B/msg old / new for sync and 4 065 / 4 065 for ack.

Reading. The five-round `sync` set alone had the new side's median 8 % below (1 670 against 1 817 msg/s) with a paired median of
+2.2 %; seven more rounds put both at +2 to +3 %. A run's spread is about ±18 %, far above any difference found. `ack` p99 is 14 %
higher at the median of five, with the paired range −11 to +14 %. Neither the invoice nor the ten `to` shape was run through the node
(its flows are the bench's).

## The feed of message history to ClickHouse, with the undo, the repairs, refused rows and multi-body sends — PostgreSQL 16.15 native, cloud VM, 4 vCPU

Date 2026-12-08, the feed's step that undoes a changed history (commit 13e13ae with a clean tree for five rounds, d3af67f for three).
The same scenario and states as below. Each run that ships now starts from an empty database in ClickHouse, as it starts from empty
tables in Postgres: otherwise the rows left from the run before hold transaction ids above what the new run's feed shipped, and the
feed rightly takes them for a database restored to an earlier state and removes them first. Five rounds, as the three below were
noisier on this machine than earlier runs (its load average was 2.4 at rest):

```sh
BENCH_FEED_ROUNDS=5 BENCH_MACHINE="cloud session, 4 vCPU" BENCH_SCENARIOS=feed bench/run.sh
```

| state | msg/s, median (spread) | p50 ms, median (spread) | p99 ms, median (spread) | against off: msg/s / p50 / p99 |
|---|---|---|---|---|
| off | 2 490 (25.2 %) | 24.68 (27.1 %) | 54.42 (27.2 %) | |
| healthy | 2 248 (8.1 %) | 26.56 (8.1 %) | 61.35 (12.6 %) | −9.7 % / +7.6 % / +12.7 % |
| refused | 2 255 (19.9 %) | 26.64 (15.3 %) | 61.17 (24.0 %) | −9.4 % / +7.9 % / +12.4 % |
| silent | 2 269 (14.1 %) | 25.81 (17.9 %) | 64.16 (9.9 %) | −8.9 % / +4.6 % / +17.9 % |
| 2 M waiting | 2 171 (32.7 %) | 27.28 (25.0 %) | 66.51 (58.2 %) | −12.8 % / +10.5 % / +22.2 % |

The 2 000 000 waiting rows shipped in 199.3 s in each round. Every state is within the gate. The healthy, refused and silent states
lie within 1 % of each other, though refused and silent never ship a row; their distance from off is the off rounds' spread (2 123
to 2 752 msg/s), not the feed. In absolute terms each state is where the runs below put it: healthy 2 248 msg/s against 2 250 and
2 140. The three rounds before, on the same code but for the review's fixes, which change no step of a round that ships:

| state | msg/s, median (spread) | p50 ms, median (spread) | p99 ms, median (spread) | against off: msg/s / p50 / p99 |
|---|---|---|---|---|
| off | 2 401 (3.4 %) | 25.23 (4.9 %) | 58.38 (3.6 %) | |
| healthy | 2 198 (14.3 %) | 27.01 (10.5 %) | 63.38 (29.4 %) | −8.5 % / +7.1 % / +8.6 % |
| refused | 2 005 (21.0 %) | 28.54 (16.3 %) | 76.44 (24.5 %) | −16.5 % / +13.1 % / +30.9 % |
| silent | 1 944 (34.8 %) | 30.76 (26.1 %) | 75.24 (32.5 %) | −19.0 % / +21.9 % / +28.9 % |
| 2 M waiting | 1 973 (23.0 %) | 30.93 (29.4 %) | 80.66 (32.7 %) | −17.8 % / +22.6 % / +38.2 % |

Their rounds ranged from 1 874 to 2 552 msg/s within one state (silent), wider than any difference between states.

## The feed of message history to ClickHouse, rerun with the feed's second index — PostgreSQL 16.15 native, cloud VM, 4 vCPU

Date 2026-12-08, commit 6536cad with a clean tree. The feed now also builds `messages_untxed`, a partial index over the key of
the rows without `tx`, which every insert checks the condition of. The same scenario and command as below, on Postgres 16.15
(17 was not installable on this machine):

| state | msg/s, median (spread) | p50 ms, median (spread) | p99 ms, median (spread) | against off: msg/s / p50 / p99 |
|---|---|---|---|---|
| off | 2 199 (11.6 %) | 27.57 (11.8 %) | 60.08 (17.6 %) | |
| healthy | 2 140 (2.4 %) | 28.08 (3.6 %) | 68.79 (5.0 %) | −2.7 % / +1.9 % / +14.5 % |
| refused | 2 150 (11.1 %) | 28.30 (11.9 %) | 62.15 (17.2 %) | −2.2 % / +2.6 % / +3.4 % |
| silent | 2 082 (3.2 %) | 29.08 (3.0 %) | 66.64 (5.7 %) | −5.3 % / +5.5 % / +10.9 % |
| 2 M waiting | 2 015 (15.8 %) | 28.23 (18.7 %) | 68.98 (17.2 %) | −8.4 % / +2.4 % / +14.8 % |

The 2 000 000 waiting rows shipped in 199.3 to 200.4 s. Every state is within the gate. The bench's database is kept from run to
run, so once a feed has run the off runs too have both of the feed's indexes: this table does not show what the index costs an
insert. That was measured on its own: the http `ack` at c=64 with the feed off, `messages_untxed` present against dropped
(`messages_tx` present in both), eight rounds alternating which went first.

| `messages_untxed` | msg/s, median (spread) | p50 ms, median (spread) | p99 ms, median (spread) |
|---|---|---|---|
| dropped | 2 141 (27.2 %) | 28.25 (38.0 %) | 63.38 (20.1 %) |
| present | 2 162 (26.4 %) | 27.75 (23.4 %) | 67.47 (73.0 %) |

Present against dropped: msg/s +1.0 %, p50 −1.8 %, p99 +6.5 %. Round by round the index came out ahead on p99 in four rounds of
eight and on msg/s in five, and one round slowed both states alike (1 643 and 1 722 msg/s): no cost shows above the noise. The
rows a node inserts carry `tx`, so none of them enters the index; an insert only evaluates its condition.

## The feed of message history to ClickHouse: the node bench's feed scenario — PostgreSQL 17.12 native, cloud VM, 4 vCPU

Date 2026-12-08, commit 7fa230e with a clean tree. The http `ack` at c=64, 20 000 messages after 1 000 warm-up, its node's feed
in five states: off (no ClickHouse); healthy (clickhouse/clickhouse-server:25.8.33.6 in Docker on the same machine); refused (a
port nothing listens on); silent (a listener that takes each connection and never answers); waiting (healthy, with 2 000 000
rows of history written before the node starts). Three rounds, each starting one state later, so no state always runs first;
each state is judged by the median of its rounds against the median of the off rounds. The catch-up rate is the default,
10 000 rows a second. ClickHouse shares the 4 vCPU with the node and Postgres, so part of what the waiting state costs is the
two sharing a machine, not the feed.

```sh
BENCH_MACHINE="cloud session, 4 vCPU" BENCH_SCENARIOS=feed bench/run.sh
```

| state | msg/s, median (spread) | p50 ms, median (spread) | p99 ms, median (spread) | against off: msg/s / p50 / p99 |
|---|---|---|---|---|
| off | 2 245 (6.7 %) | 26.89 (4.8 %) | 62.76 (17.7 %) | |
| healthy | 2 250 (4.4 %) | 26.96 (1.8 %) | 61.86 (13.6 %) | +0.2 % / +0.2 % / −1.4 % |
| refused | 2 256 (15.7 %) | 26.60 (16.2 %) | 63.07 (15.9 %) | +0.5 % / −1.1 % / +0.5 % |
| silent | 2 223 (11.1 %) | 27.17 (10.0 %) | 60.39 (18.4 %) | −1.0 % / +1.0 % / −3.8 % |
| 2 M waiting | 2 151 (5.9 %) | 27.71 (6.7 %) | 68.07 (6.0 %) | −4.2 % / +3.0 % / +8.5 % |

The spread is the highest minus the lowest of a state's three rounds over its median. The 2 000 000 waiting rows shipped in
199.3 s in each round; the measured window (about 9 s) lies inside that drain. The waiting runs' slowest message took 312, 92
and 450 ms (off: 84 to 92 ms).

Before the catch-up rate, the feed shipped a backlog as fast as it could read it: 2 000 000 rows in 48 to 51 s, and the waiting
state ran 17.5 to 25.7 % below off in msg/s, its p99 28 to 39 % above, over the gate's 20 %. Three alternating rounds of off and
waiting at other rates, the round's own time not yet taken off the pause: 40 000 rows a second drained in 93 s, 20 000 in 140 s,
10 000 in 241 s; with it taken off, 20 000 drained in 100 s at −17.5 % msg/s (median of three), and 10 000 in 199 s at −4.8 %.

## An input that receives on one node at a time: the node bench's exclusive scenarios — PostgreSQL 17.12 native, cloud VM, 4 vCPU @ 2.10 GHz

Date 2026-12-05, commit e2388ac with a clean tree, two rounds one after the other. The bench's own adapter `feed` is an
input of mode CONNECTION, built into the bench with no plugin: its one input pushes 132 B messages at least once as fast as
the flow takes them, each from its own virtual thread, and a message refused BUSY is pushed again until it is accepted. Its
latency runs from the first arrival to the accept after the commit, as the http input's 202 does. The http rows `ack-c64`
are the reference of an input that listens on every node, measured in the same rounds.

- `exclusive`: the feed input alone, 20 000 messages, 64 at a time.
- `exclusive-mixed`: the feed input beside the http input, 10 000 messages and 32 at a time each, at once.
- `exclusive-fenced`: as `exclusive-mixed`, with a node lease of 1 s renewed every 250 ms. A third into the feed's messages
  the bench holds the node's own `nodes` row for 3 s, so the renewal waits and the node's fence closes: the feed input's
  members are refused BUSY while the http input's messages save. A run whose fence refused no arrival and no delivery exits 3.

Machine: the session's cloud VM, KVM, 4 vCPU Intel Xeon @ 2.10 GHz, kernel 6.18.44-fc-v1252, Java 25.0.5.1. PostgreSQL
17.12: the binaries of the image `postgres:17` run on the host, not in a container, data on vda; `shared_buffers` 1 GB,
`max_connections` 300, fsync, full_page_writes and synchronous_commit on, `wal_sync_method` fdatasync, `commit_delay` 0. One
node in the bench process, pool 21 (5 intake), recording level all, 1 000 warm-up messages an input. Nothing else ran.

```sh
BENCH_MACHINE="cloud VM, 4 vCPU @ 2.10 GHz" BENCH_SCENARIOS="ack exclusive" bench/run.sh     # round 1
BENCH_MACHINE="cloud VM, 4 vCPU @ 2.10 GHz" BENCH_SCENARIOS="exclusive ack" bench/run.sh     # round 2
```

Every run settled and exited 0, with no failed message. CPU and allocation are the whole bench process; commits and WAL
syncs are the run's database's, per message of both inputs.

| run, round | msg/s | p50 / p95 / p99 ms | CPU ms/msg | heap KiB/msg | commits/msg | WAL syncs/msg | refused BUSY (deliveries / arrivals) |
|---|---|---|---|---|---|---|---|
| http `ack-c64`, 1 | 2 179 | 27.7 / 49.8 / 64.1 | 1.09 | 88 | 2.48 | 0.70 | |
| http `ack-c64`, 2 | 2 213 | 27.1 / 49.7 / 61.3 | 1.11 | 89 | 2.47 | 0.70 | |
| feed alone, 1 | 2 077 | 31.1 / 46.4 / 56.9 | 1.08 | 79 | 2.44 | 0.68 | 0 / 0 |
| feed alone, 2 | 2 476 | 25.3 / 42.0 / 51.0 | 0.96 | 82 | 2.43 | 0.67 | 0 / 0 |
| feed beside http, 1 | 1 282 | 24.3 / 40.6 / 45.9 | 1.08 | 91 | 2.35 | 0.61 | 0 / 0 |
| feed beside http, 2 | 1 252 | 24.5 / 41.5 / 51.3 | 1.10 | 99 | 2.34 | 0.60 | 0 / 0 |
| feed beside http, fenced, 1 | 912 | 25.4 / 45.2 / 57.0 (max 2 822) | 1.28 | 83 | 2.54 | 0.64 | 12 / 62 112 |
| feed beside http, fenced, 2 | 974 | 23.1 / 43.2 / 51.5 (max 2 765) | 1.16 | 90 | 2.55 | 0.64 | 32 / 61 022 |

The http input beside the feed input in the same runs:

| run, round | http msg/s | p50 / p95 / p99 ms | both inputs msg/s |
|---|---|---|---|
| beside, 1 | 1 068 | 27.8 / 53.4 / 69.5 | 2 136 |
| beside, 2 | 1 070 | 27.9 / 52.4 / 68.5 | 2 139 |
| beside, fenced, 1 | 1 261 | 19.1 / 59.0 / 73.6 | 1 824 |
| beside, fenced, 2 | 1 382 | 18.3 / 51.4 / 64.2 | 1 948 |

The feed input alone costs what the http input does: the same commits per message and, within the spread of the two
rounds, the same rate and latency. Beside each other the two inputs share the node's rate. In the fenced runs the feed's
messages that arrived while the fence was closed waited the fence out (the max of about 2.8 s), a delivery already past the
gate was refused BUSY at the last check before its save and pushed again, and saved nothing (the bench's integration test
counts exactly one saved message for each one pushed); the http
input went on saving through the stall.

## Inputs in rounds: the Postgres cost of 100 inputs at `every: 1s` on 3 nodes — Postgres 18.6, cloud VM, 4 vCPU @ 2.10 GHz

Date 2026-12-04, commit 4b8bfab plus the bench itself. `RoundsCostMain` against the image `postgres:18.6` in Docker on the
same host, with the image's settings (`shared_buffers` 128 MB, `synchronous_commit` on). Three nodes join, each with its own
membership connection, and share one pool of 12 connections that prepares each statement once per connection, as the
node's does. 100 places in rounds are deployed with `every: 1s`. At each slot every node sends the one tick a node's queue
sends when its places come due, claiming all 100, and releases each round it was granted at once, as a round that found
nothing does. Renewals of the leases are left out: they cost the same with no input. 10 s warm-up, then 60 s measured;
Postgres's CPU is `docker stats` every 5 s.

```sh
docker run -d --name rounds-bench-pg -e POSTGRES_USER=rail8 -e POSTGRES_PASSWORD=rail8 -e POSTGRES_DB=rail8_bench_rounds \
  -p 55432:5432 postgres:18.6
mvn -pl bench -am package -DskipTests
java -cp "bench/target/rail8-bench-0.1.0-SNAPSHOT.jar:bench/target/lib/*" dev.rail8.bench.RoundsCostMain --port 55432
```

| per second | run 1 | run 2 |
|---|---|---|
| rounds granted | 100 | 100 |
| ticks (one per node) | 3 | 3 |
| tick latency p50 / p99 / max | 5.3 / 17.8 / 21.3 ms | 5.3 / 13.1 / 26.8 ms |
| releases | 100 | 100 |
| release latency p50 / p99 / max | 0.69 / 1.58 / 15.6 ms | 0.64 / 1.49 / 8.7 ms |
| commits | 103 | 101 |
| updates of `inputs` rows (HOT) | 200 (200) | 198 (198) |
| WAL | 46.8 KB | 44.6 KB |
| Postgres CPU, of one core | 2.0–4.5 % | 1.7–4.0 % |

Every slot ran each of the 100 rounds once. Each round costs one grant and one release, two HOT updates of its row, and
the three ticks a slot are one transaction each. A message adds no statement.

## The counts by status at the new address, and what V37 costs intake — quickstart's Postgres 18.6, cloud VM, 4 vCPU @ 2.30 GHz

Date 2026-11-30. The bench of the first build step of the counts by status: `bench/counts_bench.py`, which measures the
statement of `GET /admin/message-status-counts` (`PgMessageList.counts`) and V37 on the quickstart's Postgres. The numbers
below are one full run at commit e014f76 with a clean tree, and the intake against main run again at commit 4585ecb, whose
method charges each database's autovacuum to its own run. An earlier full run of the same harness, before the copy for the
intake beside counts and the autovacuum after retention were added, is quoted where it differs.

Machine: the session's cloud VM, KVM, 4 vCPU Intel Xeon @ 2.30 GHz, 15.7 GB, no swap, kernel 6.18.44-fc-v880, Docker 29.9.3.
Postgres: the image `postgres:18.6` (sha256:e3d24f69…, pulled through Google's mirror of Docker Hub, the same digest), on a
volume of its own on the host's disk, with the image's settings: `shared_buffers` 128 MB, `work_mem` 4 MB,
`max_parallel_workers_per_gather` 2, `max_wal_size` 1 GB, `synchronous_commit` on, `fsync` and `full_page_writes` on,
`/dev/shm` 64 MB as Docker gives it, autovacuum as shipped. The bench's sessions set `jit` off, as the node's do. Nothing else
ran on the host during the run.

Command, from the repository root (Docker only; about 75 minutes):

```sh
python3 bench/counts_bench.py            # every phase; --check: the load and the three bounded counts only
```

The data: 2.5 million messages, three rows each (7 505 000 rows with the retries), a million in the hour 10:00–11:00 of
2026-11-23 and 1.5 million over the six days before; twenty flows; a key `order` per message and the key `tenant` = `big`
on 500 000 of the hour's messages; healthy sets of 1 000 parked (with a failed step), 750 in the work queue (the hour's
newest), 2 552 cancels (52 of no message), and 11 000 failed or retried rows (2 500 messages whose last step failed, 2 500
retried once after a failed step, the parked ones). It is loaded at V36 in chunks of 250 000 messages in arrival order;
then autovacuum is waited for (no vacuum or analyze by hand), V37 is applied, and autovacuum is waited for again.

### The gate: the three bounded counts, each under 1 s

Each case is run as the node runs it: one transaction with READ COMMITTED, `statement_timeout` 5 s and `plan_cache_mode`
force_custom_plan. One warm run, then three; the median is the gate's number. The time is psql's, of the statement alone.

| count of the hour of a million, healthy sets | median (three runs) | the earlier run | answer: read / failed / running / cancelled |
|---|---|---|---|
| no other condition | **275 ms** (340 / 275 / 208) | 219 ms | 1 000 000 / 1 400 / 750 / 1 000 |
| one flow of twenty | **115 ms** (115 / 121 / 97) | 84 ms | 50 000 / 0 / 38 / 0 |
| a key one message carries | **17.6 ms** (12.7 / 17.6 / 24.0) | 11.8 ms | 1 / 0 / 0 / 0 |

All three are under a second: the gate passes. Every count of the hour came from the index alone, with no heap fetch.
The one flow's count ran with its two parallel workers; it was not timed with none.
`--check` runs this part as the standing regression check: it exits 1 when one of the three is a second or more, or when
Postgres ends one.

### The gate: healthy committed intake at V37 against main

Two empty databases, `healthy_main` migrated to V36 (main's schema at f8ca5eeac: V37 is the only difference in
`deploy/postgres`) and `healthy_v37` to V37, written by pgbench in turn, the first of each round alternating. Before each
run: a checkpoint, and nothing vacuumed or due in either database. One client, synchronous commits. A transaction writes
100 messages as the recorder's batch does: three rows each into `messages` with the recorder's columns and
`on conflict do nothing`, and a key each into `message_keys`. Ids are random UUIDs, as the node's, and 1 % of the last
steps fail. A round is 200 000 messages a side, with each table's autovacuum on as shipped.

After its run, a side waits until no vacuum or analyze runs in its database and none of its tables is due by Postgres 18's
rules. The time a vacuum ran in that wait is added to the run's own time: the **charged** rate. So the vacuums a side's
writes make due are paid by that side, whichever round they land in. Every run of both sides was followed by such a
vacuum. WAL is the server's
`pg_current_wal_lsn` from the run's start to the end of that wait, with full-page images. The healthy databases are
dropped before the storm.

| | main msg/s, median | V37 msg/s, median | V37 against main, median of the ten paired rounds (range) | WAL B/msg, median main / V37 |
|---|---|---|---|---|
| healthy, charged | 6 781 | 6 778 | **+0.1 %** (−7.3 % to +8.2 %) | 9 332 / 9 332 |
| healthy, the runs alone | 9 525 | 9 690 | +1.8 % (−2.9 % to +8.6 %) | |
| healthy, the method before (run at e014f76) | 8 290 | 8 353 | +3.6 % (−12.6 % to +29.9 %) | 9 362 / 9 186 |
| healthy, the method before, the earlier run | 8 963 | 8 787 | +3.7 % (−27.9 % to +11.3 %) | 9 473 / 9 083 |

V37 is not below main at the median: the gate (no more than 5 % below) passes. It passes by both methods and in all three runs.

### Reported: a storm of retries against main

The same, with every row at attempt 2, so each enters `messages_attempts`. The cost is the time a message takes: main's
rate over V37's, less 1.

| | main msg/s, median | V37 msg/s, median | V37's cost against main, median of ten paired rounds | rate change (range) | WAL B/msg, median main / V37 |
|---|---|---|---|---|---|
| storm, charged | 6 820 | 6 588 | **+3.0 %** | −2.9 % (−7.0 % to +2.8 %) | 9 048 / 9 884 |
| storm, the runs alone | 9 603 | 9 281 | +5.7 % | −5.4 % (−9.6 % to +3.9 %) | |
| storm, the method before (run at e014f76) | 8 056 | 7 762 | +9.1 % | −8.3 % (−15.3 % to +7.8 %) | 9 068 / 9 537 |
| storm, the method before, the earlier run | 9 402 | 9 019 | +7.8 % | −7.2 % (−12.7 % to +8.5 %) | 8 809 / 9 415 |

Every measurement is below the 10 % at which the design returns to the owner-proxy. The charged cost is +3.0 %. The
method before measured +9.1 %, 0.9 points below the line.

The rounds at 4585ecb (msg/s charged; the change is V37's charged rate against main's; the vacuum after is the seconds a
vacuum ran in the side's wait; autovacuums are those of the side's tables that ended within its run):

| round, first | healthy main / V37 | change | vacuum s after | autovacuums | storm main / V37 | change | vacuum s after | autovacuums |
|---|---|---|---|---|---|---|---|---|
| 1, main | 8 571 / 9 275 | +8.2 % | 7.9 / 7.4 | 0 / 0 | 9 783 / 9 454 | −3.4 % | 7.3 / 7.2 | 0 / 1 |
| 2, V37 | 9 115 / 8 454 | −7.3 % | 6.6 / 7.9 | 2 / 0 | 8 659 / 8 217 | −5.1 % | 7.8 / 8.0 | 0 / 0 |
| 3, main | 7 929 / 7 908 | −0.3 % | 8.4 / 8.4 | 0 / 0 | 7 690 / 7 174 | −6.7 % | 8.4 / 8.5 | 0 / 0 |
| 4, V37 | 6 958 / 7 149 | +2.8 % | 8.8 / 8.5 | 0 / 0 | 7 396 / 7 111 | −3.9 % | 8.4 / 7.8 | 0 / 0 |
| 5, main | 6 871 / 6 899 | +0.4 % | 8.5 / 9.0 | 0 / 0 | 7 189 / 6 684 | −7.0 % | 8.5 / 8.5 | 0 / 0 |
| 6, V37 | 6 692 / 6 656 | −0.5 % | 8.5 / 8.7 | 0 / 0 | 6 451 / 6 491 | +0.6 % | 8.5 / 9.1 | 0 / 0 |
| 7, main | 6 113 / 6 432 | +5.2 % | 9.5 / 9.1 | 0 / 0 | 6 235 / 6 101 | −2.2 % | 9.2 / 8.6 | 0 / 0 |
| 8, V37 | 5 842 / 6 225 | +6.6 % | 9.5 / 9.1 | 0 / 0 | 5 833 / 5 694 | −2.4 % | 9.0 / 9.8 | 0 / 0 |
| 9, main | 6 143 / 6 073 | −1.1 % | 9.1 / 9.0 | 0 / 0 | 5 621 / 5 638 | +0.3 % | 9.1 / 9.1 | 0 / 0 |
| 10, V37 | 5 735 / 5 685 | −0.9 % | 9.0 / 9.6 | 0 / 0 | 5 765 / 5 926 | +2.8 % | 9.2 / 8.5 | 0 / 0 |

Reading.
- With the method before, a database's tables were vacuumed during whichever run followed, often the other side's. That
  side was the slower one of the round in 13 of the 16 rounds in which only one side had a vacuum, and the rounds spread
  from −13 % to +30 %. Now each side waits out its own vacuums, 7 to 10 s a run on both sides, and an autovacuum ended
  within a run in 2 of the 40 runs. The healthy rounds spread from −7 % to +8 %; nine of the ten storm rounds lie between
  −7 % and +1 %.
- The rate falls as the tables grow, from about 9 000 to 5 700 msg/s charged over the ten rounds. WAL per message rises
  with it, since each run starts after a checkpoint and the first change to a page writes its full image.
- Healthy intake writes the same WAL a message on both sides: `messages_attempts` takes no row. In the storm, V37 writes
  9 % more WAL a message (9 884 against 9 048 B), the index's entries and their pages.
- The median of the paired rounds is what the gate judges.

### Reported: every other count

The same transaction and runs as the gate. The plan columns are of one `EXPLAIN (ANALYZE, BUFFERS)` after the timed runs,
with no statement timeout; its time carries the timing overhead of ANALYZE. Every plan is in
[RESULTS-counts-plans.txt](RESULTS-counts-plans.txt).

| case | median ms (three runs) | shared hit / read | heap fetches | temp blocks read / written | workers launched of planned | EXPLAIN ms |
|---|---|---|---|---|---|---|
| the hour, no other condition (gate) | 275 (340 / 275 / 208) | 13 966 / 0 | 0 | 113 / 274 | 0 of 0 | 400 |
| the hour, one flow of twenty (gate) | 115 (115 / 121 / 97) | 13 974 / 0 | 0 | 113 / 274 | 2 of 2 | 112 |
| the hour, a key one message carries (gate) | 17.6 (12.7 / 17.6 / 24.0) | 3 558 / 0 | 0 | 113 / 274 | 0 of 0 | 13 |
| the hour, a key 500 000 messages carry | 538 (538 / 560 / 482) | 206 658 / 0 | 0 | 17 136 / 17 387 | 2 of 2 | 613 |
| the same, no parallel worker | 877 (865 / 877 / 892) | 206 634 / 0 | 0 | 21 189 / 21 369 | 0 of 0 | 1 164 |
| the hour, a step every message passed | 1 666 (1 583 / 1 748 / 1 666) | 5 653 / 61 627 | 0 | 37 577 / 38 084 | 2 of 2 | 1 745 |
| the same, no parallel worker | 1 819 (1 871 / 1 819 / 1 738) | 5 247 / 61 590 | 0 | 42 146 / 42 346 | 0 of 0 | 2 407 |
| the hour, a step no message passed | 4.9 (4.9 / 5.2 / 3.4) | 182 / 0 | 0 | 0 / 0 | 0 of 0 | 1 |
| the hour, one flow and a step | 478 (478 / 490 / 442) | 157 527 / 108 974 | 0 | 113 / 274 | 2 of 2 | 471 |
| five minutes, no other condition | 42.7 (42.7 / 63.0 / 29.4) | 4 414 / 0 | 0 | 113 / 274 | 0 of 0 | 50 |
| the week, 2.5 million: the newest 2 000 001, `since` 2026-11-19 09:59:59.6544 | 489 (489 / 477 / 691) | 3 363 / 21 022 | 0 | 113 / 274 | 0 of 0 | 891 |
| today's statement (main's `GET /admin/message-counts`), the hour, on V37's indexes | 9 352 (one run) | 4 103 950 / 966 591 | 0 | 2 083 / 2 088 | 0 of 0 | 9 861 |

The list's pages (bound: each under 0.1 s; this design changes none of them):

| page | median ms (three runs) | shared hit / read | heap fetches |
|---|---|---|---|
| the first page, the hour | 4.2 (5.5 / 4.1 / 4.2) | 303 / 0 | 0 |
| the first page, one flow | 6.4 (6.2 / 6.4 / 6.7) | 420 / 0 | 0 |
| the first page, a key one message carries | 4.3 (4.3 / 4.8 / 3.4) | 65 / 0 | 0 |

- Every answer of the hour equals today's statement's: 1 400 failed, 750 running, 1 000 cancelled, 996 850 completed.
- The two cases that depend on parallel workers, with two and with none: the key 500 000 messages carry 538 against 877 ms,
  the step every message passed 1 666 against 1 819 ms. Both sort or hash through temporary files at the image's `work_mem`
  of 4 MB (17 000 to 42 000 blocks of 8 kB).
- Every count's set side writes 113 to 274 temporary blocks: the grouping of the sets by id spills at 4 MB `work_mem`.

### Reported: V37's time, 250 000 arrivals not yet vacuumed, intake beside two counts

**V37 on the bench's table** (7 505 000 rows, table 2.0 GiB, after autovacuum): **2.9 s** (2.7 s in the earlier run). It
built `messages_arrivals` at 204 MiB and `messages_attempts` at 0.9 MiB. The load took 209 s; autovacuum then took 123 s to
settle before V37 and 92 s after it.

**250 000 arrivals not yet vacuumed**: 250 000 more messages (750 000 rows) at 11:00–11:15 with the table's autovacuum off,
counted at once:

| case | runs (ms) | heap fetches |
|---|---|---|
| 10:00 to 11:15 (1 250 000 arrivals, 250 000 of them not vacuumed) | warm run, then **ended at the 5 s timeout**, 1 019, 434 | 251 114 |
| the hour beside them (its own arrivals all vacuumed) | 218, 206, 253 | 1 114 |

The first reads of the new rows cost far more than the later ones: one ended at the timeout, the next took 1.0 s and the
third 0.43 s. Why is not isolated here. A first read sets the rows' hint bits, and with the checksums that Postgres 18's
initdb enables by default that writes WAL. Then autovacuum was turned back on and waited for.

**Intake while two counts run back to back** (a copy of the loaded database, so its intake leaves it as it was): pgbench as
above into the copy for 60 s, alone, while two connections run the hour's count back to back in the node's transaction,
and while two run today's statement of the hour back to back, with the database's parallel setting. Three rounds; the order
of the three turns each round.

| round | alone | two counts at the new address | two of today's statement |
|---|---|---|---|
| 1 (this order) | 7 935 msg/s | 7 142 msg/s (248 counts, median 358 ms) | 6 712 msg/s (8 statements, median 17.3 s) |
| 2 (new, today's, alone) | 5 968 | 6 411 (231 counts, 384 ms) | 6 440 (8, 16.7 s) |
| 3 (today's, alone, new) | 5 932 | 5 510 (192 counts, 488 ms) | 6 200 (8, 16.8 s) |
| median | 5 968 | 6 411 | 6 440 |

- Intake fell from window to window as the copy grew by about 400 000 messages a window (7 900 to 5 500 msg/s). That drift
  is as large as any difference between the three columns, so three rounds show none. The two counts' cost to intake is
  not distinguishable from that of two of today's statements. No count ended.
- Two connections ran 671 counts of the hour in three minutes, at a median of 393 ms. In the same time today's statement ran
  24 times, at a median of 17 s.

### Reported: the sets at 1 and 3 million entries

The sets grown over the whole week (every 25th message by residue), then autovacuum waited for. The gate's three counts
and the week, with the node's timeout of 5 s; a case that Postgres ended in any of its runs is run once more with no
timeout.

| sets | case | runs (ms) | with no timeout | answer: read / failed / running / cancelled |
|---|---|---|---|---|
| 1 016 402 entries (101 000 parked, 200 750 queued, 2 552 cancels, 712 100 failed or retried rows) | the hour | 2 057 / 2 309 / 2 212 | | 1 000 000 / 320 190 / 80 660 / 1 000 |
| | one flow | 1 862 / 1 902 / 1 777 | | 50 000 / 9 992 / 10 030 / 0 |
| | a key one message carries | 960 / 837 / 875 | | 1 / 0 / 0 / 0 |
| | the week (2.5 million) | ended / ended / 2 799 | 2 561 | the newest 2 000 001 |
| 3 016 402 entries (301 000, 500 750, 2 552, 2 212 100) | the hour | 4 819 / 4 475 / 4 930 | | 1 000 000 / 599 040 / 200 110 / 1 000 |
| | one flow | 4 214 / 4 235 / ended | 4 772 | 50 000 / … |
| | a key one message carries | 2 463 / 2 419 / 2 712 | | 1 / 0 / 0 / 0 |
| | the week (2.5 million) | ended / ended / ended | 5 207 | |

- At a million entries the hour takes 2.2 s and the search for one message 0.9 s; the week ended at the timeout in two
  runs of three. At three million entries the hour takes 4.5–4.9 s, just under the timeout, one flow reaches it in one run
  of three, and the week in every run. The earlier run ended the hour at three million in all three (5.26 s with none).
- The cost grows with the sets wherever their messages arrived. The search for one message pays 0.9 s and 2.5 s for them.
- Their grouping spills to temporary files (96 000 to 139 000 blocks written at three million).

### Reported: `messages_attempts` after a retention run

The retention job's batch statement (batches of 1 000 rows) was run until it ended, deleting what was created before
2026-11-20 10:00. That is 2 191 500 rows in 137 s, with the sets at three million entries; the messages with a work or a
DLQ row were kept. Then 200 000 retried messages were written (600 000 rows, which make the table due for an autovacuum by V37's
setting), autovacuum was waited for, and then 100 000 more.

| | size | leaf pages | deleted pages | leaf density | entries |
|---|---|---|---|---|---|
| before retention | 261 MiB | 33 270 | 0 | 59.3 % | 2 212 100 |
| after retention, no vacuum yet | 261 MiB | 33 270 | 0 | 59.3 % | 1 549 100 |
| after 200 000 retried messages and their autovacuum | 326 MiB | 31 954 | 9 635 | 59.0 % | 2 149 100 |
| after 100 000 retried messages more | 359 MiB | 36 140 | 9 635 | 59.1 % | 2 449 100 |

- Retention does empty whole pages: the autovacuum after it deleted 9 635 leaf pages, which held the 663 000 entries it
  removed (69 entries a page, as the leaf pages hold).
- Within this bench nothing reused them. The 600 000 entries written before that vacuum grew the index by 65 MiB. The
  300 000 after it grew it by 33 MiB more, while the 9 635 deleted pages (75 MiB) stayed. When a later vacuum gives them back
  for reuse was not measured. Until autovacuum runs, the deleted rows' entries stay in the index: the table's deletes alone
  made no vacuum due.

### What this run could not show

- One machine and one run of each case: the counts have three runs each, the intake ten paired rounds (run twice, by
  two methods), the intake beside counts three rounds. Postgres ran in Docker on the VM's disk, as the quickstart runs it.
- Today's statement was measured on V37's indexes, as a step 1 node ran it; on main's indexes it was not measured again.
- The node itself was not in the loop: the counts ran through psql with literal values (a custom plan, as the node's
  `force_custom_plan` gives), and intake was pgbench's transaction of 100 messages, not the node's recorder.

Raw records: `bench/out/counts.json` of each run, in the session's scratchpad; not committed.

## The platform's speed by delivery mode — cloud VM, 4 vCPU @ 2.10 GHz (a direction, not a target)

Date 2026-11-18. What each delivery mode gives: messages per second, the time until the sender has its answer, and what a
message costs the process (CPU, heap allocated) and the database (commits, WAL syncs, WAL bytes). These numbers are for
comparing before and after a change on the same kind of machine. They are no target and no promise.

Commits. The node's code is that of main at c53ebc4 in every run; the runs differ only in the bench harness: the closed-loop
sync, ack and worker runs at 803ccda, the closed-loop at-most-once runs and the open-loop ack runs at recording level none
at 8bc9650, the open-loop at-most-once runs and the open-loop ack runs at recording level all at f26eb5a. Every tree was clean. The mapping rows, and two runs of the xslt rows beside them, are of 2026-11-19: the node's code is
that of main at 5effebb, the harness that of eee1315 (the worker's `--step mapping`), the tree clean, two rounds of the worker
scenario one after the other on the same VM (kernel 6.18.44-fc-v653, the same Postgres settings).

Machine: the session's cloud VM, KVM, 4 vCPU Intel Xeon @ 2.10 GHz, 15 GB, no swap, kernel 6.18.44-fc-v595, Java 25.0.5.1
(Oracle HotSpot); PostgreSQL 16.15 native on the same host, data on vda (fsync on, synchronous_commit on, full_page_writes
on, wal_sync_method fdatasync, shared_buffers 128 MB, pg_stat_statements preloaded, track_wal_io_timing on). The same host
shape as the records of 2026-11-06 to 2026-11-16 below. Nothing else ran during the runs. One node in the bench process, pool 21
(5 intake), body 132 B (the xslt rows: an invoice of about 100 KB), the partner a local HTTP echo.

Commands, from the repository root:

```sh
# closed loop: 20 000 messages after 1 000 warm-up, 64 clients
BENCH_MACHINE="cloud VM, 4 vCPU" BENCH_SCENARIOS="sync ack worker at-most-once" bench/run.sh
# open loop: one run per rate and scenario (ack at level none; at-most-once and ack at level all leave BENCH_RECORDING_LEVEL unset)
BENCH_MACHINE="cloud VM, 4 vCPU" BENCH_SCENARIOS=open BENCH_OPEN_SCENARIO=ack BENCH_RECORDING_LEVEL=none BENCH_RATE=2000 \
  BENCH_CONCURRENCY=512 BENCH_MAX_IN_FLIGHT=256 BENCH_RAMP=PT30S BENCH_WINDOW=PT3M BENCH_IO_DEVICE=vda \
  BENCH_PG_CPU="$(pgrep -o postgres)" BENCH_PG_STATEMENTS=1 bench/run.sh
```

Every run settled (every accepted message recorded, the work queue empty), with no timeouts and no errors. Every run exited 0
but the two closed-loop at-most-once runs: they exited 3 for their 503s, which run.sh lets stand when a record counts no error. The
partner received every message a flow accepted, so no at-most-once run was dropped.

### Closed loop — each client sends its next message once it has its answer

CPU and allocation are the whole bench process: the node, the 64 clients and the echo together. Sync and ack count them over
the load. Worker and at-most-once count them from the first request until the last message landed, so the runs behind the
202 are in them. Commits and WAL syncs are those of the run's database between two reads 11 s apart around the window: the
ack rows hold the whole at-least-once path (the ingress, the worker, the recording and the polls). WAL bytes and journal bytes
are per message the flow took.

| mode, run | msg/s | answer p50 / p95 / p99 ms | CPU ms/msg | heap KiB/msg | commits/msg | WAL syncs/msg | WAL B/msg | journal B/msg |
|---|---|---|---|---|---|---|---|---|
| sync, keep | 1 473 | 40.7 / 66.5 / 78.8 | 1.26 | 145 | | | 2 717 | 590 |
| sync, metadata-only | 5 644 | 10.3 / 22.1 / 29.0 | 0.60 | 51 | | | 1 359 | 0 |
| at-least-once 202, 1 client | 464 | 2.0 / 3.3 / 4.9 | 2.05 | 103 | 6.48 | 5.01 | 3 451 | 596 |
| at-least-once 202, 8 clients | 1 026 | 7.2 / 13.3 / 18.4 | 1.66 | 107 | 4.40 | 2.43 | 3 363 | 596 |
| at-least-once 202, 64 clients | 1 946 | 30.5 / 58.9 / 72.4 | 1.16 | 97 | 2.46 | 0.67 | 3 402 | 587 |
| at-least-once worker, passthrough, keep | 1 312 | 34.8 / 87.3 / 108.3 | 1.58 | 160 | | | 3 399 | 593 |
| at-least-once worker, passthrough, metadata-only | 1 792 | 26.2 / 59.1 / 81.2 | 1.39 | 151 | | | 2 121 | 299 |
| at-least-once worker, xslt, keep | 405 | 140.8 / 238.1 / 284.9 | 7.53 | 6 467 | | | 4 753 | 211 713 |
| at-least-once worker, xslt, metadata-only | 340 | 167.1 / 310.1 / 409.1 | 9.72 | 12 080 | | | 3 053 | 100 323 |
| at-least-once worker, xslt, keep, 2026-11-19, 1 | 385 | 146.3 / 259.0 / 328.7 | 7.79 | 6 395 | | | 5 456 | 211 713 |
| at-least-once worker, xslt, keep, 2026-11-19, 2 | 429 | 129.6 / 233.7 / 296.1 | 6.96 | 6 355 | | | 5 445 | 211 714 |
| at-least-once worker, xslt, metadata-only, 2026-11-19, 1 | 320 | 175.1 / 331.1 / 442.9 | 10.34 | 11 950 | | | 3 722 | 100 320 |
| at-least-once worker, xslt, metadata-only, 2026-11-19, 2 | 355 | 157.7 / 298.7 / 408.1 | 9.21 | 11 969 | | | 3 711 | 100 321 |
| at-least-once worker, mapping, keep, 2026-11-19, 1 | 503 | 105.8 / 216.4 / 269.0 | 5.87 | 5 487 | | | 5 453 | 211 713 |
| at-least-once worker, mapping, keep, 2026-11-19, 2 | 515 | 103.3 / 209.9 / 257.9 | 5.63 | 5 486 | | | 5 440 | 211 714 |
| at-least-once worker, mapping, metadata-only, 2026-11-19, 1 | 419 | 131.7 / 238.8 / 336.6 | 7.59 | 11 052 | | | 3 732 | 100 322 |
| at-least-once worker, mapping, metadata-only, 2026-11-19, 2 | 458 | 118.9 / 223.0 / 351.9 | 6.86 | 11 053 | | | 3 717 | 100 322 |
| at-most-once, keep | 969 | 10.1 / 27.9 / 41.5 | 3.27 | 143 | 2.10 | 0.98 | 2 717 | 562 |
| at-most-once, metadata-only | 2 535 | 7.7 / 21.3 / 36.4 | 1.44 | 77 | 0.06 | 0.06 | 1 352 | 0 |

The answer is: sync, the reply; at-least-once 202, the 202 after the durable save; worker, the item's claim to its completion
(its msg/s runs from the first request until the queue was empty; its ingress answered at 1 948, 2 466, 875 and 375 msg/s,
on 2026-11-19 at 773 and 901, 369 and 400 for xslt and 940 and 998, 435 and 479 for mapping);
at-most-once, every answer, 202 or 503. msg/s is the messages the flow took: an at-most-once 202 comes at once, so the
clients outran the runs and the flow refused 16 322 (keep) and 12 603 (metadata-only) of the 20 000 with 503, and the CPU per
message of those rows includes the cost of the refused requests. The sync rows' raw echo answered at p50 3.8 and 4.3 ms, so
the node added 36.8 ms (keep) and 6.0 ms (metadata-only) to the median.

### Open loop — requests at a fixed rate, whatever the answers

512 clients, flow limit 256 in flight, a ramp of 30 s, then a window of 180 s; the figures are the window's. CPU is in cores
over the window and in ms per accepted message; commits and WAL syncs per message are the window's per-second rates over the
offered rate.

| run | accepted / 503 | answer p50 / p99 / p99.9 ms | backlog growth | Postgres CPU cores (ms/msg) | bench CPU cores (ms/msg) | commits/msg | WAL syncs/msg |
|---|---|---|---|---|---|---|---|
| at-least-once r2000, level none, 1 | 360 000 / 0 | 8.2 / 44.8 / 102.3 | +1 (0.00 %) | 1.20 (0.60) | 1.57 (0.79) | 1.56 | 0.52 |
| at-least-once r2000, level none, 2 | 360 000 / 0 | 7.8 / 34.0 / 101.6 | −3 (0.00 %) | 1.14 (0.57) | 1.61 (0.81) | 1.60 | 0.56 |
| at-least-once r3000, level none, 1 | 538 494 / 1 506 | 21.3 / 78.6 / 191.3 | +399 (0.07 %) | 1.44 (0.48) | 1.55 (0.52) | 1.22 | 0.20 |
| at-least-once r3000, level none, 2 | 538 942 / 1 058 | 17.4 / 68.5 / 138.6 | −12 (0.00 %) | 1.42 (0.47) | 1.57 (0.52) | 1.25 | 0.23 |
| at-least-once r2000, level all, 1 | 359 506 / 494 | 21.5 / 67.1 / 191.2 | **+13 311 (3.70 %)** | 1.61 (0.81) | 1.38 (0.69) | 2.15 | 0.49 |
| at-least-once r2000, level all, 2 | 359 370 / 630 | 22.9 / 81.8 / 180.9 | **+10 283 (2.86 %)** | 1.69 (0.85) | 1.34 (0.67) | 2.15 | 0.47 |
| at-most-once r1000, level all | 180 000 / 0 | 0.9 / 3.2 / 10.2 | 0 | 0.88 (0.88) | 1.38 (1.38) | 2.90 | 2.50 |
| at-most-once r2000, level all | 357 345 / 2 655 | 2.0 / 9.3 / 23.3 | −3 (0.00 %) | 1.24 (0.63) | 1.47 (0.74) | 2.17 | 1.03 |

Reading.
- Per mode on this machine: sync answers at about 1 500 msg/s with the payload kept and 5 600 with metadata only; at-least-once
  saves and answers 202 at about 1 950 msg/s in the closed loop and holds 3 000 msg/s in the open loop (level none), its
  worker completing about 1 300 to 1 800 a second; at-most-once holds 2 000 msg/s with a 202 at p50 2 ms. A ~100 KB xslt step
  brings the worker down to 340–405 msg/s, at 6–12 MiB allocated and 7.5–9.7 ms of CPU per message.
- A message's cost: 0.6–1.3 ms of the bench process' CPU and 50–160 KiB of heap with the passthrough body; Postgres 0.5–0.9
  ms of CPU; 1.2–2.9 commits under load and 1.4–3.5 KB of WAL. Keeping the payload costs the sync path four times metadata-only in
  latency and twice in CPU; at-least-once keeps the arrival body whatever the setting, so the gap there is smaller.
- Against the earlier records on this host shape (open loop, at-least-once, level none, the same settings): r2000 p50
  7.8–8.2 ms and p99 34–45 ms against 8.8–8.9 and 36–46 ms on 2026-11-11; r3000 p99 68–79 ms and 1 058–1 506 refusals against
  81–82 ms and 1 471–2 314 the same day before the pools by role, and against 58–63 ms and 807–1 006 with them. Postgres CPU
  1.14–1.44 cores against 1.16–1.37. Between the two earlier states, the same direction as on 2026-11-11: no step either way
  that two runs per rate could show.
- Not the same: at-least-once at r2000 with every step recorded (level all) no longer keeps up. The backlog grew by 2.9 and
  3.7 % in the window in two runs (the same cell on 2026-11-11 with the pools by role: 0 and +60), p99 67–82 ms (51–57), and
  Postgres used 1.61–1.69 cores (0.81–0.85 ms per message). Two runs on a shared VM, so a sign to follow, not a proven
  regression. Its top statements were reading body references (about 2 calls per message, 0.07 ms each) and a select of the
  recorded steps (0.15 ms per call in the second run). The commits since 2026-11-11 that touch this path include the message
  log (V23) and a change to the worker's claim after a settle; neither is measured on its own here.
- The `mapping` step against the `xslt` step on the same ~100 KB invoice, mapped to the same partner invoice (the same values;
  the harness' test compares the two outputs), in the same session: the worker completes 503–515 msg/s against 385–429 with
  the payload kept and 419–458 against 320–355 with metadata only, 20 to 31 % more; p50 103–132 ms against 130–175 ms. CPU per
  message is 5.6–5.9 ms against 7.0–7.8 (keep) and 6.9–7.6 against 9.2–10.3 (metadata-only); against the passthrough runs of
  the same session (1.43–1.55 ms) the step itself costs about 4.1–4.4 ms against 5.4–6.3 ms with keep, a quarter to a third
  less. Heap is 5.4 MiB against 6.2 MiB per message with keep, 10.8 against 11.7 MiB with metadata only. WAL and journal bytes
  per message are the same for both steps. With keep the step is about three quarters of a message's CPU on this invoice, so
  a faster tier of the engine would show in these rows; how much it would save is not measured here. Two runs each on a shared
  VM: a direction.
- Both transforming steps run slower with metadata only and allocate about twice the heap of keep (xslt 11.7 MiB, mapping
  10.8 MiB, against 6.2 and 5.4), so the gap under "Unexplained" below is not the xslt step's own.
- Unexplained: the xslt worker ran slower and allocated twice as much with metadata-only (340 msg/s, 11.8 MiB) as with keep
  (405 msg/s, 6.3 MiB). One run each.
- In the closed loop at-most-once has no backpressure but its refusals: the clients send again at once, so the flow refused
  63–82 % of the requests. Its open-loop rows are the ones to compare.

Raw records: the session's scratchpad, not committed.

## CONSIDER-24 — the re-run window at a run's end: the two commits measured — cloud VM, 4 vCPU @ 2.10 GHz (NOT CORE-GATE)

Date 2026-11-16. Commit 28e7ff9a (its code is 616ee25b's: the commits since are documents and the website). Machine: cloud VM,
4 vCPU Intel Xeon @ 2.10 GHz, 15 GB, Linux 6.18, Java 25.0.5; PostgreSQL 16.15 native on the same host (fsync on,
synchronous_commit on, full_page_writes on, wal_sync_method fdatasync), `track_commit_timestamp = on` for these runs only. No
Maven running (checked before the first run). Reports, does not gate.

Per completed message, two spans, by `bench/sql/settle-gap.sql`. A node that dies inside either one delivers the message again
from the ingress after its restart, under the same id:
- **record** — from the final step's end on the node (the partner has answered) to the commit of the run's final row. After a
  death here the history shows one finished run. Start: the node's clock (`started_at + wall_ns` of the final row); end:
  Postgres' commit timestamp — one host and one clock here, on two hosts their offset would be in it.
- **settle** — from that commit to the commit of the work row's delete. After a death here the history shows two finished runs
  (what `LedgerIT` counts as a re-run). Exact: both ends are `pg_xact_commit_timestamp(xmin)`; a statement-level AFTER DELETE
  trigger on `work` copies the deleted ids into a side table inside the deleting transaction.

Loads: `NodeBenchMain`, the node in-process, 20 000 messages after 1 000 warm-up (the main's defaults; the report leaves the
first 1 000 deletes out), body 132 B, passthrough, recording keep at level all, pool 21 (5 intake).
- **ledger** — `--scenario ack --concurrency 8`: the options of the kill -9 ledger (`LedgerMain.bench`) without the kill. The
  ledger itself runs the node as a child process.
- **floor** — `--scenario ack --concurrency 1`: one message at a time.
Three runs of each in a row, by the verifier. Every run: exit 0, failed 0, 20 000 pairs in the figures (21 000 with the
warm-up), no final row without a delete, no delete without a final row, no missing commit timestamp, `work` empty.

| run | span | p50 ms | p95 ms | p99 ms | max ms | mean ms | settle ÷ (record + settle), by means | ACK msg/s |
|---|---|---|---|---|---|---|---|---|
| ledger 1 | record | 3.631 | 8.495 | 11.604 | 49.788 | 4.203 | | |
| ledger 1 | settle | 2.009 | 5.174 | 7.800 | 53.446 | 2.402 | 36.4 % | 1 063 |
| ledger 2 | record | 3.856 | 8.549 | 11.643 | 43.027 | 4.372 | | |
| ledger 2 | settle | 2.108 | 5.443 | 7.814 | 44.407 | 2.500 | 36.4 % | 1 034 |
| ledger 3 | record | 3.830 | 8.978 | 12.251 | 51.059 | 4.479 | | |
| ledger 3 | settle | 1.972 | 5.603 | 8.214 | 40.621 | 2.465 | 35.5 % | 982 |
| floor 1 | record | 1.703 | 2.429 | 3.280 | 24.489 | 1.766 | | |
| floor 1 | settle | 0.688 | 1.053 | 1.401 | 21.841 | 0.725 | 29.1 % | 469 |
| floor 2 | record | 1.800 | 2.585 | 3.690 | 53.596 | 1.881 | | |
| floor 2 | settle | 0.716 | 1.093 | 1.455 | 21.971 | 0.754 | 28.6 % | 454 |
| floor 3 | record | 1.834 | 2.621 | 3.635 | 62.035 | 1.910 | | |
| floor 3 | settle | 0.735 | 1.123 | 1.532 | 22.181 | 0.778 | 28.9 % | 441 |

Reading.
- Under the ledger's load a delivered message waits 6.6 to 6.9 ms on average until its work row is gone: 4.2–4.5 ms to the
  commit of its rows, then 2.4–2.5 ms to the delete. p99 is 12 ms and 8 ms; the largest single values are 40 to 53 ms.
- The part between the two commits is 36 % of that time (35.5–36.4 %); 29 % at one message at a time. A death falls into a
  window as often as the window is long, so about a third of the second deliveries at a node's death are of the kind that
  leaves two finished runs in the history, and two thirds leave one. A partner on a slower network adds its answer's travel
  to the first part, so the third is an upper figure.
- Derived, not measured (throughput × mean span): at about 1 000 msg/s some 2.4–2.6 messages would be between the two commits
  at any instant and some 4.4–4.5 before them. The kill -9 ledger counted fewer of the first kind: 1, 6 and 2 messages with two
  final rows in 3 of 10 kills and none in the other seven (FIX-215) — about 0.9 a kill, a third of the derived figure. The two
  are not reconciled: the ledger's rate at its kills was not measured here, and its node is a child process. The ledger cannot
  count the second kind (one final row) at all: FIX-272.
- `settle` is an upper figure of its part: it ends at the delete's commit and holds the trigger's insert. Whether a delete the
  server already holds still commits when the node dies is not settled — in step 1's one probe (the node's sockets cut while
  its delete waited) the row stayed, cause unknown (`agent/work/CONSIDER-24-step1.md`).
- The trigger's cost is not visible at three runs each: ACK throughput 1 063, 1 034, 982 msg/s with it and 1 133, 1 044, 977
  without it (three runs after, the same setting). `track_commit_timestamp` was on in all nine runs; its own cost is not
  measured.

Commands: `agent/work/CONSIDER-24-step2.md`. Raw: `agent/work/CONSIDER-24-s2v/` (not committed); the implementer's dry runs
(two ledger, one floor) gave the same picture.

## CORE-17 indicative — one shared pool vs pools by role, A/B/A/B + diagnostics — cloud VM, 4 vCPU @ 2.10 GHz (NOT CORE-GATE)

Date 2026-11-11. Same host and PostgreSQL 16.15 cluster as the FIX-169 entry below (fsync on, synchronous_commit on), the same
base-run.sh settings (open, ack, concurrency 512, max in flight 256, ramp PT30S, window PT3M, BENCH_IO_DEVICE vda, BENCH_PG_CPU
postmaster, BENCH_PG_STATEMENTS 1), each tree built by bench/run.sh, nothing else running. Trees: **A** = 32840d4 clean (one pool
of 16, 18 connections per node); **B1/B2** = CORE-17 review-round-2 tree (JSON commit "32840d4+dirty"; default 16 = 5 intake + 11
work); **B3/B4** = the CORE-17 tree as committed (JSON commit "32840d4+dirty"; only a Node.java comment changed after the runs; default 21 = 5 + 16, 23 connections); **D0–D3** = the B1/B2 tree with a scratch bench
patch passing `FLOTTILA_PG_POOL_SIZE` / `FLOTTILA_PG_POOL_INTAKE` (JSON commit "unknown"). Order A1 B1 A2 B2, then D1 D2 D3 D0, then
B3 B4. All exit 0, valid, settled, work 0, timeouts 0. Raw agent/work/CORE-17-ab/, CORE-17-diag/ (not committed). Completes/s ≈ accepted ÷ 180 s.

r3000 recording none — ACK p50 / p99 / p99.9 ms · accepted / 503 · backlogGrowth · warmupFailed · pool/intake
| run | ACK ms | accepted / 503 | backlog | warmupFailed | pool |
|---|---|---|---|---|---|
| A1 | 18.9 / 87.1 / 157.5 | 537 893 / 2 107 | 0 | 414 | 16 shared |
| A2 | 16.2 / 81.0 / 137.7 | 538 415 / 1 585 | −1 | 393 | 16 shared |
| B1 | 14.4 / 53.5 / 147.2 | 538 775 / 1 225 | +1 | 321 | 16/5 |
| B2 | 16.7 / 60.8 / 121.6 | 539 239 / 761 | +33 | 256 | 16/5 |
| B3 | 15.5 / 58.1 / 126.5 | 539 193 / 807 | +14 | 69 | 21/5 |
| B4 | 17.7 / 63.4 / 134.2 | 538 994 / 1 006 | +61 | 255 | 21/5 |

r2000 recording all
| run | ACK ms | accepted / 503 | backlog | warmupFailed | pool |
|---|---|---|---|---|---|
| A1 | 33.5 / 103.8 / 209.2 | 358 995 / 1 005 | +26 | 396 | 16 shared |
| A2 | 26.7 / 98.4 / 267.4 | 358 750 / 1 250 | +34 | 542 | 16 shared |
| B1 | 13.9 / 49.3 / 137.7 | 359 750 / 250 | **+24 945** | 47 | 16/5 |
| B2 | 16.0 / 53.2 / 131.2 | 359 763 / 237 | **+44 657** | 16 | 16/5 |
| D0 | 15.6 / 51.0 / 166.6 | 359 347 / 653 | **+40 840** | 0 | 16/5 |
| D1 | 18.5 / 52.9 / 178.6 | 359 471 / 529 | −138 | 42 | 21/5 |
| D2 | 37.4 / 144.4 / 226.1 | 357 741 / 2 259 | +217 | 265 | 16/2 |
| D3 | 19.2 / 59.4 / 135.4 | 359 777 / 223 | +1 000 | 93 | 24/8 |
| B3 | 18.2 / 50.6 / 159.4 | 359 636 / 364 | 0 | 187 | 21/5 |
| B4 | 19.4 / 56.5 / 130.1 | 359 776 / 224 | +60 | 46 | 21/5 |

Same-commit spread: A r3000 p99 81–87, r2000 p99 98–104; B3/B4 r3000 p99 58–63, r2000 p99 51–57 ms. Reading (indicative only): at
21 = 5 + 16 the ACK p99 under worker load lies below A's whole spread in both shapes, 503s are lower, and the r2000 recording-all
backlog stays flat; 16 = 5 + 11 had the same ACK gain but starved the workers (F-33). The comparison is not like-for-like: B3/B4 hold
23 connections per node against A's 18. D*-activity.txt (5 pg_stat_activity samples per run): intake sessions 0–3 of 5 active,
work sessions mostly waiting on LWLock WALWrite / IO WALSync — the work pool's size sets the backlog, the intake pool's sets ACK latency.

## Indicative after FIX-169 — r2000 / r3000 twice, the P2-15a baseline repeated — cloud VM, 4 vCPU @ 2.10 GHz (owner request; NOT CORE-GATE)

Date 2026-11-11. Commit 45948fe (clean worktree). Owner: "not real test results, only whether we are on a good path". Same host
shape as the baseline below (Intel Xeon @ 2.10 GHz × 4 vCPU, KVM; kernel 6.18.44-fc-v378, JDK 25.0.5), the same native
PostgreSQL 16.15 cluster, the baseline's script agent/work/base-run.sh with paths renamed (session scratchpad, not committed: open, ack,
recording none, concurrency 512, max in flight 256, ramp PT30S, window PT3M, BENCH_IO_DEVICE vda, BENCH_PG_CPU postmaster,
BENCH_PG_STATEMENTS 1). Four runs back to back, nothing else running. Raw agent/work/ind-r{2000,3000}-{1,2}.json, ind-machine.txt
(not committed). All exit 0, valid, settled, work 0, timeouts 0; warmupFailed 482 / 336 / 271 / 405 (outside the window, FIX-123).
Completes/s is not a JSON field: with work 0 after settle and the backlog flat, completes ≈ accepted ÷ 180 s (shown with ≈).

| run | accepted / 503 | ACK p50 / p99 / p99.9 ms | backlog growth | completes/s | Postgres CPU | bench JVM CPU | CLAIM ms (calls) |
|---|---|---|---|---|---|---|---|
| r2000-1 | 359 362 / 638 | 8.90 / 46.07 / 163.06 | +0.001 % | ≈ 1 997 | 1.17 | 1.63 | 1.16 (788) |
| r3000-1 | 537 686 / 2 314 | 19.09 / 81.55 / 191.61 | +0.027 % | ≈ 2 987 | 1.32 | 1.63 | 3.66 (6 822) |
| r2000-2 | 360 000 / 0 | 8.75 / 35.92 / 84.87 | −0.001 % | ≈ 2 000 | 1.16 | 1.63 | 0.85 (569) |
| r3000-2 | 538 529 / 1 471 | 22.62 / 80.80 / 142.65 | −0.000 % | ≈ 2 992 | 1.37 | 1.64 | 3.77 (8 455) |

DB series (window means): xact commits/s 3 036 / 3 672 / 3 062 / 3 589; walSync/s 959 / 615 / 984 / 531. `delete from work`
(batched completion, CORE-7) 0.17 / 0.11 ms per call at r2000 with 101 943 / 105 563 calls (≈ 3.5 items per statement).

Reading, against the baseline below (same shape, same Postgres): r3000 now holds in both runs — backlog flat (was +6 % / +21 %),
503s 1.5–2.3 k (was 14 k / 47 k), ACK p50 19–23 ms (was 55–73), p99 81–82 ms (was 128–153). r2000: p99 36–46 ms (was 67–75),
p50 unchanged at ≈ 9 ms. Postgres CPU per message fell: 1.32–1.37 cores at ≈ 2 990 msg/s against 1.28 at 2 170–2 750. CLAIM
calls dropped by two orders of magnitude at r2000 (569–788 against 75–157 k: event-driven pickup and local hand-off, P2-16a/b).
The ceiling on this host is now above 3 000 msg/s; r3000 is no longer over it, so the new ceiling is not measured here. One run
pair per rate on a shared cloud VM: a direction, not a number to plan on.

## Baseline after P2-15a — r2000 / r3000 twice, one host — cloud VM, 4 vCPU @ 2.10 GHz (owner request; NOT CORE-GATE)

Date 2026-11-06. Commit aa4ca58 (clean worktree). Settings as the P2-15a preview below; four runs back to back, nothing else
running. **Host: Intel Xeon @ 2.10 GHz × 4 vCPU — not the CORE-GATE reference (2.80 GHz, GATE.md); earlier previews ran on the
2.80 GHz shape, so they are not comparable with this section.** Raw agent/work/base-r{2000,3000}-{1,2}.json, base-machine.txt
(not committed). All exit 0, valid, settled; warmupFailed 314 / 323 / 469 / 416 (outside the window, FIX-123).

| run | accepted / 503 | ACK p50 / p99 / p99.9 ms | backlog growth | completes/s | Postgres CPU | bench JVM CPU | CLAIM ms (calls) |
|---|---|---|---|---|---|---|---|
| r2000-1 | 359 780 / 220 | 8.99 / 66.67 / 142.13 | +0.002 % | 1 999 | 1.23 | 1.59 | 0.10 (157 246) |
| r3000-1 | 526 058 / 13 942 | 55.41 / 127.98 / 203.83 | +5.95 % | 2 748 | 1.28 | 1.65 | 2.26 (7 253) |
| r2000-2 | 359 887 / 113 | 14.92 / 74.86 / 134.42 | −0.003 % | 2 000 | 1.33 | 1.57 | 0.43 (75 558) |
| r3000-2 | 493 258 / 46 742 | 73.47 / 152.96 / 265.96 | +20.8 % | 2 170 | 1.28 | 1.73 | 2.57 (5 744) |

Reading: r2000 holds on this host in both runs (≈ 2 000 completes/s, backlog flat, a few hundred 503s, ACK p50 9–15 ms, p99
67–75 ms). r3000 is over the ceiling: 2 170–2 750 completes/s, backlog growing 6–21 %, thousands of 503s; the spread between
the two r3000 runs is large (one run each is not a number to plan on). The ceiling on this host is ≈ 2 200–2 700 msg/s,
CPU-bound (Postgres ≈ 1.3 cores + bench JVM ≈ 1.6–1.7 of 4). This is the baseline for P2-16 / CORE-7.

## P2-15a preview — r2000 after the node lease — cloud VM, 4 vCPU (owner request; NOT CORE-GATE)

Date 2026-11-06. Commit 7db5453. Configuration as the FIX-130 + FIX-127 preview below (BENCH_IO_DEVICE vda, BENCH_PG_CPU
postmaster, BENCH_PG_STATEMENTS on). One run; raw agent/work/P2-15a-r2000.json (not committed). Exit 0, valid, settled, work 0.
Caveat: the container restarted twice since the previous preview (kernel 6.18.44-fc-v236 → v242); the host may differ, so the
gains below are not attributed to P2-15a; warmupFailed 160 (outside the window, unexplained — FIX-123).

| cell | accepted / 503 | ACK p50 / p99 / p99.9 ms | backlog growth | completes/s | Postgres CPU | bench JVM CPU |
|---|---|---|---|---|---|---|
| r2000 | 360 000 / 0 | 13.19 / 47.98 / 102.78 | +18 (0.005 %) | ≈ 2 000 | 1.38 cores | 1.52 cores |

Lease cost: `update nodes set lease_until …` 36 calls, 3.2 ms in the window (one per 5 s); no statement per message added.
CLAIM 66 223 calls, 0.90 ms per call (4.97 ms before); sweeper check 15 calls, ≈ 63 ms each.
Reading: the lease costs nothing measurable; r2000 now keeps up with no 503s. Whether the lower ACK latency comes from the code
(the fenced poll path) or the host needs a repeat on one host before it is claimed.

## FIX-130 + FIX-127 preview — r2000 / r3000 after the claim and sweeper fixes — cloud VM, 4 vCPU (owner request; NOT CORE-GATE)

Date 2026-11-05. Commit 0f3c6d5 + the FIX-127 working tree (records labelled `0f3c6d5+dirty`; FIX-127 commits next with this
section). Configuration exactly as the CORE-15b preview below (PG 16.15, pg_stat_statements, track_wal_io_timing, vda, recording
none, client 512, in-flight 256, ramp PT30S, window PT3M, 132 B). One run per cell; raw agent/work/fix-r{2000,3000}.json (not
committed). Statement figures are window deltas.

| cell | accepted / 503 | ACK p50 / p99 / p99.9 ms | backlog 30 s → 180 s | settled | completes/s | commits/s | Postgres CPU | bench JVM CPU |
|---|---|---|---|---|---|---|---|---|
| r2000 | 356 809 / 3 191 | 79.32 / 154.24 / 202.47 | 6 683 → 16 985 (+4.7 %) | yes, work 0 | ≈ 1 890 | 3 857 | 1.31 cores | 1.72 cores |
| r3000 | 438 032 / 101 968 | 94.01 / 186.91 / 267.51 | 24 705 → 127 422 (+28 %) | yes, work 0 | ≈ 1 750 | 3 568 | 1.30 cores | 1.77 cores |

CLAIM: 4.97 ms per call at r2000 (was 171 ms in the CORE-15b preview), 2.55 ms at r3000; the sweeper's check is no longer among
the top statements; every other statement ≤ 1.2 ms per call. WAL 0.53–0.58 ms per sync, disk util ≤ 40 %.
Reading: the hand-over no longer collapses with depth — at r2000 the worker delivers ≈ 1 890/s against ≈ 375/s before, and both
runs drain completely. The end-to-end ceiling on this VM is now ≈ 1 800–1 900 msg/s, with ≈ 3.0–3.1 of 4 cores busy (Postgres
1.3, the bench JVM — node, client and echo together — 1.7–1.8): CPU, not the disk. ≈ 2 commits per message remain (claim and
per-message delete: P2-16, CORE-7). ACK latency rose (p50 79 ms at r2000) now that the worker competes for the shared pool and CPU
(CORE-17, D-111); the node's own CPU share is not separated yet (cpu sampling off).

## CORE-15b preview — r1000 / r2000 with database series — cloud VM, 4 vCPU (owner request; NOT the CORE-GATE measurement)

Date 2026-11-05. Commit aa4a717. Same machine and configuration as the CORE-15 preview below, plus PostgreSQL 16.15 with
shared_preload_libraries pg_stat_statements, track_wal_io_timing on (wal_sync_method fdatasync, full_page_writes on),
BENCH_IO_DEVICE=vda, BENCH_PG_CPU = the postmaster. pg_test_fsync on the data filesystem: fdatasync 3 178 ops/s (315 µs).
One run per cell; raw agent/work/db-r1000.json, db-r2000.json, db2-r2000.json (with pg_stat_statements) — not committed.

| cell | accepted / 503 | ACK p50 / p99 ms | backlog 30 s → 180 s | commits/s 0–29 s → 30 s–end | WAL ms/sync | disk util | Postgres CPU |
|---|---|---|---|---|---|---|---|
| r1000 | 180 000 / 0 | 9.96 / 47.10 | 40 → 14 (settled) | 2 825 → 3 012 | 0.49 | 46 % | 1.27 cores |
| r2000 | 353 860 / 6 140 | 33.11 / 179.97 | 6 968 → 232 906 (not settled) | 3 629 → 1 173 | 0.78 | 40 % | 1.28 → 1.85 cores |
| r2000 (2) | 359 189 / 811 | 15.9 / 124.1 | 13 722 → 255 762 (not settled) | 3 248 → 1 126 | 0.67 | 38 % | 1.56 → 1.87 cores |

pg_stat_statements over the r2000 (2) window (180 s): the worker's CLAIM ran 957 times at **171 ms per call** (2 041 buffers per
call, 164 s in total — one claim in flight at a time, so the worker spent the window waiting on it); the segment sweeper's pinned
check ran 12 times at 1.7 s per call (203 k buffers per call); every other statement is below 0.3 ms per call.
EXPLAIN (ANALYZE, BUFFERS) of CLAIM on the left-over `work` (42 192 rows, none leased): 479–530 ms, of which **JIT 461–492 ms**
(the planner estimates the whole table for the seq-ordered index scan, cost ≈ 3.9e8, above jit_above_cost); the generic plan
(what a cached prepared statement gets) adds a Seq Scan of `work` as a hash semi-join probe (5 196 buffers); the custom plan
reads 410 buffers.
Reading: not the disk (fdatasync 0.3–0.9 ms, util ≤ 47 %), not dead tuples (autovacuum kept n_dead_tup down while the backlog
grew). The hand-over ceiling is the CLAIM statement, whose cost grows with the queue depth through JIT and the generic plan's
seq scan (F-27 addendum); the sweeper's check is the second cost. Fixes: FIX-130, then FIX-127.

## CORE-15 preview — open loop, at-least-once, recording none — cloud VM, 4 vCPU (owner request; NOT the CORE-GATE measurement)

Date 2026-11-05 (UTC 11:07–11:29). Commit 6d5e4c3. Machine: Intel Xeon @ 2.80 GHz × 4 vCPU, 15 GiB, Linux 6.18.44; Java 25.0.5;
PostgreSQL 16.15 native (fsync on, synchronous_commit on, commit_delay 0), pool 16, schema v13. One node, journal copies 1.
Configuration: `BENCH_SCENARIOS=open BENCH_OPEN_SCENARIO=ack BENCH_RECORDING_LEVEL=none BENCH_CONCURRENCY=512
BENCH_MAX_IN_FLIGHT=256 BENCH_RAMP=PT30S BENCH_WINDOW=PT3M bench/run.sh`, body 132 B, one run per rate (the gate needs 3 and a
PT10M window). CPU per process not measured (node sampling off; no Postgres cgroup on this VM). Warm-up (closed loop, 1 000) had
328 / 266 / 419 failed requests (client 512 > in-flight 256). Raw: agent/work/step-r{500,1000,2000}.json (not committed).

| offered msg/s | accepted (window) | 503 | ACK p50 / p99 / p99.9 / max ms | backlog first → last | growth | settled (PT10M) |
|---|---|---|---|---|---|---|
| 500  | 90 000 / 90 000   | 0      | 9.65 / 38.49 / 207.04 / 336.23   | 3 → 3          | 0 %     | yes |
| 1000 | 180 000 / 180 000 | 0      | 20.34 / 66.91 / 102.82 / 172.63  | 8 → 17         | 0.005 % | yes |
| 2000 | 329 961 / 360 000 | 30 039 | 37.31 / 213.83 / 3235.23 / 3481.26 | 3 239 → 265 431 | 79.46 % | no: work 131 384 left |

Reading: at 2 000 msg/s the intake still answered 92 % with 202, but the partner hand-over fell behind. The backlog grew ~497/s
for the window's first 30 s (receipts ≈ 1.3–1.5 k/s), then ~1 766/s (receipts ≈ 170/s) from a depth of ≈ 17 k: the worker
collapsed ~8×, it is not a flat ceiling (F-27). The settle drain rate is withdrawn: the settle probe's `count(distinct id)` every
5 ms loaded the shared CPU (F-27). The sustained at-least-once rate on this VM at 6d5e4c3 is between 1 000 and 2 000 msg/s; ACK
p99 is above the 50 ms target already at 1 000. An earlier run at 5 000 msg/s with recording `all` (aa01415) lost its record
(FIX-124) and gives no figures here.

## Harness: open loop (CORE-15) — method note, no numbers

`NodeBenchMain --rate <msg/s>` (1..100 000) runs scenario `ack` or `sync` open loop; `--scenario echo --rate ..` runs it straight
at the raw echo (no node, no Postgres): the harness' own ceiling. `bench/run.sh` scenario `open` (BENCH_RATE 5000, BENCH_RAMP,
BENCH_WINDOW, BENCH_OPEN_SCENARIO ack|sync|echo, BENCH_PG_CPU). Without `--rate` the closed loop is unchanged.

- **Schedule.** Request i is due at an instant fixed in advance: a linear ramp from 0 to the rate over `--ramp` (PT1M; i is due at
  sqrt(2·ramp·i/rate)), then the constant rate for `--window` (PT10M). A request is sent when due whatever the answers to earlier
  ones; sends run on a Vert.x timer rounded up to whole milliseconds (a timer that fires late sends everything due by then).
  Nothing is scheduled at or after the window's end. The closed-loop `--warmup` runs before the ramp.
- **Bound.** At most `--max-outstanding` (rate × 2 s) requests in flight; one due while the bound is full is never sent and counts
  `clientSaturated`. Client connections are `--concurrency`; a request beyond them waits in the client's queue, on the clock.
  A request without a connection or an answer within 30 s counts as a timeout.
- **Window figures** count only the requests scheduled inside the window: `scheduled` (rate × window), `sent`, `achievedRate`
  (window requests whose actual send fell inside the window, per window second), `accepted` (202 for ack, 200 for sync and echo),
  `refused503` (the flow's admission), `refused` (any other status, by code), `timeouts`, `errors` (`firstFailure` the first).
- **Latency** p50/p99/p99.9/max of the accepted answers, each from the request's **scheduled** send time to its answer: a late
  send counts its delay (no coordinated omission). Null when nothing was accepted.
- **Backlog** = accepted − partner receipts (the echo counts each request it answers; ramp included in both), sampled at the
  window's start, each second, and its end (`backlog`); `backlogGrowth` = end − start, `backlogGrowthPercent` over the window's
  `accepted`. `acceptedTotal` is ramp + window. `receipts` is re-read when the settle returns: once the node settled
  (everything accepted landed) or at its deadline (FIX-124).
  In the echo self-test a receipt is counted before its answer reaches the client, so a sample can be slightly negative.
- **CPU over the window** (`cpuMs`, read at the window's start and end): `bench` the bench JVM (client, node and echo together);
  `node` the bench flow's step CPU as the node's sampler attributed it (`--cpu-sampling` on; the sampler reads every 5 s and keeps
  2 s of lateness, so a short window reads low or 0 — meaningful for minutes-long windows only); `postgres` from
  `--pg-cpu-source` (a cgroup v2 directory's `cpu.stat` `usage_usec`, or — since CORE-15b — the postmaster's pid: the whole
  cluster, below). A figure that cannot be read is JSON null with its reason in `cpuNotes`, never 0.
- **valid** is false, with `invalidReasons`, when any request was `clientSaturated` or `achievedRate` is more than 1 % off the
  scheduled rate (`scheduled` / window seconds, the offered rate whenever rate × window is whole). An invalid run measured the
  client, not the node. The run exits 3 on window errors or timeouts; refusals and invalidity are recorded, not failed.
- **Settle** (FIX-124): after the window the run waits up to PT10M (`settleDeadline`) until `settleTarget` messages (the warm-up requests that succeeded +
  `acceptedTotal`) are recorded and the work queue is empty. `settled` says whether that landed; `messages` (distinct recorded
  messages) and `work` (work-queue items) are read when the wait returns, landed or at the deadline. The record is written
  either way; a run with `settled: false` exits 4, which takes precedence over 3. The echo self-test does not settle (no
  `settled`).
- **recordingLevel** (record top level, FIX-124): `--recording-level` — `all` (default) records every step, `none` deploys the
  flow with `recording.level: off` (the CORE-GATE cell); `recording` stays the payload setting. Sync refuses `none`.
- Latency samples are kept exactly (8 bytes per window request: 24 MB at 5 000/s × PT10M).
- **Per-sample series** (CORE-15b, F-27 I1): taken with each backlog sample (the window's start, each second, its end), one entry
  per sample, each read on a virtual thread off the loop's timer (the record waits for the last read). A delta entry is the
  change since the sample before; the first entry is 0 (the window's start is the baseline). An entry that could not be read is
  null, a field no sample could read is JSON null, and either way its reason is in the object's `notes` — never 0.
  - `db` (ack and sync; the echo self-test has none): one statement per sample on a Postgres session of its own (never the
    node's pool nor the bench's; application_name `flottila-bench-sampler`, statement_timeout 10 s; its one commit per sample
    is in `xactCommit`). `xactCommit` Δ pg_stat_database.xact_commit of the run's database; `walFpi`, `walBytes` Δ pg_stat_wal
    (the cluster's); `walSync`, `walSyncTimeMs` Δ pg_stat_wal.wal_sync / wal_sync_time on 16 and 17, Δ the sum of pg_stat_io
    fsyncs / fsync_time where object = 'wal' and context = 'normal' on 18 (D-129: the same count, issue_xlog_fsync, cluster-wide;
    a new segment's `init` fsync is in neither) — null unless fsync is on and wal_sync_method is fdatasync, fsync or
    fsync_writethrough (the only cases either counts), and `walSyncTimeMs` also null with
    track_wal_io_timing off); `workDeadTup` / `workLiveTup` pg_stat_user_tables n_dead_tup / n_live_tup of `work` as read (not
    deltas), `workHotUpd` / `workUpd` Δ n_tup_hot_upd / n_tup_upd (all null when the schema has no `work` statistics row);
    `workAutovacuum` / `workAutoanalyze` `[{sample, at}]` for each new last_autovacuum / last_autoanalyze time a sample saw
    (one the window's start already saw is not listed); `statements` the 12 statements with the most execution time between
    the window's first and last sample — `queryid`, `query`, `calls`, `totalExecTimeMs`, `sharedBlks` (hit + read), each a
    window delta, summed per queryid over the run's database (`dbid`), only those called in the window, the sampler's own statements (they name the pg_stat_ views) left
    out — null when pg_stat_statements cannot be read in the run's database (probed once when the sampler opens: the
    extension must be created there and the server must preload it, `shared_preload_libraries`). Columns as PostgreSQL 16, 17
    and 18 name them (16 and 17 checked with `\d` on 16.15 and the 17 image; the 18 source run by the bench ITs on 18.6, FIX-169). The cumulative pg_stat counters are what backends have published: a
    busy backend publishes up to 1 s late and one that goes idle up to 10 s late (PGSTAT_IDLE_INTERVAL), so the per-second
    entries and the window's sum are shifted by that lag at both ends; pg_stat_statements updates when a statement ends, no lag.
  - `pgCpu`: `cpuMs` per sample from `--pg-cpu-source` — a cgroup v2 directory, or the postmaster's pid: utime + stime +
    cutime + cstime of the postmaster and of every process whose parent it is (backends, checkpointer, walwriter, archiver;
    the c-times hold the backends that exited and what a child ran and reaped), read from `/proc/<pid>/stat`; a child that exits
    while the tree is read is left out of that sample and counted in the next one's. Null with "no --pg-cpu-source" unless set.
    Both `pgCpu` and the window's `cpuMs.postgres` include the `db` sampler's own backend (one statement per second).
  - `io` (`--io-device <name>`, `BENCH_IO_DEVICE`): the device's line of `/proc/diskstats` (the name exactly, not a partition):
    `reads` (field 4), `writes` (8), `writeMs` (11), `ioMs` (13) as deltas, `utilPercent` = Δ ioMs over the sample's own
    interval. Null with "no --io-device" unless named; a device not listed or an unreadable file is null with that reason.
- **Settle probe** (CORE-15b, F-27): the open settle asks whether `work` is empty first and counts the recorded messages
  (`count(distinct id)`) only then, once per probe, one probe per second; the closed-loop settles keep their 5 ms poll with the
  same order. `bench/run.sh` scenario `open` adds BENCH_IO_DEVICE and BENCH_PG_STATEMENTS=1 (creates the extension in BENCH_DB
  before the run; a refusal is printed and the run goes on) and prints the window's commits/s and WAL syncs/s (the `db` series
  summed over `scheduled` / `offeredRate` seconds, n/a when an entry is unknown) and the top statement by time.

## CORE-2 — ClickHouse payload compression — cloud VM, 4 vCPU

Date: 2026-11-04. Commit: the CORE-2 working tree on d2e2845 (records labelled `d2e2845+dirty`). Machine: Intel Xeon @ 2.80 GHz
× 4 vCPU, 15.7 GiB, kernel 6.18.44-fc-v230, JDK 25.0.5, Docker 29.9.2. ClickHouse `clickhouse/clickhouse-server:25.8.33.6` (the
compose pin) started by `BENCH_SCENARIOS=clickhouse bench/run.sh` with `docker run`, default server settings (only
`CLICKHOUSE_PASSWORD` set), data inside the container on the VM disk, removed with the container after the run. Observed server
settings: max_server_memory_usage 14.1 GiB (0.9 × RAM), index_granularity_bytes 10 MiB, max_compress_block_size 1 MiB.
Harness `ClickHouseCompressionMain` (JDK HttpClient, ClickHouse HTTP interface): per cell a fresh table
`(flow LowCardinality(String), created_at DateTime64(3), id String, payload String CODEC(ZSTD(n)))`, MergeTree `ORDER BY (flow,
created_at, id)`; payloads generated (`InvoiceGenerator`, seed 20261104: the demo invoice shape plus dates, partner, line text,
amounts and total; lines appended to the target size; `mixed` = 200 partners with own catalogs and 8 flows, `similar` = one
partner's template and one flow; JSON = the same content, compact); inserted in RowBinary batches of at most 64 MiB (100 KiB: 4
inserts, 1 MiB: 8, 10 MiB: 17, 50 MiB: one payload per insert, 20), then `OPTIMIZE TABLE … FINAL`; then 50 warm-up and 200 timed
random reads `SELECT payload … WHERE id = {id} FORMAT RawBLOB` (client-side to the last byte; every read checked against the
inserted length and CRC32C: 0 mismatches). Counts: 100 KiB × 2 000, 1 MiB × 500, 10 MiB × 100, 50 MiB × 20 (200 MiB to 1 GiB raw
per cell; 33.9 GB raw per pass of 48 cells). Every run took < 5 min (max 122 s), so every cell ran 3 times; median [min–max].
Raw JSON agent/work/CORE-2-run.json (merged), parts and logs agent/work/CORE-2-run-part{1,2,3}.json, CORE-2-run.log,
CORE-2-resume.log (not committed). Other load on the VM during the first 43 cells was not recorded.

**Harness edits after the run (review, for the IT `ClickHouseCompressionMainIT`):** arguments checked up front (size against the
batch, counts, zstd level 1..22, runs); the batching moved into an inner class (same rule: a row that would overflow 64 MiB
starts the next insert); the read check compares one value (length and CRC32C together); the memory sampler runs until it is
interrupted and reports `serverMemorySamples`; two dead empty/`\N` guards in the TSV parsing removed; the merge fan-in
(`length(merged_from)` in `system.part_log`: `mergeFanInMax`, `mergePeakFanIn`, `finalMergeFanIn`) added. **Recheck with the
edited harness** (2026-11-04, the 2.10 GHz VM; `BENCH_CH_ARGS="--sizes 100,51200 --counts 2000,20 --mixes similar --formats xml
--levels 1 --runs 1"`, agent/work/CORE-2-recheck.log/.json): 100 KiB similar xml zstd 1 ratio 8.53 and merge peak 123 MiB (table:
8.53 / 123), one merge of 4 parts; 50 MiB similar xml zstd 1 ratio 8.62 and merge peak 582 MiB (table: 8.62 / 582), 4 merges, the
peak one (the final OPTIMIZE merge) of 5 parts, the largest of 6. Ratio and merge peak reproduced; times not compared (other CPU).

**Five cells ran after a restart, on another VM (marked †).** The whole VM restarted during 50 MiB similar xml zstd 3 run 3
(runs 1 and 2 were logged, the cell's record was not written); the five missing cells (50 MiB similar: xml zstd 3, 9; json zstd 1,
3, 9) were re-run with the same seed after the restart, on a VM that had changed: kernel 6.18.44-fc-v230 → **v233**, Intel Xeon
@ 2.80 GHz → **2.10 GHz**, while another session's Maven build ran (load 1.8–5.1). As a
control, the completed cell 50 MiB similar xml zstd 1 was run again there: ratio 8.62 (same), merge peak 582 MiB (same), insert
4.1 s (4.0 s before), OPTIMIZE 4.4 s (5.5 s), read p50 137.6 ms (199.0 ms), p99 198.2 ms (350.2 ms). The † rows' ratios and
memory are comparable with the others; their times are not (reads ran 31 % faster in the control, zstd 9 inserts 37–44 % faster
than in the other 50 MiB zstd 9 rows).

Columns: ratio (part) = `system.parts_columns` data_uncompressed_bytes / data_compressed_bytes of the one active part after
OPTIMIZE (the whole part; the payload column alone, column_data_*, differs by ≤ 0.04); insert s = sum of the inserts'
query_duration_ms (`system.query_log`); insert peak = max memory_usage of one insert; OPTIMIZE s = its query_duration_ms;
merge peak = max peak_memory_usage over all merges of the table (`system.part_log`; the OPTIMIZE query's own memory_usage is
~1.2 MiB, the merge is not accounted to it); server peak = `system.metrics` MemoryTracking sampled every 100 ms during inserts
and OPTIMIZE (it includes caches and grows over the session: idle 67 MiB at the start, so it is an upper bound, not the cell's
cost); read bytes = average read_bytes per timed read on the server; failed = insert, merge or OPTIMIZE errors, query
exceptions and read mismatches over all runs.

| size × count | mix | format | zstd | runs | ratio (part) | ratio (payload col) | insert s (server, sum) | insert peak MiB | OPTIMIZE FINAL s | merge peak MiB (part_log) | server peak MiB | read p50 ms | read p99 ms | read server p50 ms | read bytes/read MiB | failed |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 100 KiB × 2000 | mixed | xml | 1 | 3 | 7.09 [7.08–7.09] | 7.10 [7.10–7.11] | 1.1 [1.0–1.5] | 141 | 1.0 [0.9–1.2] | 145 | 229 [210–236] | 16.0 [15.2–16.9] | 43.3 [42.1–45.8] | 13 [11–14] | 6.4 [6.2–6.5] | 0 |
| 100 KiB × 2000 | mixed | xml | 3 | 3 | 6.89 [6.88–6.89] | 6.91 [6.90–6.91] | 1.1 [1.1–1.3] | 141 | 1.1 [1.1–1.2] | 145 | 247 [238–250] | 16.6 [16.2–17.1] | 35.0 [32.0–35.2] | 14 | 6.4 [6.2–6.5] | 0 |
| 100 KiB × 2000 | mixed | xml | 9 | 3 | 8.15 [8.14–8.15] | 8.17 [8.16–8.17] | 5.1 [4.5–5.1] | 155 | 5.3 [4.7–5.3] | 145 | 291 [284–293] | 14.7 [14.5–14.8] | 38.4 [31.4–43.0] | 13 | 6.4 [6.2–6.5] | 0 |
| 100 KiB × 2000 | mixed | json | 1 | 3 | 5.59 [5.59–5.60] | 5.60 [5.60–5.61] | 1.1 [1.0–1.2] | 141 | 1.2 [1.1–1.3] | 145 | 298 [291–300] | 16.2 [16.1–16.3] | 33.0 [31.4–43.0] | 14 | 6.3 [6.2–6.5] | 0 |
| 100 KiB × 2000 | mixed | json | 3 | 3 | 5.39 [5.38–5.39] | 5.40 [5.39–5.40] | 1.4 [1.3–1.5] | 141 | 1.6 [1.6–1.7] | 145 | 317 [307–325] | 16.9 [16.6–17.7] | 39.2 [35.6–39.5] | 15 [15–16] | 6.3 [6.2–6.5] | 0 |
| 100 KiB × 2000 | mixed | json | 9 | 3 | 6.28 [6.27–6.28] | 6.29 | 5.4 [5.3–6.5] | 155 | 6.2 [5.5–6.8] | 145 | 376 [352–387] | 17.2 [15.9–17.8] | 35.4 [34.0–45.5] | 15 [14–16] | 6.3 [6.2–6.5] | 0 |
| 100 KiB × 2000 | similar | xml | 1 | 3 | 8.53 | 8.56 | 1.0 [0.8–1.3] | 98 | 1.4 [0.8–1.6] | 123 | 356 [352–358] | 14.1 [13.6–15.8] | 34.2 [27.3–61.0] | 12 [12–13] | 6.7 [6.3–6.8] | 0 |
| 100 KiB × 2000 | similar | xml | 3 | 3 | 8.52 | 8.55 | 0.9 [0.9–1.6] | 98 | 0.9 [0.8–0.9] | 123 | 359 [359–366] | 15.2 [12.4–16.0] | 31.4 [28.5–37.8] | 13 [10–14] | 6.7 [6.3–6.8] | 0 |
| 100 KiB × 2000 | similar | xml | 9 | 3 | 9.94 | 9.98 | 4.6 [4.1–4.7] | 98 | 4.4 [4.1–5.4] | 123 | 390 [384–760] | 12.6 [11.8–13.9] | 32.4 [24.5–34.3] | 11 [10–12] | 6.7 [6.3–6.8] | 0 |
| 100 KiB × 2000 | similar | json | 1 | 3 | 6.53 | 6.55 | 1.0 [0.9–1.0] | 98 | 0.9 [0.9–1.2] | 123 | 403 [397–416] | 16.6 [14.5–16.6] | 42.8 [40.2–43.1] | 15 [12–15] | 6.7 [6.3–6.8] | 0 |
| 100 KiB × 2000 | similar | json | 3 | 3 | 6.51 | 6.52 | 1.1 [1.0–1.1] | 98 | 1.1 | 123 | 415 [411–430] | 16.4 [16.1–16.5] | 36.1 [33.2–50.5] | 14 [14–15] | 6.7 [6.3–6.8] | 0 |
| 100 KiB × 2000 | similar | json | 9 | 3 | 7.57 | 7.59 | 5.0 [5.0–5.3] | 98 | 4.8 [4.6–4.9] | 123 | 526 [510–817] | 14.7 [13.5–16.0] | 37.8 [35.3–43.5] | 13 [12–14] | 6.7 [6.3–6.8] | 0 |
| 1 MiB × 500 | mixed | xml | 1 | 3 | 8.32 | 8.32 | 2.9 [2.8–3.0] | 141 | 3.5 [3.2–3.8] | 200 | 706 [685–843] | 18.9 [18.2–19.6] | 43.4 [41.4–45.7] | 16 [15–17] | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | mixed | xml | 3 | 3 | 8.26 | 8.26 | 3.1 [2.8–4.0] | 141 | 4.7 [4.7–4.8] | 200 | 712 [700–727] | 19.1 [19.1–20.1] | 43.5 [41.2–46.8] | 16 [16–17] | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | mixed | xml | 9 | 3 | 9.67 [9.66–9.67] | 9.67 | 12.5 [12.4–13.7] | 155 | 17.4 [17.3–17.9] | 200 | 807 [800–829] | 18.7 [17.4–19.3] | 40.9 [39.3–47.4] | 16 [14–16] | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | mixed | json | 1 | 3 | 6.42 | 6.42 | 2.6 [2.5–2.8] | 141 | 4.5 [3.9–4.6] | 200 | 776 [775–788] | 20.2 [20.0–20.4] | 40.0 [38.7–44.2] | 17 | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | mixed | json | 3 | 3 | 6.35 | 6.35 | 3.2 [3.0–3.4] | 141 | 5.0 [4.9–5.1] | 200 | 767 [759–821] | 21.0 [19.1–21.5] | 54.2 [36.6–54.2] | 18 [16–18] | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | mixed | json | 9 | 3 | 7.40 | 7.40 | 14.3 [13.8–14.5] | 155 | 22.4 [21.9–22.8] | 200 | 802 [774–837] | 19.5 [19.2–19.6] | 39.1 [38.1–43.0] | 16 | 6.5 [6.4–6.8] | 0 |
| 1 MiB × 500 | similar | xml | 1 | 3 | 8.52 | 8.52 | 2.0 [1.9–2.2] | 98 | 2.8 [2.6–3.0] | 178 | 683 [675–692] | 20.2 [19.3–20.9] | 44.2 [37.7–51.9] | 17 [16–17] | 7.4 [6.9–7.6] | 0 |
| 1 MiB × 500 | similar | xml | 3 | 3 | 8.44 | 8.45 | 2.6 [2.5–2.6] | 98 | 3.1 [3.0–3.2] | 178 | 660 [657–679] | 21.3 [20.2–22.1] | 46.1 [45.1–50.8] | 18 [17–18] | 7.4 [6.9–7.6] | 0 |
| 1 MiB × 500 | similar | xml | 9 | 3 | 9.85 | 9.85 | 12.0 [11.4–12.2] | 98 | 17.0 [16.0–18.2] | 178 | 692 [687–693] | 19.0 [18.4–19.3] | 41.3 [35.8–45.0] | 16 [15–16] | 7.4 [6.9–7.6] | 0 |
| 1 MiB × 500 | similar | json | 1 | 3 | 6.55 | 6.55 | 2.5 [2.3–2.5] | 98 | 3.6 [3.5–3.7] | 178 | 657 [643–669] | 20.9 [20.2–22.0] | 48.5 [39.1–48.5] | 18 [17–19] | 7.4 [6.9–7.6] | 0 |
| 1 MiB × 500 | similar | json | 3 | 3 | 6.47 | 6.47 | 2.7 [2.7–2.9] | 98 | 4.7 [4.2–4.8] | 178 | 662 [655–667] | 21.1 [20.1–21.4] | 40.5 [38.5–41.4] | 18 [17–18] | 7.4 [6.9–7.6] | 0 |
| 1 MiB × 500 | similar | json | 9 | 3 | 7.52 | 7.52 | 13.1 [12.7–13.9] | 98 | 21.8 [19.8–22.0] | 178 | 690 [687–701] | 21.0 [20.2–22.5] | 49.8 [39.5–60.2] | 18 [17–19] | 7.4 [6.9–7.6] | 0 |
| 10 MiB × 100 | mixed | xml | 1 | 3 | 8.43 | 8.43 | 4.9 [4.8–5.2] | 141 | 4.4 [4.3–4.4] | 199 | 732 [722–739] | 49.3 [48.2–49.6] | 68.2 [64.9–71.9] | 29 [28–29] | 10.0 | 0 |
| 10 MiB × 100 | mixed | xml | 3 | 3 | 8.38 | 8.38 | 5.8 [5.5–6.5] | 141 | 5.2 [5.2–5.4] | 199 | 726 [714–1091] | 51.0 [50.2–51.7] | 68.9 [67.6–81.3] | 30 | 10.0 | 0 |
| 10 MiB × 100 | mixed | xml | 9 | 3 | 9.82 | 9.82 | 24.3 [24.0–25.3] | 155 | 26.0 [25.8–27.6] | 199 | 748 [736–750] | 48.6 [47.0–49.4] | 73.3 [62.0–80.3] | 29 [28–30] | 10.0 | 0 |
| 10 MiB × 100 | mixed | json | 1 | 3 | 6.52 | 6.52 | 5.9 [5.7–6.0] | 141 | 5.6 [5.5–5.9] | 200 | 707 [703–772] | 48.2 [47.2–48.3] | 71.2 [71.2–71.3] | 30 [29–30] | 10.0 | 0 |
| 10 MiB × 100 | mixed | json | 3 | 3 | 6.44 | 6.44 | 7.0 [6.4–7.1] | 141 | 6.7 [6.1–7.0] | 200 | 735 [734–765] | 49.0 [48.1–49.0] | 69.2 [66.1–69.4] | 31 [29–32] | 10.0 | 0 |
| 10 MiB × 100 | mixed | json | 9 | 3 | 7.53 | 7.53 | 28.7 [26.3–30.3] | 155 | 30.6 [27.8–33.3] | 200 | 724 [723–796] | 49.8 [47.2–50.1] | 67.5 [66.8–73.9] | 31 [29–32] | 10.0 | 0 |
| 10 MiB × 100 | similar | xml | 1 | 3 | 8.57 | 8.57 | 4.7 [4.2–4.8] | 98 | 5.0 [4.3–5.1] | 199 | 622 [615–637] | 51.0 [47.1–52.1] | 74.2 [69.4–75.5] | 31 [29–32] | 10.0 | 0 |
| 10 MiB × 100 | similar | xml | 3 | 3 | 8.47 | 8.47 | 5.2 [4.8–5.4] | 98 | 5.1 [5.1–5.5] | 199 | 617 [606–638] | 48.0 [47.5–49.1] | 68.2 [65.2–75.2] | 30 [29–30] | 10.0 | 0 |
| 10 MiB × 100 | similar | xml | 9 | 3 | 9.92 | 9.92 | 25.4 [25.0–26.2] | 98 | 23.2 [22.9–25.1] | 199 | 668 [654–676] | 49.3 [44.5–50.2] | 80.2 [57.4–96.1] | 31 [28–32] | 10.0 | 0 |
| 10 MiB × 100 | similar | json | 1 | 3 | 6.62 | 6.62 | 4.8 [4.7–4.9] | 98 | 5.3 [5.2–5.3] | 200 | 647 [638–652] | 47.9 [46.4–49.3] | 69.0 [68.0–72.3] | 29 [29–33] | 10.0 | 0 |
| 10 MiB × 100 | similar | json | 3 | 3 | 6.52 | 6.52 | 5.6 [5.5–5.7] | 98 | 6.1 [6.0–6.4] | 200 | 639 [628–641] | 47.9 [47.6–48.5] | 65.3 [62.6–71.4] | 32 [31–32] | 10.0 | 0 |
| 10 MiB × 100 | similar | json | 9 | 3 | 7.60 | 7.60 | 27.0 [25.4–28.0] | 98 | 27.2 [26.5–29.6] | 200 | 955 [853–1037] | 49.7 [46.5–50.1] | 76.0 [70.9–77.2] | 33 [30–33] | 10.0 | 0 |
| 50 MiB × 20 | mixed | xml | 1 | 3 | 8.49 | 8.49 | 5.6 [4.4–5.9] | 79 | 6.7 [4.5–6.8] | 582 [580–582] | 940 [913–1115] | 222.0 [218.5–226.9] | 333.9 [330.8–340.6] | 161 [159–165] | 50.0 | 0 |
| 50 MiB × 20 | mixed | xml | 3 | 3 | 8.42 | 8.42 | 5.7 [4.5–5.8] | 79 | 6.0 [4.9–6.3] | 582 [580–582] | 891 [877–912] | 221.4 [212.7–221.7] | 349.4 [296.9–550.9] | 159 [151–166] | 50.0 | 0 |
| 50 MiB × 20 | mixed | xml | 9 | 3 | 9.87 | 9.87 | 24.8 [24.7–26.3] | 91 | 27.2 [26.4–29.8] | 582 [580–582] | 1037 [891–1190] | 219.4 [219.1–227.7] | 529.0 [356.0–600.6] | 156 [155–161] | 50.0 | 0 |
| 50 MiB × 20 | mixed | json | 1 | 3 | 6.56 | 6.56 | 5.2 [4.4–5.4] | 79 | 5.9 [5.6–7.3] | 582 [580–582] | 897 [888–900] | 216.2 [206.6–216.8] | 307.1 [285.1–333.0] | 160 [154–161] | 50.0 | 0 |
| 50 MiB × 20 | mixed | json | 3 | 3 | 6.50 | 6.50 | 5.2 [5.2–5.4] | 79 | 7.0 [6.8–7.6] | 582 [580–582] | 877 [876–887] | 209.0 [203.8–209.5] | 263.4 [256.4–268.4] | 153 [151–155] | 50.0 | 0 |
| 50 MiB × 20 | mixed | json | 9 | 3 | 7.60 | 7.60 | 25.1 [21.4–25.2] | 91 | 29.7 [26.0–29.8] | 582 [580–582] | 904 [895–962] | 203.0 [195.1–206.1] | 260.4 [249.2–338.8] | 150 [142–150] | 50.0 | 0 |
| 50 MiB × 20 | similar | xml | 1 | 3 | 8.62 | 8.62 | 4.0 [3.4–4.7] | 79 | 5.5 [4.8–5.8] | 582 | 890 [883–891] | 199.0 [195.9–206.8] | 350.2 [254.8–365.9] | 147 [142–152] | 50.0 | 0 |
| 50 MiB × 20 † | similar | xml | 3 | 3 | 8.51 | 8.51 | 3.4 [3.1–3.4] | 79 | 4.7 [4.6–5.0] | 582 | 712 [691–754] | 136.1 [132.7–136.9] | 176.0 [170.1–184.2] | 98 [95–99] | 50.0 | 0 |
| 50 MiB × 20 † | similar | xml | 9 | 3 | 9.97 | 9.97 | 13.9 [12.6–15.1] | 91 | 15.2 [14.4–15.8] | 582 | 806 [767–909] | 129.3 [129.2–135.5] | 173.5 [173.0–245.7] | 92 [92–94] | 50.0 | 0 |
| 50 MiB × 20 † | similar | json | 1 | 3 | 6.66 | 6.66 | 3.4 [3.4–3.5] | 79 | 5.1 [5.0–5.7] | 582 | 757 [716–779] | 146.0 [143.1–147.1] | 186.3 [176.4–192.2] | 112 [108–112] | 50.0 | 0 |
| 50 MiB × 20 † | similar | json | 3 | 3 | 6.57 | 6.57 | 3.8 [3.6–4.2] | 79 | 6.2 [5.0–6.4] | 582 | 828 [805–855] | 146.0 [134.3–155.3] | 213.6 [178.1–233.3] | 108 [101–114] | 50.0 | 0 |
| 50 MiB × 20 † | similar | json | 9 | 3 | 7.67 | 7.67 | 15.7 [15.6–15.9] | 91 | 18.3 [17.4–22.8] | 582 | 928 [888–961] | 143.7 [129.8–144.9] | 192.3 [191.0–220.2] | 105 [98–106] | 50.0 | 0 |

- **Nothing failed.** 144 runs, 0 insert, merge or OPTIMIZE errors, 0 query exceptions, 0 read mismatches; every table ended in
  one Wide part. 50 MiB payloads in one 1 GiB table fit the default server limits on this VM.
- **The ratio depends on the format and the level, hardly on the size.** zstd 1: XML 7.1–8.6 (100 KiB mixed is the low end), JSON
  5.6–6.7. zstd 9 is 12–17 % better than zstd 1 in every cell; zstd 3 is 0.1–3.6 % *worse* than zstd 1 in every cell (observed,
  not explained here). `similar` beats `mixed` by 1–24 %, most at 100 KiB.
- **zstd 9 costs 4.3–6.0× the insert time and 3.0–6.1× the OPTIMIZE time of zstd 1** (non-† cells): e.g. 10 MiB mixed XML ingests
  at 215 MB/s raw with zstd 1 and 43 MB/s with zstd 9 (one insert stream, raw bytes / server insert time).
- **Insert memory follows the batch, not the payload**: 98–155 MiB per 64 MiB batch for 100 KiB–10 MiB payloads, 79–91 MiB for
  a single 50 MiB payload.
- **Merge memory follows the payload from 10 MiB on**: 123–145 MiB (100 KiB), 178–200 MiB (1 MiB), 199–200 MiB (10 MiB),
  **582 MiB (50 MiB)** peak per merge, the same for every level, format and mix. A table here holds one cell's parts only: 4
  inserts (100 KiB), 8 (1 MiB), 17 (10 MiB) or 20 (50 MiB), so a merge combined at most that many parts; the fan-in observed in
  the recheck was 4 (100 KiB) and 5 at the 50 MiB peak (6 the largest). The harness runs one table at a time; how many such
  merges run at once in production (background pool) was not measured.
- **A small payload is not a small read**: a read by id reads its whole granule (index_granularity_bytes 10 MiB): 6.3–7.4 MiB per
  read for 100 KiB and 1 MiB payloads, so p50 is 13–21 ms at both sizes; 10 MiB reads take 48–51 ms p50 (65–80 ms p99), 50 MiB
  reads 199–222 ms p50 (260–529 ms p99; non-† rows). Reads filter on id only (the third key column) over at most 2 000 rows per
  table; a production table with millions of rows was not measured.

**Proposal for the owner (CORE-2):** store payloads inline in ClickHouse up to **10 MiB**, column codec **ZSTD(1)**.
- Size, decided by merge memory: a 50 MiB payload costs **582 MiB per merge** against 199–200 MiB for 10 MiB (part_log
  peak_memory_usage, every cell), and its read takes 199–222 ms p50 against 48–51 ms. Nothing failed at 50 MiB on this VM, so 50 MiB
  is a possible bound if the owner accepts ~0.6 GiB per concurrent merge of such parts.
- **Limit of this evidence**: the merge peaks were measured at the fan-in observed here (4 parts at 100 KiB, 5 at the 50 MiB
  peak, at most 20 parts per table); a long-lived table's merges may combine more parts, and their peak was not measured. The
  10 MiB bound and the ~0.6 GiB per 50 MiB merge hold for the observed fan-in only; concurrent merges were not measured either.
- Level, decided by ingest time: ZSTD(9) gains 12–17 % ratio for 4.3–6.0× the insert time (43 vs 215 MB/s per stream at 10 MiB);
  ZSTD(3) is not better than ZSTD(1) on these payloads.

---

## FIX-108 — CPU sampling overhead (partial: round 1 only) — cloud VM, 4 vCPU

Date: 2026-11-02. Commits: the FIX-108 working tree on 84b47f0 (records labelled `84b47f0+dirty`) and the parent 84b47f0 (a git
worktree, records `node-cpu-<step>-c<c>-parent-r<round>`, n = 3; xslt c64 n = 2). Machine: Intel Xeon @ 2.80 GHz × 4 vCPU, kernel
6.18.44-fc-v185, JDK 25.0.5, native Postgres. `BENCH_SCENARIOS=cpu bench/run.sh`: sync flow, 20 000 messages after 1 000 warm-up,
default maxInFlight 64×c; exit 3 kept only with 0 errors (refusals are FIX-113). Logs: agent/work/FIX-108-bench6.log,
-parent-bench6.log (not committed); records in bench/out/node-cpu-*.json (not committed).

**The `off` rows predate the owner decision of 2026-11-03:** they ran with every step wrapped in a disabled `io.flottila.Step`; the committed code wraps no step with sampling off, so `off` is now the parent's stage list and these rows are not the commit's off configuration.

**Not a complete measurement.** Round 1 only (n = 1 per tree row): the script stopped at `node-cpu-xslt-c64-pt0.004s-r1` with
"writer backlog full … snapshotWriteFailures rose from 0 to 5366" (F-13 / FIX-66; the parent's xslt c64 r1 stopped the same way),
and the first records ran beside a parent `mvn` build. No overhead claim is made from these rows; FIX-112 re-measures (3 rounds)
before it decides default-on.

| step, c | sampling | msg/s | p50 ms | p99 ms | process CPU ms per request sent | refused |
|---|---|---|---|---|---|---|
| passthrough, 1 | off | 668 | 0.78 | 6.9 | 1.39 | 5 350 |
| passthrough, 1 | PT0.004S | 665 | 1.19 | 7.1 | 2.02 | 435 |
| passthrough, 1 | PT0.002S | 660 | 1.38 | 4.4 | 2.16 | 0 |
| passthrough, 1 | parent | 747 [707–769] | 1.23 [1.15–1.29] | 3.9 [3.8–4.0] | – | 108 |
| passthrough, 64 | off | 988 | 18.09 | 62.8 | 0.92 | 13 456 |
| passthrough, 64 | PT0.004S | 851 | 20.15 | 81.5 | 1.11 | 13 283 |
| passthrough, 64 | PT0.002S | 872 | 19.31 | 79.3 | 1.06 | 13 200 |
| passthrough, 64 | parent | 942 [933–1049] | 17.29 [16.77–18.59] | 64.5 [62.5–77.3] | – | 40 649 |
| xslt, 1 | off | 82 | 10.14 | 30.8 | 13.42 | 2 637 |
| xslt, 1 | PT0.004S | 85 | 9.95 | 25.0 | 12.89 | 2 749 |
| xslt, 1 | PT0.002S | 93 | 9.24 | 24.0 | 12.33 | 2 662 |
| xslt, 1 | parent | 86 [86–87] | 9.92 [9.85–10.04] | 21.9 [21.9–22.4] | – | 8 171 |
| xslt, 64 | off | 229 | 249.53 | 611.5 | 10.64 | 1 833 |
| xslt, 64 | PT0.004S / PT0.002S | no record (stopped, see above) | | | | |
| xslt, 64 | parent | 235 [233–238] | 243.16 [240.99–245.33] | 654.4 [649.6–659.2] | – | 2 887 |

Reading: one run per tree row; parent rows median [min–max] of its runs, refused summed over them (per run in the records —
the parent's passthrough c1 runs refused 2, 20 and 86, the tree's sampling-off run 5 350: FIX-113). Process CPU is divided by every
request sent, refusals included. The sampler's own columns (samples, lost) are left out: NodeBenchMain read the endpoint without
waiting out the 5–10 s read lag (passthrough c64 shows the warm-up's 1 000 executions only), and `lost` is JVM-wide, so it must be
divided by virtual plus platform samples (these records give 10.6–16.9 % passthrough, 4.1–4.3 % xslt, over a window that is not the
measured one). FIX-112 waits two read cycles before it reads, then states lost.

## Hand-over gate (GATE) — commit fea6c5c — cloud VM, 4 vCPU

Date: 2026-10-30. Commit: fea6c5c (FIX-107, the last commit before the gate review). Machine: Intel Xeon @ 2.80 GHz × 4 vCPU,
16 GiB, kernel 6.18.44, Java 25.0.5 HotSpot, native PostgreSQL 16.15 (default config, `synchronous_commit` on); load 0.98
before the batch, no stack running (target/GATE2-bench.log :1-5). Harness and settings as in the Phase 1 gate section below
(`NodeBenchMain` via bench/run.sh, `LedgerMain`, `StreamHeapIT`); **one run per cell** for sync and ACK (the gate packet), three
runs for the ledger and the 50 MB body. Raw JSON: the session's target/GATE2-json/ (node-ack-c{1,8,64}.json, sync-c{1,8}-*.json,
ledger2000-run{1,2,3}.json); the node-ack-c*-r{1,2,3}.json files in that folder are copies of the committed bench/out files (earlier runs), not this one.

**Gate verdict (GATE.md check 9):**

| threshold | measured on fea6c5c | verdict |
|---|---|---|
| kill -9 ledger 2000/2000 (sent = final-step rows, DLQ 0, work 0) | 2000/2000/2000 in 3 of 3 runs; missing 0, DLQ 0, work 0; node 1 exit 137 after ~1000 sent | **met** |
| sync platform overhead < 2 ms p50 | c=1: 0.77 ms metadata-only, 1.11 ms keep; c=8: 1.69 metadata-only, 4.66 keep | **met at c=1** (as P1); not under load |
| durable ACK p99 as measured (F-14, F-18: < 5 ms is a tuning target) | c=1 7.91 ms, c=8 35.70 ms, c=64 157.62 ms | recorded; target missed (ISSUE-2 answered, F-18) |
| 50 MB body through a stream step without heap growth | StreamHeapIT at -Xmx56m: −303 336 / −62 400 / −300 184 B, 1/1 green each, no OOM | **met** |
| coverage and mutation of the gate commit | table below (CI run 146) | see table |

**Ledger (`LedgerMain`, 2000 messages, concurrency 8, kill -9 of node 1 mid-run, node 2 drains; target/GATE2-ledger2000.log):**

| run | sent | final-step rows | missing | DLQ | work | duplicates (partner) | re-sent by client | saved, unACKed at kill | held → kill ms |
|---|---|---|---|---|---|---|---|---|---|
| 1 | 2000 | 2000 | 0 | 0 | 0 | 8 | 6 | 1 | −1 |
| 2 | 2000 | 2000 | 0 | 0 | 0 | 4 | 6 | 1 | 15 |
| 3 | 2000 | 2000 | 0 | 0 | 0 | 9 | 7 | 1 | 43 |

Duplicates are outbound resends after the kill (at-least-once, expected), not extra messages. The run used `LedgerMain` directly:
LedgerIT in the tree runs 40 and 200 messages only; the first scripted LedgerIT/StreamHeapIT attempts in GATE2-bench.log :6-15 failed
on a wrong `-Dit.test` reactor invocation and were re-run (GATE2-ledger2000.log, GATE2-StreamHeap{1,2,3}.log).

**Sync request/reply (overhead = p50(flow) − p50(raw), same client; one run each):**

| run | p50 ms | p99 ms | msg/s | overhead p50 ms | raw p50 ms |
|---|---|---|---|---|---|
| metadata-only c=1 | 0.95 | 3.07 | 933 | 0.77 | 0.18 |
| keep c=1 | 1.25 | 4.40 | 717 | 1.11 | 0.14 |
| metadata-only c=8 | 2.73 | 10.86 | 2402 | 1.69 | 1.03 |
| keep c=8 | 6.05 | 18.09 | 1192 | 4.66 | 1.40 |

**Durable ACK (at-least-once HTTP → 202 after the one-transaction save, D-082; 20 000 + 1 000 warm-up; target/GATE2-ack.log :25/:45/:65):**

| run | p50 ms | p95 ms | p99 ms | max ms | msg/s |
|---|---|---|---|---|---|
| c=1 | 3.66 | 5.45 | 7.91 | 73.4 | 259 |
| c=8 | 13.50 | 26.40 | 35.70 | 172.9 | 540 |
| c=64 | 77.08 | 132.10 | 157.62 | 223.3 | 766 |

Against the P2-08 "after (1d5d507)" medians above (p99 8.80 / 41.38 / 163.29 ms at c=1/8/64): every cell is lower or within
that run's range — one run each here, P2-02D's dedupe table and P2-07's V10 indexes are on the path since; no verdict from one run
(the load regression stays F-18 / FIX-95).

### Gate commit fea6c5c — CI evidence (GATE, 2026-10-30)

Push run 145 (success) and dispatched run 146 = 41014601889 (jobs: build 123927964494, stack 123931660052, bench 123931660130,
dco 123927964797, mutation 123931660045). Coverage from `ci/coverage-baseline.json` at fea6c5c, which the build job's "baseline
describes this commit" step checked (±2 pp; the build job log reads "coverage: no decrease" and "baseline: current", target/GATE2-build-job.txt, full log GATE2-build-job-full.txt); PIT from the mutation job log (target/GATE2-pit-job.txt, full log target/GATE2-pit-job-full.txt). All floors met.

| module | line % | branch % | floor | PIT killed / generated | PIT floor |
|---|---|---|---|---|---|
| flottila-api | 99.2 | 100.0 | 90 | 172 / 173 (99 %) | 80 |
| flottila-core | 99.8 | 99.5 | 90 | 859 / 867 (99 %) | 80 |
| flottila-runtime | 99.7 | 99.7 | 75 (ITs counted) | — | — |
| flottila-cli | 98.7 | 100.0 | 75 | — | — |
| flottila-components/http | 99.3 | 93.3 | 75 | — | — |
| flottila-components/mock | 100.0 | 99.2 | 75 | — | — |
| flottila-components/sftp | 100.0 | 98.9 | 75 | — | — |
| flottila-steps/validate | 100.0 | 100.0 | 75 | — | — |
| flottila-steps/xslt | 100.0 | 100.0 | 75 | — | — |
| flottila-testkit | 98.0 | 95.8 | 75 | 577 / 747 (77 %, informational) | — |
| flottila-schemas | 99.0 | 99.5 | 75 | — | — |
| flottila-bench | 96.8 | 95.4 | 75 | — | — |

## P2-07 — the retention indexes (V10) on the durable ACK path — cloud VM, 4 vCPU

Date: 2026-10-30. Commits: before = a39a3ed (HEAD, a git worktree, schema 9) and after = a39a3ed + the P2-07 working tree
(schema 10: `messages(created_at, id, step)`, `bodies(created_at, message_id, step, part)`, `processed_ids(created_at,
scope, key_hash)`, D-088), the same `NodeBenchMain` source on both sides. Machine: this VM: kernel 6.18.44-fc-v185, 4 ×
"Intel(R) Xeon(R) Processor @ 2.80GHz" (model hidden), MemTotal 16 477 352 kB, /dev/vda virtio-blk ext4 (write_cache "write
back"), pg_wal on /dev/vda. Java 25.0.5, native PostgreSQL 16.15 (Ubuntu), default configuration; both records read from
pg_settings `synchronous_commit` on, `commit_delay` 0, `commit_siblings` 5, `wal_sync_method` fdatasync, `fsync` on,
`full_page_writes` on; node Pg pool 16. Harness: `NodeBenchMain --scenario ack --concurrency 8` (HTTP ingress → 202 after
the durable save, the worker and the passthrough → echo partner beside), 20 000 messages after 1 000 warm-up, body 132 B, a
fresh database per side, one run each, back to back (load average 1.08 when before started, 4.05 when after started: the
before run's tail). WAL B/msg = `pg_current_wal_lsn` delta of the cluster / messages; bodies B/msg =
`pg_total_relation_size('bodies')` delta (its indexes included) / messages. The measured cost of the V10 indexes is the bytes:
WAL per message +17 % (3 007 → 3 522 B) and bodies per message +27 % (668 → 846 B, the new bodies index) are structural — every
insert writes one more index entry, whatever the load. The latency and throughput differences (p50 +0.30 ms, p99 +2.2 ms, msg/s
−3 %) are confounded: one run per side, the after run starting at load 4.05, so they are not attributed to the indexes. No
verdict threshold. Raw JSON and the run manifest: the session's target/P2-07-raw/.

| config | c | p50 ms | p95 ms | p99 ms | max ms | msg/s | commits/msg | WAL syncs/msg | WAL B/msg | bodies B/msg |
|---|---|---|---|---|---|---|---|---|---|---|
| before (a39a3ed, V9) | 8 | 11.37 | 22.51 | 30.68 | 90.0 | 643 | 10.83 | 3.13 | 3 007 | 668 |
| after (P2-07, V10) | 8 | 11.67 | 23.50 | 32.85 | 69.3 | 621 | 10.82 | 3.09 | 3 522 | 846 |

## P2-08 — durable ACK, one transaction — cloud VM, 4 vCPU

Date: 2026-10-29. Commits: before = e2c8c53 (parent of P2-08a, a git worktree) and after = 1d5d507 (P2-08a, the ingress
body, ingress row and work item in one transaction, D-082), both with the P2-08b harness (`NodeBenchMain` compiled unchanged
on e2c8c53: `git diff --stat e2c8c53 1d5d507 -- flottila-bench` is empty, target/P2-08b-cleanup.log). Machine: this VM: kernel 6.18.44-fc-v185, 4 × "Intel(R) Xeon(R)
Processor @ 2.80GHz" (model hidden), MemTotal 16 477 352 kB, /dev/vda virtio-blk ext4 (discard, write_cache "write back"),
/dev/shm tmpfs. The host's storage behind /dev/vda is invisible to the guest: neither the device, its cache policy nor what
an fdatasync reaches on the host can be read from inside, so "durable" means what the guest's fdatasync returns. Java 25.0.5,
native PostgreSQL 16.15 (Ubuntu), default configuration; every record reads from pg_settings `synchronous_commit` on
(ALTER DATABASE by the bench), `commit_delay` 0 (214 in the commit_delay rows), `commit_siblings` 5, `wal_sync_method`
fdatasync, `fsync` on, `full_page_writes` on; node Pg pool 16 (`poolSize`, the default then; a record from CORE-17 on also carries `intakePoolSize`, the intake pool's share of it, D-130, and the default total is 21 = 5 + 16, F-33). The 5432 cluster's pg_wal is on /dev/vda ext4
(`df -T`, target/P2-08b-cleanup.log). `pg_test_fsync -s 5`, one 8 kB write, rerun after the cells with the command lines and
exit codes logged (target/P2-08b-fsync2.log): `-f /var/lib/postgresql/16/main/pg_wal/p208b_pg_test_fsync.tmp` fdatasync
2628 ops/s (381 µs/op), open_datasync 3104 ops/s (322 µs/op); `-f /dev/shm/p208b_pg_test_fsync.tmp` (the FLOOR's pg_wal
filesystem) fdatasync 963 458 ops/s, open_datasync 1 253 354 ops/s (1 µs/op). These differ from the first run before the
cells (target/P2-08b-raw/pg_test_fsync-{vda,shm}.txt, `-f /var/lib/postgresql/16/pg_test_fsync.tmp` on the same /dev/vda
ext4, outside pg_wal, and a file in the FLOOR's /dev/shm pg_wal dir; those command lines were not logged): fdatasync 2331
ops/s (429 µs/op), open_datasync 2364 ops/s (423 µs/op); /dev/shm fdatasync 779 901, open_datasync 1 277 972 ops/s. The
commit_delay below was chosen from the first run's 429 µs; the rerun's 381 µs would give 190 µs.

Harness: `NodeBenchMain --scenario ack` (HTTP ingress → 202 after the durable save; the worker and the passthrough → echo
partner run beside), 20 000 messages after 1 000 warm-up, c = 1, 8, 64; every cell is the median [min–max] of 3 runs, before
and after alternating (round 1 and 3 before first, round 2 after first), all 35 runs back to back (load average 0.8–8.2 when a
run started: the previous run's tail). The bench body is 132 B (passthrough invoice), far below the spool tier, so P2-08a's
spool-tier body read inside the transaction is not exercised here. commits/msg = Δ pg_stat_database.xact_commit of the
bench database over the window / 20 000 — every transaction: the ingress, the worker, the recording and every poll,
read-only ones included; WAL syncs/msg = Δ pg_stat_wal.wal_sync of the cluster / 20 000 (backends, walwriter, checkpointer).
Both counters are read 11 s after the last request on each side of the window (Postgres publishes a backend's counts at most
once a second while busy and 10 s after it went idle), so the after-read also counts the polls of those 11 s (not separated
out). commit_delay = ½ the first run's fdatasync latency = 214 µs, set with ALTER SYSTEM +
pg_reload_conf() by the role `flottila` (granted for the run by the postgres superuser `GRANT ALTER SYSTEM ON PARAMETER
commit_delay TO flottila` and `GRANT EXECUTE ON FUNCTION pg_reload_conf() TO flottila`), one pilot run per c (r0, not in the
table), then 3 kept. The commit_delay cells ran through a direct invocation (psql as `flottila`, then the cell driver), not
through `bench/run.sh` `BENCH_COMMIT_DELAY` and its EXIT trap. FLOOR: a second cluster on port 5440 (`initdb -X /dev/shm/…`,
default configuration, `synchronous_commit` on, data directory on /dev/vda, pg_wal on tmpfs), the after commit. State after
the runs, observed (target/P2-08b-cleanup.log): postgresql.auto.conf empty, commit_delay 0 (source default),
pg_parameter_acl empty, `flottila` without execute on pg_reload_conf(), the FLOOR data directory and its /dev/shm WAL absent,
one git worktree. Raw JSON: bench/out/p208b-*.json, copied with a manifest (cell, run, tree, load) to the session's
target/P2-08b-raw/.

| config | c | p50 ms | p99 ms | max ms | msg/s | commits/msg | WAL syncs/msg |
|---|---|---|---|---|---|---|---|
| before (e2c8c53) | 1 | 4.84 [4.74–4.88] | 10.58 [10.13–10.85] | 67.6 [61.3–85.2] | 195 [195–198] | 16.32 [16.30–16.32] | 6.99 [6.99–6.99] |
| after (1d5d507) | 1 | 4.06 [3.82–4.28] | 8.80 [8.13–9.25] | 61.2 [59.0–139.1] | 232 [222–248] | 12.33 [12.32–12.35] | 5.00 [5.00–5.00] |
| FLOOR — not durable | 1 | 3.48 [3.46–3.80] | 8.04 [7.71–8.70] | 38.0 [31.9–51.4] | 269 [247–272] | 12.23 [12.22–12.23] | 5.00 [5.00–5.00] |
| before (e2c8c53) | 8 | 14.35 [14.15–14.84] | 31.83 [31.68–33.07] | 63.1 [48.8–447.6] | 519 [507–526] | 13.84 [13.84–13.88] | 3.37 [3.34–3.37] |
| after (1d5d507) | 8 | 14.52 [14.13–14.86] | 41.38 [38.79–41.73] | 95.1 [86.7–395.5] | 505 [490–507] | 10.87 [10.86–10.87] | 3.10 [3.09–3.12] |
| after, commit_delay 214 µs | 8 | 13.32 [12.43–13.76] | 38.59 [34.70–40.29] | 71.4 [70.3–107.0] | 541 [521–586] | 10.82 [10.82–10.85] | 2.82 [2.82–2.83] |
| FLOOR — not durable | 8 | 13.92 [13.81–14.46] | 42.03 [40.75–42.48] | 87.4 [84.6–105.9] | 517 [496–517] | 10.87 [10.86–10.89] | 4.16 [4.15–4.17] |
| before (e2c8c53) | 64 | 69.52 [67.31–70.96] | 146.00 [143.69–164.26] | 237.4 [236.7–255.1] | 833 [810–896] | 12.39 [12.39–12.39] | 2.08 [2.08–2.10] |
| after (1d5d507) | 64 | 82.04 [81.58–87.96] | 163.29 [157.38–166.39] | 252.4 [229.1–282.2] | 733 [687–736] | 9.39 [9.37–9.39] | 1.89 [1.88–1.90] |
| after, commit_delay 214 µs | 64 | 80.46 [74.76–81.88] | 168.09 [156.97–171.62] | 267.9 [255.5–294.7] | 732 [728–789] | 9.39 [9.38–9.40] | 1.58 [1.57–1.58] |
| FLOOR — not durable | 64 | 86.43 [80.98–87.39] | 170.19 [165.22–178.71] | 299.3 [277.1–314.5] | 695 [694–741] | 9.40 [9.40–9.40] | 3.22 [3.20–3.23] |

**Verdict, c=1 against p99 < 5 ms: missed** — after 8.80 ms [8.13–9.25] durable (before 10.58 ms, −17 %); the FLOOR, with
the WAL on tmpfs, is 8.04 ms [7.71–8.70], also above 5 ms.

Reading: one transaction took 4.0 commits and 2.0 WAL syncs a message off the database at c=1 (16.32 → 12.33, 6.99 → 5.00),
3.0 / 0.27 at c=8 and 3.0 / 0.19 at c=64. At c=1 the WAL on tmpfs takes only 0.8 ms more off p99: the remaining 8 ms are
not the guest's fdatasync. Under load after is worse than before on every run at c=8 p99 (38.79–41.73 against 31.68–33.07)
and at c=64 p50 (81.58–87.96 against 67.31–70.96) and msg/s (687–736 against 810–896); the c=64 p99 median is 163.29 against
146.00 with overlapping ranges. The FLOOR is no better than after at c=8 and c=64 (p99 42.03, 170.19): there the WAL flush
does not set the tail either. That the tail is CPU-bound on 4 vCPU rests on the Phase 0 reading below only (c=64 p99 with
synchronous_commit off); this run did not measure CPU. commit_delay 214 µs, per kept run against the after median: c=8 p99
−2.6 %, −6.7 %, −16.1 %; c=64 +5.1 %, +2.9 %, −3.9 % — not ≥ 10 % on all 3 runs at either c, so it is recorded here only and
not put into deploy/compose.

## Phase 1 gate (P1-10) — cloud VM, 4 vCPU

Date: 2026-10-28. Commit: e129c77 (harness as of P1-10c). Machine: 4 vCPU, 15 GiB, no swap, Java 25.0.5 HotSpot, native
PostgreSQL 16.15 (default config, `synchronous_commit` on), Linux 6.18; load 0.2–0.7 before each batch, nothing else running
(the bench itself raises the load to 6–10 on 4 vCPU: client, node, partner and Postgres share the box). Harness:
`flottila-bench` `NodeBenchMain` (in-process Node, generated bench package, raw Vert.x echo partner), `LedgerMain`,
`StreamHeapMain`; 20 000 messages after 1 000 warm-up; every cell is the median [min–max] of 3 runs; raw JSON in the session's
target/P1-10d/. Spread is given where the harness reports per-run values; raw p50, WAL/bodies rates and the
worker latency, ingress and drain columns are medians only; the BatchingWriter pair is one run. Sync runs use maxInFlight
64 × concurrency (4096 at c=64): the sync permit is held until the run's trail closes (F-10), so a tight limit would refuse
what the trail still holds. Database `flottila_bench`, role created locally for the run (no secret in the repo).

**Gate verdict (GATE.md check 9, ARCHITECTURE §7/§13):**

| threshold | measured | verdict |
|---|---|---|
| kill -9 ledger 2000/2000 (sent = final-step rows, DLQ 0, work 0) | 2000/2000/2000, DLQ 0, work 0 in 3 of 3 runs; node 1 exit 137 | **met** |
| sync platform overhead < 2 ms p50 | c=1 (the prototype's definition): 0.74 ms metadata-only, 0.92 ms keep; c=8: 1.34 metadata-only, 3.77 keep; c=64 metadata-only 9.81 | **met at c=1**; not under load on 4 vCPU |
| durable ACK p99 < 5 ms (target) | 8.82 ms at c=1, 27.4 ms at c=8, 135 ms at c=64 | **missed** → ISSUE-2 |
| 50 MB body through a stream step without heap growth | growth +0.05 / −0.02 / +0.04 MiB at -Xmx64m, sha256 equal, no OOM | **met** |

**Sync request/reply (HTTP → passthrough → HTTP partner; overhead = p50(flow) − p50(raw), same client):**

| run | p50 ms | p99 ms | max ms | msg/s | overhead p50 ms | raw p50 ms | WAL MB/s | bodies MB/s | bodies GB/h |
|---|---|---|---|---|---|---|---|---|---|
| metadata-only c=1 | 0.89 [0.88–0.98] | 2.81 [2.81–3.03] | 16.6 [12.0–113] | 1027 [918–1036] | 0.74 [0.72–0.81] | 0.17 | 1.16 | 0 | 0 |
| metadata-only c=8 | 2.43 [2.36–2.46] | 10.48 [9.92–11.33] | 26.5 [20.0–29.0] | 2650 [2637–2658] | 1.34 [1.24–1.44] | 1.09 | 2.89 | 0 | 0 |
| metadata-only c=64 | 17.26 [16.69–19.81] | 51.99 [49.24–56.10] | 89.7 [72.8–101.6] | 3278 [2880–3419] | 9.81 [8.92–10.75] | 8.34 | 3.57 | 0 | 0 |
| keep c=1 | 1.10 [0.95–1.14] | 3.59 [3.59–3.80] | 65.7 [20.4–132] | 823 [793–927] | 0.92 [0.84–0.98] | 0.16 | 1.85 | 0.56 | 2.01 |
| keep c=8 | 4.81 [4.80–5.13] | 16.59 [15.62–18.76] | 115 [27–141] | 1438 [1349–1471] | 3.77 [3.74–4.17] | 1.04 | 3.17 | 0.96 | 3.46 |
| keep c=64 | failed 3/3 at settle — see below and F-13 | | | | | | | | |

**Durable ACK (at-least-once HTTP ingress → 202 after the durable save incl. the `bodies` insert, D-061; the worker runs beside):**

| run | p50 ms | p99 ms | max ms | msg/s | WAL MB/s | bodies MB/s | bodies GB/h |
|---|---|---|---|---|---|---|---|
| c=1 | 4.24 [4.23–4.25] | 8.82 [8.78–9.30] | 175 [39–286] | 223 [220–225] | 0.69 | 0.15 | 0.54 |
| c=8 | 11.89 [11.74–12.56] | 27.44 [27.13–27.94] | 53.1 [45.8–54.9] | 628 [605–635] | 1.83 | 0.42 | 1.52 |
| c=64 | 60.88 [60.09–62.88] | 135.2 [130.3–148.1] | 194 [169–221] | 955 [912–966] | 2.77 | 0.64 | 2.32 |

**Worker (items queued through the at-least-once ingress at c=64, claim → complete; numbers include the bench's claim/complete
triggers and the ingest):**

| run | claim→complete p50 / p99 ms | msg/s | ingress p50 / p99 ms, msg/s | drain tail ms | WAL MB/s | bodies GB/h |
|---|---|---|---|---|---|---|
| passthrough keep | 67.3 / 229.9 | 597 [583–615] | 59.8 / 129.0, 963 | 12 920 | 1.71 | 1.45 |
| passthrough metadata-only | 58.6 / 203.2 | 660 [656–668] | 61.3 / 142.1, 936 | 8 938 | 1.51 | 0.80 |
| 100 KB XSLT keep | 265.6 / 1209.6 | 180 [165–185] | 177.4 / 809.0, 331 | 51 588 | 41.85 | 143.8 |
| 100 KB XSLT metadata-only | 337.3 / 992.8 | 158 [152–158] | 235.8 / 688.9, 246 | 44 932 | 17.60 | 60.1 |

Metadata-only still grows `bodies`: the at-least-once ingress body is always durable (D-058), 100 KB per XSLT item.

**Kill -9 ledger** (`LedgerMain --messages 2000`, node 1 a child JVM SIGKILLed after ~1000 ACKs, node 2 on an empty data dir
restores from the deployment row and a shared archive directory — the P1-09c3b path; S3 is covered by LedgerIT):

| run | sent / acked / final rows | missing | DLQ | work | duplicates | re-sent | saved unACKed | held → kill ms |
|---|---|---|---|---|---|---|---|---|
| 1 | 2000 / 2000 / 2000 | 0 | 0 | 0 | 8 | 5 | 0 | 475 |
| 2 | 2000 / 2000 / 2000 | 0 | 0 | 0 | 10 | 7 | 2 | 377 |
| 3 | 2000 / 2000 / 2000 | 0 | 0 | 0 | 8 | 7 | 0 | 404 |

Held → kill stayed far below the 30 s producer timeout. Duplicates are at-least-once redeliveries, not losses.

**50 MiB through a stream step** (`StreamHeapMain --mb 50 --xmx 64m`, sync flow `stream-copy` → partner, heap after a forced GC):
heap before 12.2 MiB, after 12.3 / 12.2 / 12.3 MiB, growth +0.05 / −0.02 / +0.04 MiB, max heap 64.0 MiB, 4.9–5.2 s, HTTP 200
with 52 428 800 bytes, sha256 equal, no OOM. The verdict rests on the post-GC growth: at 64m one whole-body copy would
still fit beside the live set (12.2 + 50 = 62.2 MiB < 64), so this run does not also prove that buffering would OOM — FIX-65
moves the check to an -Xmx where before + 50 MiB > max. The node's default FLOTTILA_BLOB_MEMORY_BUDGET is 256 MiB against
the 64m child heap; one body only is in flight here. FIX-65: StreamHeapIT runs at -Xmx56m (failsafe live set
14.6 + 50 = 64.6 MiB > 56; reply 200, 52 428 800 bytes, growth +0.05 MiB); the bench default and the recorded run above stay at
64m and do not show that margin.

**BatchingWriter pair (P0-10 harness, comparison):** sync 9733 msg/s, p50 5.89, p99 13.17 ms; async 12 404 msg/s, p50 4.58,
p99 13.11 ms — in P0-10's range (p99 12–18 ms at c=64).

- **The durable ACK misses its target at every concurrency.** Even unloaded (c=1) the p99 is 8.8 ms: two fsync'd commits per
  message (the ingress row with its body and the work item) on default Postgres. P0-10 measured the batcher alone at p99 8 ms
  at c=8; the bodies insert adds the rest. The document's own fallback for a sub-5 ms ACK is the non-durable reply mode (§4).
  ISSUE-2 puts the choice to the owner.
- **Sync overhead is CPU contention above c=1.** At c=1 the platform adds 0.74–0.92 ms; at c=64 the client, node, partner and
  Postgres share 4 vCPU and raw itself is 8 ms. `keep` costs ~0.2 ms unloaded and ~2.4 ms at c=8 (trail persists and rows).
- **c=64 sync keep fails** (F-13, FIX-66): settle targets 7915 / 7178 / 6942, so ≥ 13 085 of the 20 000-request window per run were
  not answered 200 (503, timeout or error — the harness does not split them, FIX-67). A diagnostic run recorded 5 720 messages,
  3 800 snapshot write failures and 3 800 more bodies than rows: rows whose bodies persisted were dropped with no log line. Not a GATE.md number, but monitoring is the product: FIX-66 precedes
  P1-GATE. The harness waited 10 min instead of failing fast (FIX-67).
- **Bodies growth** at sustained load: 1.5–3.5 GB/h for small messages, up to 144 GB/h for 100 KB XSLT with keep — retention
  (P2-07) is what bounds it.
- **c=64 sync rerun after FIX-66/FIX-67** (2026-10-28, f7707a2 + the FIX-67 harness, same machine and arguments, 3 runs each;
  JSON target/FIX-67/, exits target/FIX-67-exits.log). The harness now splits 503 refusals from errors and fails the settle
  the moment `snapshotWriteFailures` rises. Every run settled with the counter flat and no "was not recorded" WARNING, so
  every answered message has its rows: **F-13 closed**. The runs exit 3 because requests were refused (≈ 70 % with keep, 26 % metadata-only) — the closed-loop
  client re-sends at once after a 503, so the refusals measure the overload signal working (F-10), not a fault:

  | case | refused / 20 000 | errors | warm-up refused | p50 ms | p99 ms | answered msg/s | overhead p50 ms |
  |---|---|---|---|---|---|---|---|
  | keep, maxInFlight 4096 (64c) | 14 242 [13 482–14 260] | 0 | 0 | 13.97 [13.01–16.69] | 70.1 [60.5–72.0] | 982 [981–1074] | 6.82 [6.02–8.97] |
  | keep, maxInFlight 128 (2c) | 14 085 [13 757–14 377] | 0 | 402 [188–415] | 16.08 [14.75–17.26] | 70.7 [63.7–85.8] | 909 [888–968] | 7.96 [7.44–8.84] |
  | metadata-only, maxInFlight 128 | 5 249 [4 596–6 440] | 0 | 359 [253–424] | 18.56 [18.33–19.18] | 57.1 [50.9–61.5] | 2301 [2013–2474] | 10.68 [9.81–11.83] |

  With `keep`, sync at c=64 on 4 vCPU is bounded by the trail's persists and row writes (~1000 answered msg/s), and the permit
  limit (64c or 2c) hardly changes it. The p50, p99 and overhead columns count every request, the fast 503s included
  (NodeBenchMain:590), so they are not the latency of admitted requests and are not comparable with the clean runs above.

---

### Gate commit 350f71d — CI evidence (P1-GATE, 2026-10-28)

Gate commit: `350f71d` (FIX-70, the last commit before the gate review). Numbers measured by CI on it:
push run 40661411394 (success) and dispatched run 40661445376 (jobs: build 122725196614, mutation
122727572021, bench 122727572184, dco 122725195857, all success). PIT figures from the mutation job
log (target/P1-GATE-pit-job.txt); coverage from `ci/coverage-baseline.json` at 350f71d, which the
build job's "baseline describes this commit" step checked (±2 pp).

| module | line % | branch % | floor | PIT killed / generated | PIT floor |
|---|---|---|---|---|---|
| flottila-api | 99.0 | 100.0 | 90 | 125 / 125 (100 %) | 80 |
| flottila-core | 99.8 | 99.4 | 90 | 760 / 767 (99 %) | 80 |
| flottila-runtime | 99.6 | 99.7 | 75 (ITs counted) | — | — |
| flottila-components/http | 99.3 | 89.4 | 75 | — | — |
| flottila-components/mock | 100.0 | 98.6 | 75 | — | — |
| flottila-steps/validate | 100.0 | 100.0 | 75 | — | — |
| flottila-steps/xslt | 100.0 | 100.0 | 75 | — | — |
| flottila-testkit | 98.4 | 98.0 | 75 | 403 / 491 (82 %, informational) | — |
| flottila-schemas | 98.8 | 97.8 | 75 | — | — |
| flottila-bench | 96.7 | 95.3 | 75 | — | — |

Gate verdict (gate-reviewer): NOT_MET only on the §13 durable ACK (table above, ISSUE-2); every other
Phase 1 condition met. The ledger, durable-ACK and sync c=1/c=8 rows were measured on e129c77, before
FIX-66 touched Trail/BatchingWriter; only sync c=64 was re-run after it (f7707a2).

Owner's answer to ISSUE-2 (2026-10-28, option 1+2): the durable ACK is recorded as measured with the machine named,
< 5 ms p99 is the Phase 2 tuning target (P2-08); F-14. Gate re-review on that record: **MET** (P1-GATE done).

## P1-02 — the message path: admit → context → scope, 10 000 messages at once — cloud VM, 4 vCPU

Date: 2026-10-18. Commit: the P1-02 commit (hash in PROGRESS.md; `--commit eabaf5b` in the JSON names the base).
Machine as in the Phase 0 baseline. Harness: `flottila-bench` `ScopeBenchMain` (the spike-2 main, now also
running `ScopeBench.admitted`): 10 000 virtual threads start at once, each `Admitted.run(admission, context,
4 KiB, …)` against one flow budget of 256 requests / 64 MiB, body = fork 4 trivial children, join, read the
results; latency is the whole run from before `tryAcquire` to the permit's release; a refusal is the
non-blocking admission saying no (the 503 path) and is counted, never retried. 1 000-message warm-up,
`VertxTimer` deadlines of 30 s (never fired). Two runs back to back; raw JSON in the scratchpad.

| run | msg/s (completed) | completed / refused | p50 | p95 | p99 | max | max in flight observed |
|---|---|---|---|---|---|---|---|
| 1 | 45423 | 8247 / 1753 | 0.91 ms | 6.02 ms | 8.30 ms | 10.1 ms | 256 / 1024 KiB |
| 2 | 47462 | 9607 / 393 | 1.13 ms | 5.61 ms | 7.15 ms | 15.1 ms | 256 / 1024 KiB |

- **Spike-2 numbers hold on the real path (an order-of-magnitude comparison, not a controlled one).** The
  admitted path with 4 children per message runs at 45–47k messages/s, in the range of the ~49k scopes/s the
  bare `RequestScope` gave in P0-11 at 64 workers — 256 permits here vs 64 workers there, and the elapsed
  time includes the refused threads; the inference is that admission, the `ScopedValue` binding and the
  context rebinding in every child add nothing visible at this scale.
- **The budget held under a 10 000-message burst**: 256 / 1 MiB observed as the maxima, exactly the limits.
- **A burst against a non-blocking admission means refusals**: 4–18 % of the 10 000 were told "no" at
  once — correct for HTTP (503 + Retry-After, P1-05), and the reason pollers (SFTP, Kafka) will use the
  blocking `acquire` instead (ARCHITECTURE §4: "SFTP poller pauses, Kafka consumer stops polling"). The
  refused share varies between runs with the scheduler (how many of the 10 000 are runnable while 256 hold
  permits); it is a property of the burst, not of the path.
- Per-message latency (p50 ≈ 1 ms, p99 7–8 ms) is CPU queueing of 10 000 runnable virtual threads on 4
  carriers, as in P0-11's 64-worker row (p50 0.93 ms, p99 6–7 ms); the path adds no tail of its own.

---
## P1-01 — BlobStore tiers: 50 MB pass-through — cloud VM, 4 vCPU

Date: 2026-10-18. Commit: the P1-01 commit (hash in PROGRESS.md; `--commit 0c96758` in the JSON names the base).
Machine as in the Phase 0 baseline (4 vCPU, 15 GB, Java 25.0.4.1, Linux 6.18; spool on the VM's disk).
Harness: `flottila-bench` `BlobBenchMain --mb 50 --rounds 5 --chunk 65536` — a 50 MiB `GeneratedReadStream`
written through `TieredBlobStore` (memory tier: everything in memory under the budget; spool tier: memory
tier 0, segmented AES-256-GCM file, 1 MiB segments) and read back through `open()` with the hash checked
every round; MB/s is the median of 5 rounds (the first spool round carries JIT and cipher warm-up and is
visible in the per-round list). Two runs back to back; raw JSON in the coordinator's scratchpad. Measured
with the segmented cipher before the per-file key derivation was added (two HMAC-SHA256 calls and one
extra read per file since — not re-measured).

| tier | write MB/s (run 1 / run 2) | read MB/s (run 1 / run 2) | write ms per round (run 1) | read ms per round (run 1) |
|---|---|---|---|---|
| memory | 206 / 229 | 764 / 848 | [281.2, 242.8, 248.1, 187.5, 226.6] | [86.0, 70.1, 65.5, 56.6, 62.7] |
| spool (segmented AES-GCM) | 367 / 462 | 305 / 320 | [1040.4, 142.1, 122.0, 136.2, 109.5] | [1019.8, 158.4, 191.2, 164.2, 151.1] |

- **A 50 MiB body passes through either tier without the body in memory at once — proven by heap size,
  not by a GC heuristic**: `SpoolHeapTest` runs the spool round trip in a JVM with `-Xmx48m`, `S3HeapIT`
  the multipart round trip with `-Xmx96m` (runtime pom, executions `heap-bounded` / `heap-bounded-it`);
  a store that holds the body dies with OutOfMemoryError there. Both pass.
- **Spool reads are a stream only because the file is segmented.** The JDK's `CipherInputStream` over
  AES-GCM releases no plaintext before the final tag (measured: the first 64 KiB read of a 64 MiB file
  arrived after 330 MiB of heap growth). Segments of 1 MiB with one tag each give one segment of memory,
  authentication before delivery, and detection of truncation and reordering (`SpoolCipherTest`). The
  per-segment cost shows in the read number (305–320 MB/s vs 387–392 MB/s with the unsegmented cipher
  measured earlier the same day).
- **JIT shape matters more than the cipher (the explanation is inferred from throughput, not from
  `-XX:+PrintCompilation`).** Feeding a segment to the cipher as one `doFinal(1 MiB)` ran at 55 MB/s in
  every round (both thread kinds); the same bytes through 64 KiB `update()` calls run at 1.5–2.3 GB/s once
  warm — consistent with the one-shot path never reaching the compiled, intrinsified GCM code. The spool slices every segment into 64 KiB updates (`SpoolCipher.SLICE`).
- **The hash, not the tier, looks like the write bottleneck (inferred, not isolated).** The memory tier
  writes at ~210–230 MB/s although it only appends to a buffer: the source thread hashes every chunk
  (`Hasher.sha256()`, SHA-256 truncated to 64 bits, JDK) and appends in the same thread; the spool is faster
  to write because hashing runs on the source thread while the cipher and the file write run on the
  sink's virtual thread — two cores. ARCHITECTURE §4 names xxh3; the Hasher SPI exists for that swap (a
  JDK xxh3 is not available; a dependency would be needed — not decided here, D-041). The inference is from
  the thread split alone; the generator's byte loop and the Buffer copies share the source thread, no
  hash-only run was made.
- Reads: memory 760–850 MB/s (64 KiB slices of the buffer), spool 305–320 MB/s (segment decrypt + file
  read on a virtual-thread pump, 64 KiB chunks).
- S3 (LocalStack in Docker on the VM) is exercised by `S3TierIT` / `S3HeapIT` for correctness (contract,
  12 MiB and 50 MiB multipart, abort); no S3 throughput is recorded — a container is not a native store,
  and the number would be LocalStack's, not S3's.

---
## Phase 0 gate — commit 7f3e4e3 (2026-10-18)

Gate commit: `7f3e4e3` (P0-12, the last Phase 0 code commit); numbers measured by CI on it, dispatched run
39095635572 (jobs: build 117581371310, mutation 117581612828, bench 117581612769, all success) and the
push run 39095623949 (build, dco). Conditions (WORKFLOW §5, BACKLOG P0-GATE): every Phase 0 row `done`
with `review: PASS` (P0-01 … P0-12, FIX-1/3/4, B-1 — PROGRESS.md), coverage floors met, PIT ≥ 80 % on
api and core, bench baseline recorded, schemas merged.

| module | line % | branch % | floor | PIT killed / generated | PIT floor |
|---|---|---|---|---|---|
| flottila-api | 98.5 | 100.0 | 90 | 85 / 85 (100 %) | 80 |
| flottila-core | 99.2 | 100.0 | 90 | 171 / 172 (99 %) | 80 |
| flottila-runtime | 100.0 | 100.0 | 75 (ITs counted) | — | — |
| flottila-testkit | 97.4 | 90.2 | 75 | 124 / 142 (87 %, informational) | — |
| flottila-schemas | 98.3 | 94.4 | 75 | — | — |
| flottila-bench | 95.6 | 91.7 | 75 | — | — |

(The VM's last measurement of testkit was 91.3 % branch — the sampler nondeterminism FIX-2 is about,
inside the 2 pp band; every other number is identical on both machines. ci/coverage-baseline.json keeps
high-water marks, so its bench line reads 96.5 where the table says 95.6.)

Bench on the gate commit, github-hosted runner (same job): sync 17 295 msg/s, p50 3.03 ms, p99 9.53 ms;
async 18 348 msg/s, p50 2.94 ms, p99 9.02 ms; `bench: no regression` against the runner markers (B-1,
D-039). The VM baselines (P0-10) and spike-2 numbers (P0-11) are the sections below.

Spike answers carried into Phase 1: (1) durable ACK on native Postgres is p50 ≈ 4–6 ms, p99 8–18 ms at
c=64 — not < 5 ms p99; sub-5 ms needs the non-durable reply mode (P0-10). (2) `RequestScope` costs
≈ 55 µs per message with 4 children and `Admission` never exceeds its budget under 10 000 virtual
threads (P0-11). Schemas: four v1 drafts published in `flottila-schemas`, demo package validated (P0-12).

Open follow-ups carried into Phase 1 (BACKLOG Fixes section, not gate conditions): FIX-2 (deterministic
detector coverage) and Q-1 (WorkQueue `locked_by` guard for stale completes).

**Gate: MET.** Phase 1 rows become `ready` (P1-01, P1-02 first).

---
## P0-11 — RequestScope + admission under 10k virtual threads (spike 2) — cloud VM, 4 vCPU

Date: 2026-10-18. Commit: the P0-11 commit (hash in PROGRESS.md; `--commit 9c18826` in the JSON names
the base). Machine as in the Phase 0 baseline (4 vCPU, Java 25.0.4.1, Linux 6.18). Harness:
`flottila-bench` `ScopeBenchMain` (`java -cp flottila-bench/target/flottila-bench-*.jar:flottila-bench/target/lib/* io.flottila.bench.ScopeBenchMain …`),
1 000 warm-up scopes / acquires per configuration, `VertxTimer` for the deadlines (30 s, never fired).
Raw JSON per run in the coordinator's scratchpad (not retained in the repo; the table is complete).
Command sequence (all with `BENCH_MACHINE="cloud VM, 4 vCPU"`, `--commit 9c18826`, back to back on a quiet VM):
`--scopes 10000 --children 4 --threads 10000 --requests 256 --bytes 67108864 --request-bytes 4096 --hold-ms 1` (twice: "all at once");
`… --scope-concurrency 1 … --requests 10000 --hold-ms 0` ("one after another" + "uncontended");
`… --scope-concurrency 64 … --requests 64 --hold-ms 1` (twice: "64 workers" + "64 slots").

### RequestScope: open → fork 4 trivial children → join → read 4 results → close, per scope

| run | workers | scopes/s | p50 | p95 | p99 | max | mean |
|---|---|---|---|---|---|---|---|
| 10 000 scopes, one after another | 1 | 15038 | 54 µs | 124 µs | 250 µs | 4.0 ms | 66 µs |
| 10 000 scopes, 64 workers | 64 | 48292 | 924 µs | 3.4 ms | 7.1 ms | 16.6 ms | 1.3 ms |
| 10 000 scopes, 64 workers (repeat) | 64 | 49940 | 946 µs | 3.2 ms | 5.6 ms | 11.6 ms | 1.3 ms |
| 10 000 scopes all at once | 10000 | 49413 | 74.5 ms | 131.7 ms | 154.0 ms | 185.3 ms | 75.5 ms |
| 10 000 scopes all at once (repeat) | 10000 | 49428 | 41.3 ms | 68.3 ms | 86.3 ms | 108.7 ms | 39.8 ms |

- **Cost of the scope itself: ~55 µs p50 per message** for open + 4 forks (4 virtual threads
  started) + join + close on one thread (15 000 scopes/s on a single worker = 60 000 child threads/s).
  That is the fork/join overhead the backlog row asks for; a message's own work dwarfs it.
- With 64 workers the 4 vCPU saturate at ~49 000 scopes/s (≈ 200 000 child threads/s); per-scope
  wall time becomes CPU queueing (p50 0.9 ms, p99 6–7 ms), not scope cost.
- 10 000 scopes started at once is the pathological case the row names: the same ~49 000 scopes/s
  throughput, but a per-scope wall time of 40–75 ms p50 and up to 185 ms — that is 50 000 runnable
  virtual threads queueing on 4 carriers. It is exactly what admission exists to prevent (below),
  not a property of the scope.
- 0 failures in every run; every scope dropped its deadline timer (the tests assert `pending() == 0`).

### Admission: 10 000 virtual threads acquire 4 KiB each from one flow's budget, hold, release

| run | slots | hold | acquires/s | acquire p50 | p95 | p99 | max | wall | max in flight observed |
|---|---|---|---|---|---|---|---|---|---|
| uncontended (10 000 slots) | 10000 | 0 ms | 176978 | 0.6 µs | 6.3 ms | 8.6 ms | 9.0 ms | 57 ms | 777 / 3108 KiB |
| 256 slots | 256 | 1 ms | 69447 | 79.270 ms | 112.5 ms | 115.0 ms | 115.5 ms | 144 ms | 256 / 1024 KiB |
| 256 slots (repeat) | 256 | 1 ms | 89571 | 48.807 ms | 73.7 ms | 80.2 ms | 81.5 ms | 112 ms | 256 / 1024 KiB |
| 64 slots | 64 | 1 ms | 42104 | 118.468 ms | 194.6 ms | 200.9 ms | 202.0 ms | 238 ms | 64 / 256 KiB |
| 64 slots (repeat) | 64 | 1 ms | 46907 | 94.925 ms | 163.1 ms | 168.5 ms | 169.6 ms | 213 ms | 64 / 256 KiB |

- **The budget was never exceeded**: 256 / 1 MiB and 64 / 256 KiB observed as the maxima, exactly
  the limits (the unit test does the same with 10k threads and a 64 / 64 KiB budget).
- Uncontended acquire + release costs ~1 µs p50 (the p95/p99 there are 10 000 threads starting at
  once, not the lock: max in flight 777 shows they really ran concurrently).
- Contended, the acquire latency is queue wait by construction (FIFO: the median caller waits for half
  the run). The mechanism's own cost shows in the wall time — derived, not measured: 10 000 holds of
  1 ms through 256 slots need ≥ 39 rounds of hold; the hold is `Thread.sleep(1)`, assumed ≈ 1.1 ms,
  so ≈ 43 ms of pure hold; measured 112–144 ms, i.e. 1.8–2.6 ms of wall time per round beyond the
  hold with 10 000 runnable virtual threads on 4 carriers (release → signal → unpark → acquire returns
  for 256 waiters, plus the scheduler). With 64 slots: 157 rounds in 213–238 ms = 1.4–1.5 ms per round,
  same picture. A per-hand-over CPU figure would need a profiler; none is claimed.
- Consequence for the design (ARCHITECTURE §4): per-flow admission costs nothing measurable when the
  flow is below its budget and keeps memory bounded when it is not; the latency a rejected or queued
  request sees is the budget's choice, not the implementation's. The non-blocking `tryAcquire` path
  (HTTP 503 + Retry-After) is a lock acquire + two comparisons.

### Spike-2 answer

`RequestScope` (fork / join / cancel on plain virtual threads, deadline through the injected Timer)
costs ~55 µs per message with 4 children and holds up at 10 000 concurrent scopes; `Admission`
(requests **and** bytes, FIFO, interrupt-safe) never exceeds its budget under 10 000 contending
virtual threads and costs ~1 µs uncontended. Both stay as designed (D-038); `StructuredTaskScope`
replaces the scope when it leaves preview, with the same tests.

---
## Phase 0 baseline — cloud VM, 4 vCPU

Date: 2026-10-18. Commit: the tree of 663d45d plus the P0-10 change (the P0-10 commit hash is in
PROGRESS.md; `bench/out/*.json` carries `commit`). Machine: Linux 6.18.44-fc-v139, amd64, 4 vCPU, 15 GB,
Java 25.0.4.1, PostgreSQL 16.15 (Ubuntu 16.15-0ubuntu0.24.04.1) running **natively** on the VM (`pg_ctlcluster 16 main`, default
configuration, data dir on the VM's disk), database `flottila_bench` migrated to V1 by Flyway.
Harness: `bench/run.sh` → `flottila-bench` (`BenchMain`): `BatchingWriter.save` →
`PgBatchSink` (one batch = one transaction: `payloads` by hash with ON CONFLICT DO NOTHING, then
`messages` by (id, step), both fixed-shape `unnest` inserts, prepared-statement cache on), batch
100 / 10 ms / commitConcurrency 4 / maxBacklog 6400, 20 000 messages of 158 bytes after a 1 000
message warm-up, tables truncated before the measured run, pool size 6. Latency = `save()` call to
its future completing (the durable ACK: the batch's commit returned). "sync" is
`synchronous_commit=on` (the default), "async" is `off` per connection; both observed on the
server with `show synchronous_commit` and written into the JSON.

This is the prototype's "batched persistence" spike rerun on native Linux (ARCHITECTURE §13
Phase 0, spike 1); the runtime around it (HTTP, pipeline, XSLT) does not exist yet, so the
numbers measure the store path alone and are not comparable with the end-to-end request numbers
of the STEP 1.5 / STEP 2 sections below.

### Baseline (concurrency 64, three runs in a row; the markers below carry the median run)

| run | config | msg/s | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| 1 | sync | 9969 | 5.86 ms | 10.80 ms | 18.10 ms | 37.5 ms |
| 1 | async | 14322 | 3.90 ms | 8.42 ms | 12.33 ms | 17.2 ms |

(Run 1's raw JSON was not retained — overwritten in `bench/out/` by run 2; the row is the harness's printed summary. Runs 2 and 3 and every supplementary run are backed by their JSON.)
| 2 | sync | 11865 | 4.63 ms | 9.96 ms | 16.61 ms | 28.9 ms |
| 2 | async | 14824 | 3.70 ms | 8.50 ms | 12.49 ms | 18.7 ms |
| 3 | sync | 12326 | 4.70 ms | 9.26 ms | 12.05 ms | 20.2 ms |
| 3 | async | 14996 | 3.62 ms | 7.91 ms | 12.81 ms | 18.3 ms |

Run 2 is the median on all four baseline metrics and is the recorded baseline:

These two markers measure the pre-V11 batch shape (payloads + messages, two statements); FIX-114 re-records them after P2-07c (D-097).

<!-- baseline:batched-persistence-sync {"machine": "cloud VM, 4 vCPU", "throughputPerSecond": 11865, "p99Ms": 16.61} -->
<!-- baseline:batched-persistence-async {"machine": "cloud VM, 4 vCPU", "throughputPerSecond": 14824, "p99Ms": 12.49} -->

Run-to-run spread over the three runs: throughput ±10 %, p99 12.0–18.1 ms sync (±25 %) and
12.3–12.8 ms async. The regression gate (`bench/check_regression.py`) therefore fails at > 20 %
less throughput but only at > 50 % higher p99 (D-037). A run is compared only with the baseline
of its own machine label; the GitHub-hosted runner gets its own baseline from its first artifact
(BENCH_MACHINE in ci.yml; follow-up row B-1).

### Phase 0 baseline — github-hosted runner (B-1)

Date: 2026-10-18. Commit b4523bb, CI run 39092152535 (workflow_dispatch), job "bench (native
Postgres on the runner)". Machine: GitHub-hosted `ubuntu-latest` (4 vCPU, shared), PostgreSQL 16.15
from the runner image started natively (`systemctl start postgresql`, default configuration),
Temurin 25.0.4 — both versions as printed in the job log (Flyway's "PostgreSQL 16.15", JAVA_HOME `jdk/25.0.4-1`). Same harness and configuration as the VM baseline above (`bench/run.sh`, batch
100 / 10 ms / 4, c=64, 20 000 messages, 1 000 warm-up). One run — the first artifact, as row B-1
asked; the numbers are read from the job log (`bench-results` artifact 12122908999 holds the JSON,
but its blob storage is not reachable from the coordinator's VM).

| run | config | msg/s | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| 1 | sync | 18212 | 3.03 ms | 6.66 ms | 9.88 ms | 12.8 ms |
| 1 | async | 19032 | 3.00 ms | 6.33 ms | 7.91 ms | 9.7 ms |
| 2 | sync | 20243 | 2.20 ms | 5.94 ms | 19.20 ms | 98.3 ms |
| 2 | async | 22842 | 2.56 ms | 5.00 ms | 6.03 ms | 12.2 ms |
| 3 | sync | 15491 | 3.01 ms | 7.70 ms | 22.28 ms | 102.3 ms |
| 3 | async | 20762 | 2.48 ms | 6.29 ms | 8.92 ms | 12.0 ms |
| 4 | sync | 17295 | 3.03 ms | 7.15 ms | 9.53 ms | 14.9 ms |
| 4 | async | 18348 | 2.94 ms | 7.05 ms | 9.02 ms | 10.8 ms |

Run 2 (CI run 39092705480, the first with the run-1 markers armed) was 11 % faster and went red
on p99: one 98 ms batch (a shared-runner stall) put the sync p99 94 % above run 1. Latency on a
shared runner is not a gate (FIX-4, D-039): the runner's markers carry throughput only, so the job
fails on throughput > 20 % below run 1 and nothing else; p99 stays gated where the marker carries
it, i.e. the coordinator's VM runs above. The throughput baseline keeps run 1, the lower and so the
more lenient of the two (floor 14 570 msg/s). Run 3 (CI run 39093734224, first with the throughput-only
markers) had another ~100 ms stall and 15 % less sync throughput than run 1 — passed, as intended;
the runner's spread (15.5–20.2k msg/s sync over four runs; run 4 is the gate run 39095635572) is the reason the band is as wide as it is. D-037's other remedy, a 3-run median, was not chosen:
a median baseline does not absorb a per-run stall, it only moves the number the stall is compared with.

These two markers measure the pre-V11 batch shape (two statements); FIX-114 re-records them after P2-07c (D-097).

<!-- baseline:batched-persistence-sync {"machine": "github-hosted runner", "throughputPerSecond": 18212} -->
<!-- baseline:batched-persistence-async {"machine": "github-hosted runner", "throughputPerSecond": 19032} -->

The runner is faster than the cloud VM on this path (sync +53 %, async +28 %; p50 3.0 vs 4.6 ms —
presumably disk / fsync, not measured),
which is exactly why a run is only ever compared with the baseline of its own machine (D-037). A
single-run baseline on a shared runner is thin; the very next run showed it (run 2 above, FIX-4).

### Supplementary (same build, same day; not baselines)

| run | config | msg/s | p50 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| c=8, 5 000 msgs | sync | 2293 | 3.17 ms | 5.95 ms | 7.96 ms | 11.5 ms |
| c=8, 5 000 msgs | async | 3901 | 1.79 ms | 4.26 ms | 6.37 ms | 14.5 ms |
| c=64, window 2 ms | sync | 12007 | 4.91 ms | 9.28 ms | 12.85 ms | 35.1 ms |
| c=64, window 2 ms | async | 15221 | 3.59 ms | 8.11 ms | 11.17 ms | 15.1 ms |
| c=256 | sync | 22251 | 10.01 ms | 19.74 ms | 38.57 ms | 43.8 ms |
| c=256 | async | 24208 | 9.50 ms | 18.70 ms | 29.55 ms | 33.8 ms |

### Reading the numbers — the "< 5 ms p99 durable ACK" question (spike 1)

- **Answer: no, not at c=64 on this VM.** The durable-ACK p99 with `synchronous_commit=on` is
  12–18 ms at c=64 (p50 4.6–5.9 ms) and 8.0 ms at c=8 (p50 3.2 ms). `synchronous_commit=off`
  brings p99 to 12.5 ms at c=64 and 6.4 ms at c=8 — a ~35 % win in throughput at c=64 but no
  order of magnitude, as the prototype's native WSL2 run already hinted ((e)−(c) = 14 % there).
- **The 10 ms window is not what costs the latency.** A 2 ms window gives the same distribution
  (p50 4.91 vs 4.63 ms, p99 12.85 vs 16.61 ms, inside the run-to-run spread): at c=64 a batch
  closes as soon as the previous commit of its slot returns, and each commit of ~60 rows takes
  ~4–5 ms on 4 vCPU (two unnest inserts, one of them ON CONFLICT on the hash index, fsync of the
  WAL). Commit time, not the window, bounds the ACK latency.
- **Throughput scales with offered load, latency pays for it.** c=256 fills batches by size
  (100 rows): 22 251 msg/s sync / 24 208 async, with p50 ≈ 10 ms and p99 30–39 ms — queueing in
  the backlog (maxBacklog 6400 was never hit; 0 `OverloadedException`). 20 000 msg/s is well above
  anything Phase 1 needs (ARCHITECTURE §14 targets), so the batcher settings 100 / 10 ms / 4 stay
  the defaults; the admission semaphore (P0-11) is what keeps p99 bounded under load, not a smaller
  batch.
- Consequence for ARCHITECTURE §13: the "< 5 ms p99" figure is not met by durable commit on this
  class of machine; a durable ACK is p50 ≈ 4–6 ms, p99 8–18 ms here. Flows that need a sub-5 ms ACK use the
  non-durable reply mode (ACK before commit; ARCHITECTURE §4 delivery modes), which the HTTP
  component implements in Phase 1. Recorded as a measured fact, not as a deviation: the document
  asked the question, it did not promise the number.

Row-count check: every run ended with exactly `messages` = saved rows (`rowsInMessages` in the
JSON; the harness exits 2 otherwise) and 0 failed saves (exit 3 otherwise, first cause printed).

---
# Bench results — writer v2 + delivery modes (STEP 1.5)

Date: 2026-09-13. Same machine/client as the STEP 2 section below. Shape under test:
delivery-mode split (request/reply `/in` never awaits the store; `/in-async` = durable ACK),
content-addressed payloads, writer v2 (adaptive flush, commitConcurrency 4, fixed-shape unnest
inserts + prepared-statement cache). 20 000 messages @ c=64, 1 000 warmup, tables truncated
between runs.

**Measurement correction**: earlier single-request numbers used one `curl.exe` process per
request — on Windows that costs ~10–15 ms of process spawn + fresh connection per request.
Keep-alive measurements (`bench.py --c 1`) below are the real numbers; the old single-request
table is kept for history but is tool-bound, not server-bound.

## Throughput, Docker Desktop Postgres (same DB as STEP 2 section)

| run | config | req/s | p50 | p95 | p99 | vs old writer |
|---|---|---|---|---|---|---|
| (a) | persistence none | 2164 | 21.9 ms | 69.1 ms | 157 ms | ≈ (2649; ±15 % run variance) |
| (b) | batch 1 (per-message, ×4 concurrent) | 329 | 185.7 ms | 321 ms | 416 ms | 136 → **2.4×** |
| (c) | batch 100 / 10 ms | **1737** | 27.6 ms | 92 ms | 151 ms | 396 → **4.4×** |
| (e) | (c) + `synchronous_commit=off` | 3139 | 16.9 ms | 39.5 ms | 56.1 ms | 482 → 6.5× |

wal_sync for the measured window: (b) 8 198 (PG group-commit already collapses 120 000
single-row commits), (c) 1 020, (e) 72. Writer v2 removed the serialized-commit ceiling:
(e) now *beats* persistence-none run (a) — at this load, persistence costs only the fsync,
and (c) sits at 80 % of the no-persistence throughput.

## Throughput, native Postgres 16 in WSL2 (ext4, data dir on /, not /mnt/c)

| run | config | req/s | p50 | p95 | p99 |
|---|---|---|---|---|---|
| (b) | batch 1 (×4 concurrent) | 488 | 120.5 ms | 208.9 ms | 274.3 ms |
| (c) | batch 100 / 10 ms | 1278 | 45.6 ms | 100.2 ms | 150.7 ms |
| (e) | (c) + `synchronous_commit=off` | 1452 | 41.9 ms | 91.6 ms | 115.2 ms |

(run (a) touches no store — it is the same as the Docker table.) Native beats Docker on
per-message inserts (488 vs 329: real, faster fsync) but trails on batched throughput
(1278 vs 1737): the runtime runs on Windows, so every commit crosses the Windows→WSL2
localhost boundary, and Docker Desktop's port proxy happens to be cheaper per round trip.
Also note (e)−(c) is only 14 % native — ext4 fsync is genuinely cheap here — while the same
delta on Docker is 81 %, another hint that Docker Desktop's I/O virtualization, not the disk,
dominates its numbers.

## Single-request latency, keep-alive client (c=1, 300 requests, batch 100/10)

| path | Docker PG | native PG | target |
|---|---|---|---|
| `/in` (request/reply, persistence on, fire-and-forget) | p50 1.6 ms, p99 4.7 ms | **p50 0.9 ms**, p99 2.9 ms | p50 < 2 ms ✓ **met** |
| `/in-async` (durable ACK) | p50 12.3 ms, p99 23.2 ms | p50 7.4 ms, p99 22.4 ms | p99 < 5 ms ✗ not met here |
| `/in-async`, sync_commit=off | p50 11.0 ms, p99 18.3 ms | p50 5.9 ms, p99 18.1 ms | — |

- **Request/reply target met** on both setups: decoupling the reply from the store (delivery
  redesign) plus adaptive flush removed the whole persistence cost from the reply path.
- **Durable-ACK target not met on this topology — and the topology is the reason.** A raw
  single-row insert+commit measured *inside* WSL (pgbench, c=1) is **2.0 ms**; sync_commit=off
  only moves `/in-async` from 7.4 to 5.9 ms p50. So of the ~7.4 ms, ~2 ms is the actual commit
  and ~5 ms is the Windows-runtime→WSL2-Postgres boundary plus runtime scheduling hops.
  With runtime and Postgres co-located on Linux (the deployment model), p99 < 5 ms is
  plausible but remains **unverified** until measured there.
- The old 66→93 ms single-request numbers were curl-process-spawn artifacts on top of the old
  writer's batch window; both causes are gone.

Caveat as before: Windows 11 + Docker Desktop/WSL2; treat absolutes as machine-relative.

---

# Bench results — store-and-forward persistence (STEP 2)

Date: 2026-09-13
Machine: AMD Ryzen AI 7 350 (8C/16T), 31 GB RAM, Windows 11 Pro.
Postgres 16 in **Docker Desktop (WSL2 backend)** — see caveat below.
Runtime: JDK 21, Vert.x 4.5.10, Mutiny 2.6.2, flow `invoice` (validate → extractKey → route →
XSLT → HTTP echo on the same host), stage concurrency 16, 6 persisted steps per message.

Client: `bench/bench.py` (stdlib threads + keep-alive `http.client`; no hey/wrk on this box).
The client saturates around 8–10k req/s — none of the persisted runs get near that; run (a)
plausibly loses some headroom to it. 1000-request warmup before each measured run;
tables truncated and `pg_stat_wal` reset between runs.

## 20 000 messages, concurrency 64

| run | config | req/s | p50 | p95 | p99 | wal_sync | wal sync time |
|---|---|---|---|---|---|---|---|
| (a) | persistence none | **2649** | 19.1 ms | 51.0 ms | 88.9 ms | — | — |
| (b) | postgres, batch 1 (per-message insert) | **136** | 453.7 ms | 588.2 ms | 691.2 ms | 85 283 | 122.9 s (of 147.5 s wall) |
| (c) | postgres, batch 100 / 10 ms | **396** | 151.1 ms | 227.8 ms | 272.9 ms | 1 327 | 9.6 s (of 50.6 s wall) |
| (e) | (c) + `synchronous_commit=off` | **482** | 129.4 ms | 166.1 ms | 194.0 ms | 210 | 9.1 s* |

\* background walwriter still syncs; commits no longer wait for it.

Run (d) (= (c) without XSLT) was **skipped — XSLT does not dominate**: run (a) does 2649 req/s
with the identical XSLT step in the pipeline, and per-stage monitoring shows ~2 ms in `toPartner`.

Row-count check: every persisted run ended with exactly (20 000 + 1 000 warmup) × 6 = 126 000
rows in `messages`.

## Reading the numbers

- **Batching works on the fsync axis**: (b)→(c) cuts WAL syncs 64× (85 283 → 1 327 for 126 000
  row-writes) and gives 2.9× throughput. Per-message insert is fsync-bound exactly as designed —
  wal sync time ≈ 83 % of wall time in (b).
- **But (c) is not fsync-bound anymore**: sync time is 9.6 s of 50.6 s, and killing sync entirely
  (run (e)) only adds 22 %. The ceiling in (c) is the **serialized batch commit round-trip**:
  ~1 260 batches × ~35–40 ms each ≈ the whole wall clock. Message throughput ≈
  batchSize / commit_latency / 6 saves-per-message ≈ 400/s. The commit round-trip on this setup
  is dominated by Docker-Desktop I/O jitter and client-side statement handling, not the physical
  fsync (`pg_stat_wal` puts the average sync at 1.4 ms).
- Obvious levers, in order: commit batches **in parallel** (the writer currently concatenates;
  ordering per message id is the real requirement, not global ordering), enable
  `setCachePreparedStatements(true)` (each batch re-parses an 800-parameter INSERT today),
  fewer persisted steps per flow, larger batches.
- Expected on native Linux/NVMe: commit round-trip drops an order of magnitude; (b) stays
  fsync-bound, (c)'s ceiling moves accordingly. Numbers here are for machine-relative
  comparison only.

## Single-request ACK latency (low load, sequential, warmed, median of 15)

| config | median | min–max |
|---|---|---|
| persistence none | 14.6 ms | 10–22 ms |
| postgres per-message (1/0) | 66.5 ms | 34–129 ms |
| postgres batch 100/10 | 92.8 ms | 47–143 ms |

### Where the extra ~26 ms of (100/10) vs per-message goes

Timestamped writer trace (debug logs: ingress-emit → batch-flush → commit-done → ACK) for
single requests shows:

1. **emit → flush: 14–18 ms observed** (theoretical avg 5 ms for a 10 ms window). The flush
   timer fires on Mutiny's worker pool and the batch then hops to the PG event loop; on
   Windows each hop adds scheduling jitter on top of the window itself.
2. **flush → commit-done: 13–91 ms**, same cost class as the per-message path (it's the
   commit round-trip, average physical fsync only 1.4 ms — the spread is Docker Desktop).
3. **Trailing-batch serialization**: the previous request's step-2..6 saves form batches that
   commit serially *after* its ACK; when the next request arrives while one is still
   committing, its ingress batch queues behind it (visible in the trace). At single-request
   cadence this intermittently adds ~10–25 ms.

So the gap ≈ (window + scheduling hops ~13 ms) + (intermittent trailing-batch queueing
~10–25 ms); the commit itself costs the same in both configs. The planned **adaptive flush**
(commit immediately when the writer is idle) removes 1. and most of 3. at low load without
giving up batching under load.

## Backpressure / outage behaviour (Postgres paused with `docker pause`)

- Writer stream survives a paused Postgres (the earlier `BackPressureFailure` death is fixed);
  after `docker unpause` everything drains and new requests get 200. No hangs beyond the pause
  window, no lost stream.
- **Structural finding**: with ACK-coupled request/reply ingress, clients that aren't ACKed
  stop sending, and stage concurrency (16) caps in-flight messages — so the writer backlog
  during an outage is ≈ stage concurrency, and the 64-batch bound is never reached at sane
  settings. A paused DB manifests as *waiting clients* (max observed latency = pause length),
  which is backpressure working, not a bug.
- The 503 path itself was verified by raising stage concurrency (512) above writer capacity
  (batch 2 → 128 messages): 200 concurrent clients against a paused Postgres → 791 immediate
  503 + Retry-After, 209 accepted-and-durable requests completing after unpause, DLQ free of
  overload rejections, full recovery. The bound will matter for real once fire-and-forget
  consumers (pollers, queues) exist, where arrivals don't stop with the ACKs.
- Open question for later: during a *long* outage, ACK-waiting clients currently wait
  indefinitely (no server-side ingress-save timeout). Consider failing the awaited ingress
  save after N seconds with the overload signal so clients get 503 instead of a stalled
  connection.

## Docker Desktop / WSL2 caveat

Postgres runs in Docker Desktop on Windows (WSL2). Its virtualized I/O path makes commit
round-trips both slow (tens of ms) and noisy (13–91 ms for identical single-row transactions),
while reported per-sync WAL time stays ~1.4 ms. Absolute numbers in this file are only good
for comparing configurations on this machine; do not read them as Flottila's performance.

## P2-10 — deterministic simulation, per-push run (P2-10a landing)

Machine: cloud VM, 4 vCPU Intel Xeon @ 2.10 GHz, 15 GB RAM, Linux 6.18. Date: 2026-11-03. Commit: f0d3a03→1b32585 plus the
uncommitted P2-10a tree (review round 3). JDK: Java 25.0.5 LTS. Config: `SimConfig.V1`. Per push: the correct world on 32 seeds
(0x1..0x20) × 1 000 ticks; each variant runs those seeds until one fails.

What the 15 s VM budget (D-143 (c)) measures: the **sum of the flottila-sim surefire suite times** (the `time` attributes of
`TEST-*.xml`), i.e. the tests themselves. The `mvn` wall time is listed beside it; it also includes Maven start-up, the
up-to-date checks and the fork. flottila-sim has 61 cases. Three runs in a row:

| run | sum of suite times (surefire XML) — the budgeted time | `mvn -B -ntp -q -o -pl flottila-sim test` wall |
|---|---|---|
| 1 | 12.15 s | 20.0 s |
| 2 | 12.38 s | 18.3 s |
| 3 | 11.66 s | 17.5 s |
| **median** | **12.15 s** | 18.3 s |

The median is under 15 s, so ticks stay at 1 000. Log: `agent/work/P2-10a-r3-walltime.log`. At the first landing measurement
(57 cases) the median was 9.19 s (mvn wall 17.1 s, `agent/work/P2-10a-walltime.log`).

Compared counts per check over the 32 correct seeds (per seed, min / max; unchanged in round 3). The floors in SimSelfTest are
half the minimum:

| check | min | max | floor |
|---|---|---|---|
| PREDICTED | 1 184 | 1 273 | 592 |
| ADMISSION_BOUNDS | 319 | 568 | 159 |
| KEY_ORDER | 1 388 | 1 603 | 694 |
| ACKED_IS_FINAL | 626 | 718 | 313 |
| SNAPSHOT_PER_STEP | 1 111 | 1 189 | 555 |
| DRAINED | 1 248 | 1 362 | 624 |

Detecting seed per broken world (1 000 ticks; first failing per-push seed, `agent/work/P2-10a-r3-detect.log`):

| world | config | first failing seed | failed checks |
|---|---|---|---|
| ack-before-save | V1 | 0x1 | PREDICTED, ACKED_IS_FINAL |
| reordering-fast-path | V1 | 0x1 | KEY_ORDER |
| double-admission | V1 | 0x1 | ADMISSION_BOUNDS |
| renumbered-ingress | V1 | 0x1 | SNAPSHOT_PER_STEP |
| over-claim | V1 | 0x3 | ADMISSION_BOUNDS |
| key-blind-claim | V1+DELAY=0.0 | 0x1 | KEY_ORDER |

Golden trace digest of seed 0x1, V1, 1 000 ticks, correct world: `sha256-64:a2265034349a7816`.

## Receive path allocation — an adapter's endpoint against the legacy entry

`ReceiveAllocMain` (`java -cp bench/target/rail8-bench-*.jar:bench/target/lib/* dev.rail8.bench.ReceiveAllocMain`): heap bytes
the process allocates per received message, over every thread. The legacy path is what a plugin's HTTP consumer did once its
request was paused: the entry admitting every caller, a fresh id, the body written, the envelope, a virtual thread for the flow,
the answer on the caller's context. The native path is `arrive` then `deliver` on the endpoint the node hands an adapter. Both
write a 256 B body into the in-memory blob store, run a flow that acknowledges at once, and run 500 messages at a time on one
event-loop context; 50 000 warm-up messages each, then 9 rounds of 200 000, the two paths taking turns to go first. 4 cores,
Java 25.0.5.

| path | B/message, median of 9 rounds |
|---|---|
| legacy entry and consumer | 3 128 |
| adapter endpoint, first cut | 3 152 |
| adapter endpoint | 3 016 |

The first cut asked the flow's virtual thread for its Vert.x context to answer the caller, which builds that thread's locals for
every message, and built the flow thread's name per message. The endpoint now names the thread once and hands the answer to the
caller's context without asking.

The arrivals presented no credential, so the native path skipped the check of the presented kind against the input's
description. Each arrival now presents an API key, a kind the input declares: one run, 9 rounds of 200 000, while other builds
ran on the same 4 cores, gave a median of 3 104 B/message for the legacy entry and 3 024 B/message for the adapter endpoint.
The check adds no allocation beyond the noise between runs.

## Send path allocation — an adapter's send part against a legacy producer

`SendAllocMain` (`java -cp bench/target/rail8-bench-*.jar:bench/target/lib/* dev.rail8.bench.SendAllocMain`): heap bytes the
process allocates per send, over every thread, and the send step's time per send. The legacy path is a plugin's producer that
sets the message id header, the work the node now does for an adapter, and answers the envelope as sent. The native path is the
node's producer of a connection: the envelope with its message id header, the step's use built once per flow build, one
dispatch per send, the part answering `sent` at once, and the outcome checked against what the dispatch produced. Neither reads
the body or touches a socket. Each path is measured twice: the producer alone, 500 sends at a time on one event-loop context,
and the whole send step of a flow through a connection, on one virtual thread with the message's context bound. 50 000
warm-up sends each, then 9 rounds of 200 000, the two paths taking turns to go first. 4 cores, Java 25.0.5.

Medians of the 9 rounds, from eight runs of each build, main (e9a2583) and the native send path (this build) in turn; the
producer's figures are from the first three of them:

| | main | this build |
|---|---|---|
| producer alone, legacy | 448–472 B/send | 472 B/send |
| producer alone, native | 552–624 B/send | 544 B/send |
| send step, legacy | 2 112–2 272 B/send | 2 160–2 272 B/send |
| send step, native | 2 264–2 424 B/send | 2 128–2 152 B/send |
| send step, native against legacy in the same run | +128 to +152 B, +2 % to +28 % ns | −32 to −120 B, −3 % to −14 % ns (one run +6 %) |

With escape analysis off (`-XX:-DoEscapeAnalysis`), which counts every object the code makes: main 560 / 712 B/send for the
producer and 2 560 / 2 712 for the step, legacy / native; this build 560 / 632 and 2 560 / 2 520. The legacy step alone, with
no native producer in the process, takes 680–781 ns/send on main and 707–852 on this build, medians of 11 rounds in four
runs each: no change beyond the noise.

The native producer alone still costs 72 B more than a legacy producer that does nothing: the dispatch, one per send, and the
promise of the checked outcome. On a send through a connection the step no longer wraps a send part's producer to hold the
connection's attempt until the send settles, since the part's generation holds itself until each send it took settled; the
step as a whole costs less for a send part than for a legacy producer. The use, which the native path read from the step's
call in the same object as the dispatch, is now built once per flow build; `sent` with the out envelope's own headers, props
and keys answers that envelope instead of a copy.

