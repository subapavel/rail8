#!/usr/bin/env python3
"""The bench of the counts by status (GET /admin/message-status-counts) and of what V37 costs intake, on the quickstart's
Postgres: the image postgres:18.6 with its own settings, started with `docker run` on a volume of its own and removed with
it when the bench ends, failed or not (--keep leaves both). Needs Docker only: every psql and pgbench runs inside the
container. Stdlib only.

What it does, in this order (--only picks phases, in this order still):
  load       a database at V36 (main's schema) filled with 2.5 million messages, three rows each: a million in the hour from
             10:00 to 11:00 on 2026-11-23 and 1.5 million over the six days before; twenty flows; a key `order` each, and the
             key `tenant` = `big` on half the hour's messages; healthy sets: 2 500 messages whose last step failed, 2 500
             retried once after a failed step, 1 000 parked, the 750 newest of the hour in the work queue, 2 500 cancels of
             messages and 52 of no message. Then autovacuum is waited for (no vacuum is run by hand), V37 is applied and
             timed, and autovacuum is waited for again.
  counts     each case of the counts as the node runs it (one transaction: READ COMMITTED, statement_timeout 5 s,
             plan_cache_mode force_custom_plan; sessions with jit off as the node's): one warm run, then the median of
             three; the two cases that depend on parallel workers with and without them; the list's three pages; today's
             statement (main's GET /admin/message-counts) on the hour; each case's plan with its buffers.
  intake     healthy and storm intake against main, in paired rounds: two empty databases, one at V36 and one at V37,
             written by pgbench one round each in turn (which goes first alternates), each run after a checkpoint with
             no vacuum running. After each run the bench waits until that database has no autovacuum running or due; the
             time one ran then is added to that run's time, and its WAL to the run's, so that no database's vacuum falls
             into the other's run. The healthy databases are dropped before the storm's rounds. A transaction writes 100 messages as the recorder's batch does: three rows each into
             `messages` and a key each into `message_keys`; 1 % of the last steps fail; in the storm every row is attempt 2.
             One client, synchronous commits (the image's setting), each table's autovacuum on.
  beside     intake into a copy of the loaded database for --window seconds alone, while two counts of the hour run back to back,
             and while two of today's statement do, with the database's parallel setting; --beside-rounds rounds.
  unvacuumed 250 000 more arrivals with the table's autovacuum off: the counts that read them before any vacuum.
  sets       the four sets grown to about 1 and then 3 million entries, autovacuum waited for: the gate's counts again,
             each with the node's timeout and, where Postgres ended it, once more with none.
  retention  the retention job's batch statement run until it ends, deleting what was created before 2026-11-20; the size
             of `messages_attempts` before, after it, after 200 000 retried messages (600 000 rows, which make the table due
             for an autovacuum by V37's setting) and the autovacuum, and after 100 000 retried messages more.

Gates: each of the three bounded counts (the hour; one flow; a key one message carries) under 1 s at the median of three,
and healthy committed intake at V37 no more than 5 % below main's at the median of at least ten paired rounds. A gate that
fails makes the exit status 1; every other number is reported. --check runs load and the three bounded counts only: the
standing regression check.

Writes bench/out/counts.json (every number), bench/out/counts-plans.txt (every plan) and prints the tables.

Usage: python3 bench/counts_bench.py [--check] [--only load,counts,...] [--rounds 10] [--round-messages 200000]
                                     [--window 60] [--beside-rounds 3] [--keep] [--reuse]
"""
from __future__ import annotations

import argparse
import json
import platform
import re
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

IMAGE = "postgres:18.6"
CONTAINER = "rail8-bench-counts"
VOLUME = "rail8-bench-counts"
ROOT = Path(__file__).resolve().parent.parent
MIGRATIONS = ROOT / "deploy" / "postgres"
OUT = ROOT / "bench" / "out"

BOUND_S = 1.0           # each bounded count, the gate
LIST_BOUND_S = 0.1      # each of the list's pages
INTAKE_LIMIT = -0.05    # healthy intake at V37 against main's, the gate
STORM_LIMIT = 0.10      # a storm's cost against main's: above it the design returns to the owner-proxy
MIN_ROUNDS = 10
COUNT_LIMIT = 2_000_000
TIMEOUT_MS = 5000

DAY = "2026-11-23"
HOUR_FROM, HOUR_TO = f"{DAY} 10:00:00+00", f"{DAY} 11:00:00+00"
WEEK_FROM = "2026-11-17 10:00:00+00"
RETENTION_CUTOFF = "2026-11-20 10:00:00+00"

# --- arithmetic and parsing (unit-tested) ---------------------------------------------------------------------------


def median(values: list[float]) -> float:
    return statistics.median(values)


def over_bound(medians: dict[str, float | None], bound: float) -> list[str]:
    """The cases whose median is the bound or more, or which Postgres ended (None)."""
    return [name for name, s in medians.items() if s is None or s >= bound]


def changes(rounds: list[dict[str, float]], kind: str) -> list[float]:
    """Each round's change of V37 against main from messages a second: `rate` the change of intake, `cost` of the time a
    message takes."""
    if kind == "rate":
        return [r["v37"] / r["main"] - 1 for r in rounds]
    return [r["main"] / r["v37"] - 1 for r in rounds]


def charged(messages: int, rate: float, vacuum_seconds: float) -> float:
    """A side's messages a second with the time of the vacuums its run made due added to the run's own time."""
    return messages / (messages / rate + vacuum_seconds)


def intake_verdict(rounds: list[dict[str, float]]) -> str:
    if len(rounds) < MIN_ROUNDS:
        return "not judged"
    return "pass" if median(changes(rounds, "rate")) >= INTAKE_LIMIT else "fail"


def storm_verdict(rounds: list[dict[str, float]]) -> str:
    if len(rounds) < MIN_ROUNDS:
        return "not judged"
    return "above" if median(changes(rounds, "cost")) > STORM_LIMIT else "within"


def timings(psql_output: str) -> list[float]:
    """The seconds of each `Time: … ms` line psql's \\timing printed."""
    return [float(ms) / 1000 for ms in re.findall(r"^Time: ([0-9.]+) ms", psql_output, re.M)]


def pgbench_tps(output: str) -> float:
    return float(re.search(r"^tps = ([0-9.]+)", output, re.M).group(1))


def plan_summary(plan: str) -> dict[str, float | int]:
    """From a text plan of EXPLAIN (ANALYZE, BUFFERS): its execution time, the top node's buffers and temporary blocks,
    the heap fetches of every index-only scan summed, and the workers planned and launched."""
    first = re.search(r"Buffers: (.*)", plan)
    buffers = first.group(1) if first else ""

    def num(pattern: str, text: str) -> int:
        m = re.search(pattern, text)
        return int(m.group(1)) if m else 0

    return {"execution_ms": float(re.search(r"Execution Time: ([0-9.]+) ms", plan).group(1)),
            "shared_hit": num(r"shared hit=(\d+)", buffers), "shared_read": num(r"shared(?: hit=\d+)? read=(\d+)", buffers),
            "temp_read": num(r"temp read=(\d+)", buffers), "temp_written": num(r"temp(?: read=\d+)? written=(\d+)", buffers),
            "heap_fetches": sum(int(n) for n in re.findall(r"Heap Fetches: (\d+)", plan)),
            "workers_planned": sum(int(n) for n in re.findall(r"Workers Planned: (\d+)", plan)),
            "workers_launched": sum(int(n) for n in re.findall(r"Workers Launched: (\d+)", plan))}


# --- the statements, as PgMessageList builds them -------------------------------------------------------------------


def lit(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def condition(q: dict) -> str:
    """The list's condition W on the arrival rows m for q: its range, flow, key and step."""
    w = f"m.step = 0 and m.attempt = 1 and m.started_at >= {lit(q['from'])} and m.started_at < {lit(q['to'])}"
    if q.get("flow"):
        w += f" and m.flow = {lit(q['flow'])} and m.step_name = 'ingress'"
    if q.get("key"):
        name, value = q["key"]
        w += f" and exists (select 1 from message_keys k where k.name = {lit(name)} and k.value = {lit(value)} and k.message_id = m.id)"
    if q.get("step"):
        w += f" and exists (select 1 from messages s where s.id = m.id and s.step_name = {lit(q['step'])})"
    return w


STATUS = """case when exists (select 1 from dlq d where d.id = m.id) then 'failed'
     when exists (select 1 from work w where w.flow = m.flow and w.id = m.id) then 'running'
     when exists (select 1 from audit c where c.action = 'message.cancel' and c.subject = 'message/' || m.id) then 'cancelled'
     when exists (select 1 from messages f where f.id = m.id and f.outcome = 'failed'
                  and not exists (select 1 from messages g where g.id = m.id and g.attempt > f.attempt)) then 'failed'
     else 'completed' end"""

COUNT = """, e as (
  select id, bool_or(k = 1) parked, array_agg(flow) filter (where k = 2) flows, bool_or(k = 3) cancelled,
         max(attempt) filter (where failed) failed_attempt, max(attempt) last_attempt
  from (select id, 1 k, null::text flow, null::int attempt, null::boolean failed from dlq
        union all select id, 2, flow, null, null from work
        union all select substr(subject, 9), 3, null, null, null from audit
                  where action = 'message.cancel' and starts_with(subject, 'message/')
        union all select id, 4, null, attempt, outcome = 'failed' from messages
                  where outcome = 'failed' or attempt > 1) u
  group by id
)
select count(*) as read, min(started_at) as since,
       count(*) filter (where status = 'failed') as failed,
       count(*) filter (where status = 'running') as running,
       count(*) filter (where status = 'cancelled') as cancelled
from (select a.started_at,
             case when e.parked then 'failed'
                  when a.flow = any (e.flows) then 'running'
                  when e.cancelled then 'cancelled'
                  when e.failed_attempt = e.last_attempt then 'failed' end status
      from a left join e on e.id = a.id) x"""


def count_sql(q: dict) -> str:
    return (f"with a as (select m.id, m.flow, m.started_at from messages m where {condition(q)}"
            f" order by m.started_at desc, m.id desc limit {COUNT_LIMIT + 1}){COUNT}")


def list_sql(q: dict, limit: int = 50) -> str:
    return ("select a.id, a.flow, a.started_at, a.status, l.started_at as last_started_at, l.wall_ns as last_wall_ns, l.keys as last_keys from ("
            f"select m.id, m.flow, m.started_at, {STATUS} as status from messages m where {condition(q)}) a "
            "cross join lateral (select r.started_at, r.wall_ns, r.keys from messages r where r.id = a.id "
            "order by r.started_at desc, r.attempt desc, r.step desc limit 1) l"
            f" order by a.started_at desc, a.id desc limit {limit + 1}")


def todays_sql(q: dict) -> str:
    """Main's statement of GET /admin/message-counts, an address the node no longer has: the range and the flow only."""
    w = f"m.step = 0 and m.attempt = 1 and m.started_at >= {lit(q['from'])} and m.started_at < {lit(q['to'])}"
    if q.get("flow"):
        w += f" and m.flow = {lit(q['flow'])} and m.step_name = 'ingress'"
    return f"select a.status, count(*) as n from (select {STATUS} as status from messages m where {w}) a group by a.status"


HOUR = {"from": HOUR_FROM, "to": HOUR_TO}
GATE = {
    "the hour, no other condition": HOUR,
    "the hour, one flow of twenty": {**HOUR, "flow": "flow-01"},
    "the hour, a key one message carries": {**HOUR, "key": ("order", "o2000000")},
}
REPORTED = {
    "the hour, a key 500 000 messages carry": {**HOUR, "key": ("tenant", "big")},
    "the hour, a step every message passed": {**HOUR, "step": "transform"},
    "the hour, a step no message passed": {**HOUR, "step": "nowhere"},
    "the hour, one flow and a step": {**HOUR, "flow": "flow-01", "step": "transform"},
    "five minutes, no other condition": {"from": f"{DAY} 10:55:00+00", "to": HOUR_TO},
    "the week, 2.5 million (over the limit)": {"from": WEEK_FROM, "to": HOUR_TO},
}
PARALLEL = ["the hour, a key 500 000 messages carry", "the hour, a step every message passed"]
LISTS = {
    "the list's first page, the hour": HOUR,
    "the list's first page, one flow": {**HOUR, "flow": "flow-01"},
    "the list's first page, a key one message carries": {**HOUR, "key": ("order", "o2000000")},
}

# --- Postgres in Docker ----------------------------------------------------------------------------------------------


def sh(*args: str, stdin: str | None = None, check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(args, input=stdin, text=True, capture_output=True, check=check)


def psql(db: str, sql: str, check: bool = True, options: str = "-c jit=off") -> subprocess.CompletedProcess:
    """Runs sql in db through psql inside the container, unaligned, tuples only; ON_ERROR_STOP when check."""
    args = ["docker", "exec", "-i", "-e", f"PGOPTIONS={options}", CONTAINER, "psql", "-U", "rail8", "-d", db, "-X", "-q", "-A", "-t"]
    if check:
        args += ["-v", "ON_ERROR_STOP=1"]
    r = sh(*args, stdin=sql, check=False)
    if check and r.returncode != 0:
        raise RuntimeError(f"psql in {db} failed: {r.stderr.strip()}\n{sql[:400]}")
    return r


def value(db: str, sql: str) -> str:
    return psql(db, sql).stdout.strip()


def start() -> None:
    sh("docker", "rm", "-f", "-v", CONTAINER, check=False)
    sh("docker", "volume", "rm", VOLUME, check=False)
    sh("docker", "run", "-d", "--name", CONTAINER, "-e", "POSTGRES_USER=rail8", "-e", "POSTGRES_PASSWORD=rail8", "-e", "POSTGRES_DB=rail8",
       "-v", f"{VOLUME}:/var/lib/postgresql", IMAGE)
    for _ in range(60):
        if sh("docker", "exec", CONTAINER, "pg_isready", "-U", "rail8", "-d", "rail8", check=False).returncode == 0 \
                and psql("rail8", "select 1", check=False).returncode == 0:
            return
        time.sleep(1)
    raise RuntimeError("Postgres did not start")


def stop() -> None:
    sh("docker", "rm", "-f", "-v", CONTAINER, check=False)
    sh("docker", "volume", "rm", VOLUME, check=False)


def migrate(db: str, through: int) -> None:
    """Creates db and applies deploy/postgres's migrations V1 to V<through>, each in one transaction, as Flyway does."""
    psql("rail8", f"create database {db}")
    for version, path in migrations():
        if version <= through:
            psql(db, "begin;\n" + path.read_text() + "\ncommit;")


def migrations() -> list[tuple[int, Path]]:
    found = [(int(re.match(r"V(\d+)__", p.name).group(1)), p) for p in MIGRATIONS.glob("V*__*.sql")]
    return sorted(found)


def settle(db: str, quiet: int = 90, limit: int = 3600) -> float:
    """Waits until autovacuum is done with db: no vacuum running and no autovacuum or autoanalyze finished in the last
    `quiet` seconds. Answers the seconds waited."""
    begun = time.monotonic()
    last, quiet_since = None, time.monotonic()
    while time.monotonic() - begun < limit:
        state = value(db, "select (select count(*) from pg_stat_progress_vacuum) || ':' || "
                          "(select coalesce(sum(autovacuum_count + autoanalyze_count), 0) from pg_stat_user_tables)")
        running, done = state.split(":")
        if running != "0" or state != last:
            last, quiet_since = state, time.monotonic()
        elif time.monotonic() - quiet_since >= quiet:
            return time.monotonic() - begun
        time.sleep(5)
    raise RuntimeError(f"autovacuum did not settle in {db} within {limit} s")


def no_vacuum_then_checkpoint() -> None:
    while value("rail8", "select count(*) from pg_stat_progress_vacuum") != "0":
        time.sleep(1)
    psql("rail8", "checkpoint")


# --- the data --------------------------------------------------------------------------------------------------------

MESSAGE_ID = "md5('m' || n)::uuid::text"
STARTED = (f"case when n <= 1500000 then timestamptz {lit(WEEK_FROM)} + (n - 1) * interval '345.6 milliseconds' "
           f"else timestamptz {lit(HOUR_FROM)} + (n - 1500001) * interval '3.6 milliseconds' end")


def rows_sql(lo: int, hi: int, steps: str, attempt: int, failed_step: str, which: str = "true") -> str:
    """Inserts, for the messages n in lo..hi for which `which` holds, a row of each step in `steps` (a values list of
    (step, name)) at `attempt`, the step 2 row failed where `failed_step` holds; started and created 1 ms apart a step."""
    return f"""insert into messages(id, step, flow, step_name, outcome, error, started_at, created_at, wall_ns, cpu_ns, headers, props, keys,
                         body_hash, hash_algorithm, body_key, body_size, versions, attempt, log)
select id, s.step, flow, s.name, case when s.step = 2 and ({failed_step}) then 'failed' else 'ok' end,
       case when s.step = 2 and ({failed_step}) then 'the partner answered 500' end,
       t + s.step * interval '1 millisecond', t + s.step * interval '1 millisecond', 1000000, 500000,
       '{{"content-type": "application/xml"}}', '{{}}', jsonb_build_object('order', 'o' || n), decode('0102030405060708', 'hex'),
       'sha256-64', case when s.step = 0 then id end, 132, '{{"flow": "1"}}', {attempt}, null
from (select n, {MESSAGE_ID} as id, 'flow-' || lpad((n % 20 + 1)::text, 2, '0') as flow, {STARTED} as t
      from generate_series({lo}, {hi}) n where {which}) x
cross join (values {steps}) s(step, name)
on conflict (id, step, attempt) do nothing"""


ALL_STEPS = "(0, 'ingress'), (1, 'transform'), (2, 'deliver')"
RETRY_STEPS = "(1, 'transform'), (2, 'deliver')"


def keys_sql(lo: int, hi: int) -> str:
    return f"""insert into message_keys(name, value, message_id, step)
select 'order', 'o' || n, {MESSAGE_ID}, 0 from generate_series({lo}, {hi}) n
union all select 'tenant', 'big', {MESSAGE_ID}, 0 from generate_series(greatest({lo}, 1500001), {hi}) n where n % 2 = 0
on conflict (name, value, message_id) do nothing"""


def load(db: str, first: int, last: int, chunk: int = 250_000) -> None:
    """The messages first..last with their healthy sets' rows, a chunk a transaction, in the order of their arrival."""
    for lo in range(first, last + 1, chunk):
        hi = min(lo + chunk - 1, last)
        psql(db, "begin;\n" + ";\n".join([
            rows_sql(lo, hi, ALL_STEPS, 1, "n % 1000 in (7, 13) or n % 2500 = 17"),
            rows_sql(lo, hi, RETRY_STEPS, 2, "false", "n % 1000 = 13"),
            keys_sql(lo, hi)]) + ";\ncommit;")


def healthy_sets(db: str, last: int) -> None:
    psql(db, f"""begin;
insert into dlq(id, flow, stage, step, error, parked_at)
select {MESSAGE_ID}, 'flow-' || lpad((n % 20 + 1)::text, 2, '0'), 'deliver', 2, 'the partner answered 500', {STARTED}
from generate_series(1, {last}) n where n % 2500 = 17;
insert into work(id, flow, step, available_at)
select {MESSAGE_ID}, 'flow-' || lpad((n % 20 + 1)::text, 2, '0'), 1, {STARTED} from generate_series({last - 749}, {last}) n;
insert into audit(at, actor, action, subject, detail)
select {STARTED}, 'admin', 'message.cancel', 'message/' || {MESSAGE_ID}, '{{}}'::jsonb from generate_series(1, {last}) n where n % 1000 = 23
union all select now(), 'admin', 'message.cancel', 'message/none-' || n, '{{}}'::jsonb from generate_series(1, 52) n;
commit;""")


def grow_sets(db: str, residues_dlq: str, residues_work: str, residues_failed: str, failed_steps: str) -> None:
    """Grows the sets over the whole week: the messages n whose n % 25 is in the residues get a DLQ row, a work row of
    their flow, or rows of attempt 3 (`failed_steps`, the last one failed)."""
    psql(db, f"""begin;
insert into dlq(id, flow, stage, step, error, parked_at)
select {MESSAGE_ID}, 'flow-' || lpad((n % 20 + 1)::text, 2, '0'), 'deliver', 2, 'the partner answered 500', {STARTED}
from generate_series(1, 2500000) n where n % 25 in ({residues_dlq}) on conflict (id) do nothing;
insert into work(id, flow, step, available_at)
select {MESSAGE_ID}, 'flow-' || lpad((n % 20 + 1)::text, 2, '0'), 1, {STARTED} from generate_series(1, 2500000) n where n % 25 in ({residues_work});
{rows_sql(1, 2500000, failed_steps, 3, "true", f"n % 25 in ({residues_failed})")};
commit;""")


def set_entries(db: str) -> dict[str, int]:
    r = value(db, "select (select count(*) from dlq) || ',' || (select count(*) from work) || ',' || "
                  "(select count(*) from audit where action = 'message.cancel') || ',' || "
                  "(select count(*) from messages where outcome = 'failed' or attempt > 1)").split(",")
    sets = dict(zip(["dlq", "work", "cancels", "failed or retried rows"], map(int, r)))
    sets["entries"] = sum(sets.values())
    return sets


# --- measuring a statement -------------------------------------------------------------------------------------------


def node_tx(sql: str, timeout_ms: int = TIMEOUT_MS, workers: bool = True) -> str:
    return ("begin;\nset transaction isolation level read committed;\n"
            f"set local statement_timeout = '{timeout_ms}ms';\nset local plan_cache_mode = force_custom_plan;\n"
            + ("" if workers else "set local max_parallel_workers_per_gather = 0;\n")
            + f"\\timing on\n{sql};\n\\timing off\nrollback;\n")


def run_once(db: str, sql: str, timeout_ms: int = TIMEOUT_MS, workers: bool = True) -> tuple[float | None, str]:
    """One run in the node's transaction: its seconds by psql's timing, None when Postgres ended it; and what it answered."""
    r = psql(db, node_tx(sql, timeout_ms, workers), check=False)
    if "canceling statement" in r.stderr:
        return None, "ended: " + r.stderr.strip().splitlines()[0]
    if r.returncode != 0 or "ERROR" in r.stderr:
        raise RuntimeError(f"statement failed: {r.stderr.strip()}\n{sql[:300]}")
    return timings(r.stdout)[0], "\n".join(line for line in r.stdout.splitlines() if not line.startswith("Time:"))


def measure(db: str, sql: str, timeout_ms: int = TIMEOUT_MS, workers: bool = True, runs: int = 3) -> dict:
    """A warm run, then `runs` timed: their seconds (None for one Postgres ended), the median of those that ended
    normally (None if any was ended), and what the last answered."""
    run_once(db, sql, timeout_ms, workers)
    times, answer = [], ""
    for _ in range(runs):
        s, answer = run_once(db, sql, timeout_ms, workers)
        times.append(s)
    return {"times": times, "median": None if None in times else median(times), "answer": answer}


def explain(db: str, sql: str, workers: bool = True) -> str:
    r = psql(db, node_tx("explain (analyze, buffers) " + sql, 0, workers).replace("\\timing on\n", "").replace("\\timing off\n", ""))
    return r.stdout


PLANS: list[str] = []


def case(db: str, name: str, sql: str, workers: bool = True, timeout_ms: int = TIMEOUT_MS, runs: int = 3, label: str = "") -> dict:
    m = measure(db, sql, timeout_ms, workers, runs)
    plan = explain(db, sql, workers)
    title = f"{label}{name}{'' if workers else ', no parallel worker'}"
    PLANS.append(f"=== {title}\n{plan}")
    m.update(plan_summary(plan))
    m["name"] = title
    print(f"  {title}: {fmt(m['median'])} {m['times']} | {m['answer'].strip()[:80]}", flush=True)
    return m


def fmt(s: float | None) -> str:
    if s is None:
        return "ended at the timeout"
    return f"{s * 1000:.0f} ms" if s >= 0.0995 else f"{s * 1000:.1f} ms"


# --- intake ----------------------------------------------------------------------------------------------------------

INTAKE = """with g as materialized (
  select gen_random_uuid()::text as id, 'flow-' || lpad((1 + floor(random() * 20))::int::text, 2, '0') as flow,
         clock_timestamp() as t, random() < 0.01 as fail
  from generate_series(1, 100)),
k as (insert into message_keys(name, value, message_id, step) select 'order', g.id, g.id, 0 from g
      on conflict (name, value, message_id) do nothing)
insert into messages(id, step, flow, step_name, outcome, error, started_at, wall_ns, cpu_ns, headers, props, keys, body_hash,
                     hash_algorithm, body_key, body_size, versions, attempt, log)
select g.id, s.step, g.flow, s.name, case when s.step = 2 and g.fail then 'failed' else 'ok' end,
       case when s.step = 2 and g.fail then 'the partner answered 500' end, g.t + s.step * interval '1 millisecond',
       1000000, 500000, '{"content-type": "application/xml"}', '{}', jsonb_build_object('order', g.id),
       decode('0102030405060708', 'hex'), 'sha256-64', case when s.step = 0 then g.id end, 132, '{"flow": "1"}', :attempt, null
from g cross join (values (0, 'ingress'), (1, 'transform'), (2, 'deliver')) s(step, name)
on conflict (id, step, attempt) do nothing;
"""


def put_script() -> None:
    sh("docker", "exec", "-i", CONTAINER, "sh", "-c", "cat > /tmp/intake.sql", stdin=INTAKE)


def pgbench(db: str, attempt: int, transactions: int | None = None, seconds: int | None = None, own_vacuums: bool = False) -> dict:
    """One pgbench run of the intake script by one client: its messages a second and the WAL bytes a message wrote, the
    autovacuums of db's tables that ended in it. With own_vacuums, it then waits until db has no vacuum or analyze running
    or due; `vacuum_seconds` is how long one ran in db during that wait, the WAL counts what they wrote, and
    `charged_rate` adds their time to the run's."""
    wal0 = value("rail8", "select pg_current_wal_lsn()")
    av0 = value(db, "select coalesce(sum(autovacuum_count), 0) from pg_stat_user_tables")
    limit = ["-t", str(transactions)] if transactions else ["-T", str(seconds)]
    r = sh("docker", "exec", CONTAINER, "pgbench", "-n", "-U", "rail8", "-c", "1", *limit, "-D", f"attempt={attempt}",
           "-f", "/tmp/intake.sql", db)
    tps = pgbench_tps(r.stdout)
    messages = int(re.search(r"actually processed: (\d+)", r.stdout).group(1)) * 100
    av = int(value(db, "select coalesce(sum(autovacuum_count), 0) from pg_stat_user_tables")) - int(av0)
    vacuum_seconds = own_vacuum_seconds(db) if own_vacuums else 0.0
    wal = int(value("rail8", f"select pg_wal_lsn_diff(pg_current_wal_lsn(), '{wal0}')"))
    return {"rate": tps * 100, "messages": messages, "wal_per_message": wal / messages, "autovacuums": av,
            "vacuum_seconds": vacuum_seconds, "charged_rate": charged(messages, tps * 100, vacuum_seconds)}


# Whether autovacuum is running in the current database, and how many of its tables it would vacuum or analyze now, by
# Postgres 18's rules: dead rows over the threshold (capped by autovacuum_vacuum_max_threshold), rows inserted since the
# last vacuum over the insert threshold scaled by the table's unfrozen share, rows changed since the last analyze over its
# threshold; a table's own options first.
DUE = """with t as (
  select s.n_dead_tup, s.n_ins_since_vacuum, s.n_mod_since_analyze, greatest(c.reltuples, 0) as tuples,
         case when c.relpages > 0 and c.relallfrozen > 0 then 1 - c.relallfrozen::float8 / c.relpages else 1 end as unfrozen,
         (select option_value from pg_options_to_table(c.reloptions) where option_name = 'autovacuum_enabled') as enabled,
         (select option_value::float8 from pg_options_to_table(c.reloptions) where option_name = 'autovacuum_vacuum_insert_threshold') as ins_base,
         (select option_value::float8 from pg_options_to_table(c.reloptions) where option_name = 'autovacuum_vacuum_insert_scale_factor') as ins_scale
  from pg_stat_user_tables s join pg_class c on c.oid = s.relid)
select (select count(*) from pg_stat_progress_vacuum where datname = current_database())
     + (select count(*) from pg_stat_progress_analyze where datname = current_database()) || ':' ||
       (select count(*) from t where coalesce(enabled, 'true') <> 'false' and (
          n_dead_tup > least(current_setting('autovacuum_vacuum_threshold')::float8
                             + current_setting('autovacuum_vacuum_scale_factor')::float8 * tuples,
                             current_setting('autovacuum_vacuum_max_threshold')::float8)
          or n_ins_since_vacuum > coalesce(ins_base, current_setting('autovacuum_vacuum_insert_threshold')::float8)
                                  + coalesce(ins_scale, current_setting('autovacuum_vacuum_insert_scale_factor')::float8) * tuples * unfrozen
          or n_mod_since_analyze > current_setting('autovacuum_analyze_threshold')::float8
                                   + current_setting('autovacuum_analyze_scale_factor')::float8 * tuples))"""


def own_vacuum_seconds(db: str, limit: float = 900) -> float:
    """Waits until db has no vacuum or analyze running and no table due for one; answers the seconds one ran meanwhile."""
    begun = last = time.monotonic()
    ran = 0.0
    time.sleep(1)   # the run's statistics reach the server when its session ends
    while time.monotonic() - begun < limit:
        running, due = value(db, DUE).split(":")
        now = time.monotonic()
        if running != "0":
            ran += now - last
        elif due == "0":
            return ran
        last = now
        time.sleep(0.5)
    raise RuntimeError(f"autovacuum of {db} did not end within {limit} s")


def paired(kind: str, attempt: int, rounds: int, messages: int) -> list[dict]:
    dbs = {"main": f"{kind}_main", "v37": f"{kind}_v37"}
    migrate(dbs["main"], 36)
    migrate(dbs["v37"], 37)
    put_script()
    out = []
    for i in range(rounds):
        order = ["main", "v37"] if i % 2 == 0 else ["v37", "main"]
        rnd = {}
        for side in order:
            no_vacuum_then_checkpoint()
            rnd[side] = pgbench(dbs[side], attempt, transactions=messages // 100, own_vacuums=True)
        change = rnd["v37"]["charged_rate"] / rnd["main"]["charged_rate"] - 1
        print(f"  {kind} round {i + 1} ({order[0]} first): main {rnd['main']['charged_rate']:.0f} msg/s, V37 {rnd['v37']['charged_rate']:.0f} msg/s, "
              f"{change * 100:+.1f} %; runs alone {rnd['main']['rate']:.0f} / {rnd['v37']['rate']:.0f}; vacuum s after "
              f"{rnd['main']['vacuum_seconds']:.1f} / {rnd['v37']['vacuum_seconds']:.1f}; WAL B/msg {rnd['main']['wal_per_message']:.0f} / "
              f"{rnd['v37']['wal_per_message']:.0f}; autovacuums in the run {rnd['main']['autovacuums']} / {rnd['v37']['autovacuums']}", flush=True)
        out.append({"first": order[0], **rnd})
    for name in dbs.values():   # no database of this kind is left for autovacuum to visit during the next kind's rounds
        psql("rail8", f"drop database {name}")
    return out


def beside(db: str, rounds: int, window: int) -> dict:
    """Intake for `window` seconds alone, while two counts of the hour run back to back, and while two of today's
    statement do; the order of the three turns each round."""
    put_script()
    loads = {"alone": None, "two counts at the new address": count_sql(HOUR), "two of today's statement": todays_sql(HOUR)}
    names = list(loads)
    out = {n: [] for n in names}
    for i in range(rounds):
        for name in names[i % 3:] + names[:i % 3]:
            no_vacuum_then_checkpoint()
            stop_at = time.monotonic() + window
            reads: list[float | None] = []
            threads = []
            if loads[name]:
                def loop(sql=loads[name], timeout=TIMEOUT_MS if name.startswith("two counts") else 0):
                    while time.monotonic() < stop_at:
                        reads.append(run_once(db, sql, timeout)[0])
                threads = [threading.Thread(target=loop) for _ in range(2)]
                for t in threads:
                    t.start()
            run = pgbench(db, 1, seconds=window)
            for t in threads:
                t.join()
            run["reads"] = reads
            out[name].append(run)
            done = [s for s in reads if s is not None]
            print(f"  beside round {i + 1}, {name}: {run['rate']:.0f} msg/s; {len(reads)} reads"
                  + (f", median {fmt(median(done))}, {len(reads) - len(done)} ended" if reads else ""), flush=True)
    return out


# --- retention -------------------------------------------------------------------------------------------------------

RETENTION = """do $$
declare
    scanned bigint; deleted bigint; c_at timestamptz; c_id text := ''; c_step int := -2147483648; total bigint := 0;
begin
    loop
        with scan as (
            select id, step, created_at from messages
             where created_at < CUTOFF and (created_at, id, step) > (coalesce(c_at, '-infinity'::timestamptz), c_id, c_step)
             order by created_at, id, step limit 1000),
        gone as (
            delete from messages m using (select distinct id from scan) s
             where m.id = s.id
               and not exists (select 1 from messages y where y.id = s.id and y.created_at >= CUTOFF)
               and not exists (select 1 from work w where w.id = s.id)
               and not exists (select 1 from dlq d where d.id = s.id)
             returning m.id, m.keys),
        keys as (
            delete from message_keys k using (select distinct g.id, e.key, e.value from gone g, jsonb_each_text(g.keys) e) x
             where k.name = x.key and k.value = x.value and k.message_id = x.id
             returning 1)
        select (select count(*) from scan), (select count(*) from gone), last.created_at, last.id, last.step
          into scanned, deleted, c_at, c_id, c_step
          from (select 1) one left join lateral
               (select created_at, id, step from scan order by created_at desc, id desc, step desc limit 1) last on true;
        total := total + deleted;
        commit;
        exit when scanned < 1000;
    end loop;
    raise notice 'deleted %', total;
end
$$;
"""


def attempts_index(db: str) -> dict:
    r = value(db, "select pg_relation_size('messages_attempts') || ',' || leaf_pages || ',' || empty_pages || ',' || deleted_pages "
                  "|| ',' || avg_leaf_density || ',' || (select count(*) from messages where outcome = 'failed' or attempt > 1) "
                  "from pgstatindex('messages_attempts')").split(",")
    return {"bytes": int(r[0]), "leaf_pages": int(r[1]), "empty_pages": int(r[2]), "deleted_pages": int(r[3]),
            "avg_leaf_density": float(r[4]), "entries": int(r[5])}


# --- the run ---------------------------------------------------------------------------------------------------------


def machine() -> dict:
    cpu = next((line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines() if line.startswith("model name")), "?")
    mem = next(line.split()[1] for line in Path("/proc/meminfo").read_text().splitlines() if line.startswith("MemTotal"))
    settings = value("rail8", "select string_agg(name || '=' || current_setting(name), ', ' order by name) from pg_settings where name in "
                              "('shared_buffers', 'work_mem', 'max_parallel_workers_per_gather', 'max_parallel_workers', 'max_worker_processes', "
                              "'synchronous_commit', 'fsync', 'full_page_writes', 'max_wal_size', 'effective_cache_size', 'random_page_cost', "
                              "'autovacuum_naptime', 'jit')")
    return {"cpus": int(sh("nproc").stdout), "cpu": cpu, "mem_kib": int(mem),
            "kernel": platform.release(), "image": IMAGE,
            "image_id": sh("docker", "image", "inspect", IMAGE, "--format", "{{.Id}}").stdout.strip(),
            "postgres": value("rail8", "select version()"), "settings": settings,
            "commit": sh("git", "-C", str(ROOT), "rev-parse", "--short", "HEAD").stdout.strip()
            + ("+dirty" if sh("git", "-C", str(ROOT), "status", "--porcelain").stdout.strip() else "")}


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--check", action="store_true", help="load and the three bounded counts only")
    p.add_argument("--only", default="load,counts,intake,beside,unvacuumed,sets,retention")
    p.add_argument("--rounds", type=int, default=MIN_ROUNDS)
    p.add_argument("--round-messages", type=int, default=200_000)
    p.add_argument("--window", type=int, default=60)
    p.add_argument("--beside-rounds", type=int, default=3)
    p.add_argument("--keep", action="store_true", help="leave the container and its volume")
    p.add_argument("--reuse", action="store_true", help="use the running container (after --keep)")
    a = p.parse_args()
    phases = ["load", "counts"] if a.check else a.only.split(",")
    OUT.mkdir(exist_ok=True)
    result_path = OUT / "counts.json"
    result: dict = json.loads(result_path.read_text()) if a.reuse and result_path.exists() else {}
    db = "counts"
    failed: list[str] = []
    if not a.reuse:
        start()
    try:
        result["machine"] = machine()
        print(f"machine: {result['machine']}", flush=True)
        if "load" in phases:
            print("load", flush=True)
            migrate(db, 36)
            begun = time.monotonic()
            load(db, 1, 2_500_000)
            healthy_sets(db, 2_500_000)
            loaded = time.monotonic() - begun
            waited = settle(db)
            v37 = MIGRATIONS / "V37__message_counts.sql"
            begun = time.monotonic()
            psql(db, "begin;\n" + v37.read_text() + "\ncommit;")
            v37_s = time.monotonic() - begun
            waited2 = settle(db)
            rows = int(value(db, "select count(*) from messages"))
            result["load"] = {"seconds": loaded, "settle_before_v37": waited, "v37_seconds": v37_s, "settle_after_v37": waited2,
                              "rows": rows, "sets": set_entries(db),
                              "table_bytes": int(value(db, "select pg_table_size('messages')")),
                              "indexes": value(db, "select string_agg(indexrelname || '=' || pg_relation_size(indexrelid), ', ' order by 1) "
                                                   "from pg_stat_user_indexes where relname = 'messages'")}
            print(f"  {result['load']}", flush=True)
        if "counts" in phases:
            print("counts", flush=True)
            gate = {name: case(db, name, count_sql(q)) for name, q in GATE.items()}
            result["gate"] = gate
            over = over_bound({n: m["median"] for n, m in gate.items()}, BOUND_S)
            if over:
                failed.append("bounded counts over 1 s: " + ", ".join(over))
            if not a.check:
                rep = [case(db, name, count_sql(q)) for name, q in REPORTED.items()]
                rep += [case(db, name, count_sql(REPORTED[name]), workers=False) for name in PARALLEL]
                rep += [case(db, name, list_sql(q)) for name, q in LISTS.items()]
                rep.append(case(db, "today's statement, the hour", todays_sql(HOUR), timeout_ms=0, runs=1))
                result["reported"] = rep
        if "intake" in phases:
            print("intake", flush=True)
            healthy = paired("healthy", 1, a.rounds, a.round_messages)
            storm = paired("storm", 2, a.rounds, a.round_messages)
            result["intake"] = {"healthy": healthy, "storm": storm}
            hv = intake_verdict([{s: r[s]["charged_rate"] for s in ("main", "v37")} for r in healthy])
            sv = storm_verdict([{s: r[s]["charged_rate"] for s in ("main", "v37")} for r in storm])
            result["intake"]["verdicts"] = {"healthy": hv, "storm": sv}
            print(f"  healthy intake: {hv}; storm: {sv}", flush=True)
            if hv == "fail":
                failed.append("healthy committed intake more than 5 % below main's")
        if "beside" in phases:
            print("beside", flush=True)
            # on a copy, so that the intake of its windows leaves the loaded database as it was
            for _ in range(60):   # the copy waits for autovacuum to leave the loaded database
                if psql("rail8", f"create database beside template {db}", check=False).returncode == 0:
                    break
                time.sleep(2)
            else:
                raise RuntimeError("could not copy the loaded database")
            result["beside"] = beside("beside", a.beside_rounds, a.window)
            psql("rail8", "drop database beside")
        if "unvacuumed" in phases:
            print("unvacuumed", flush=True)
            psql(db, "alter table messages set (autovacuum_enabled = false)")
            load(db, 2_500_001, 2_750_000)
            heap = int(value(db, "select count(*) from messages where step = 0 and attempt = 1 and started_at >= '2026-11-23 11:00+00'"))
            q = {"from": HOUR_FROM, "to": f"{DAY} 11:15:00+00"}
            result["unvacuumed"] = {"arrivals": heap, "cases": [
                case(db, "10:00 to 11:15, 250 000 of its arrivals not yet vacuumed", count_sql(q)),
                case(db, "the hour, beside 250 000 arrivals not yet vacuumed", count_sql(HOUR))]}
            psql(db, "alter table messages reset (autovacuum_enabled)")
            settle(db)
        if "sets" in phases:
            print("sets", flush=True)
            result["sets"] = []
            for label, grow in [("sets at 1 million entries: ", ("3", "5, 6", "7, 8, 9, 10, 11, 12, 13", "(2, 'deliver')")),
                                ("sets at 3 million entries: ", ("14, 15", "16, 17, 18", "20, 21, 22, 23, 24", ALL_STEPS))]:
                grow_sets(db, *grow)
                settle(db)
                stage = {"label": label, "sets": set_entries(db), "cases": []}
                print(f"  {label}{stage['sets']}", flush=True)
                for name, q in {**GATE, "the week, 2.5 million (over the limit)": REPORTED["the week, 2.5 million (over the limit)"]}.items():
                    m = case(db, name, count_sql(q), label=label)
                    if m["median"] is None or None in m["times"]:
                        s, answer = run_once(db, count_sql(q), timeout_ms=0)
                        m["without_timeout"] = s
                        print(f"    without a timeout: {fmt(s)}", flush=True)
                    stage["cases"].append(m)
                result["sets"].append(stage)
        if "retention" in phases:
            print("retention", flush=True)
            psql(db, "create extension if not exists pgstattuple")
            before = attempts_index(db)
            begun = time.monotonic()
            r = psql(db, RETENTION.replace("CUTOFF", f"timestamptz {lit(RETENTION_CUTOFF)}"))
            seconds = time.monotonic() - begun
            after = attempts_index(db)
            put_script()
            pgbench(db, 2, transactions=2000)   # 600 000 rows: the table is due for an autovacuum by V37's insert setting
            settle(db)
            vacuumed = attempts_index(db)
            pgbench(db, 2, transactions=1000)
            settle(db)
            grown = attempts_index(db)
            result["retention"] = {"seconds": seconds, "notice": r.stderr.strip(), "before": before, "after": after,
                                   "after_200000_retried_and_autovacuum": vacuumed, "after_100000_retried_more": grown}
            for k in ("before", "after", "after_200000_retried_and_autovacuum", "after_100000_retried_more"):
                print(f"  {k}: {result['retention'][k]}", flush=True)
    finally:
        result["failed"] = failed
        result_path.write_text(json.dumps(result, indent=2))
        (OUT / "counts-plans.txt").write_text("\n".join(PLANS))
        if not a.keep:
            stop()
    for f in failed:
        print(f"GATE FAILED: {f}", file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
