#!/usr/bin/env bash
# Each version's authentication statement of a token, alone, for each caller the comparison seeded (bench/compare/run.sh leaves
# them in rail8_bench_base and rail8_bench_head): the bytes of its row, the rows its plan's nodes returned, the shared buffers it
# hit and read, and its planning and execution time from EXPLAIN (ANALYZE, BUFFERS), the median of 21 runs after one. The head's
# statement is measured for a GET and for a request that changes, which also reads the protected marks.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
: "${PGHOST:=localhost}" "${PGPORT:=5432}" "${PGUSER:=rail8}" "${PGPASSWORD:=rail8}"
export PGHOST PGPORT PGUSER PGPASSWORD
ACCESS="$(java -cp "platform/runtime/target/classes:bench/target/lib/*" bench/compare/AccessText.java 2>/dev/null)" python3 - <<'PY'
import json, os, statistics, subprocess
COLUMNS = ("u.id, u.name, u.kind, u.password, u.first_password, u.password_set_at, u.generation, u.created_at, u.created_by, u.blocked_at,"
           " t.id as t_id, t.user_id as t_user_id, t.name as t_name, encode(t.fingerprint, 'hex') as t_fingerprint,"
           " t.created_at as t_created_at, t.created_by as t_created_by, t.expires_at as t_expires_at,"
           " t.last_used_at as t_last_used_at, t.revoked_at as t_revoked_at")
def sql(db, text):
    return subprocess.run(["psql", "-d", db, "-AtXq", "-c", text], check=True, capture_output=True, text=True).stdout.strip()
def statement(version, token, changes):
    if version == "base":
        return (f"select {COLUMNS}, array(select r.role from role_assignments r where r.user_id = u.id and r.scope = 'installation') as roles"
                f" from tokens t join users u on u.id = t.user_id where t.id = '{token}'")
    access = os.environ["ACCESS"].replace("$2", "true" if changes else "false")
    return f"select {COLUMNS}, acc.* from tokens t join users u on u.id = t.user_id {access} where t.id = '{token}'"
def walk(node):
    yield node
    for child in node.get("Plans", []): yield from walk(child)
print("| version | caller | request | bytes | rows of the plan's nodes | shared hit / read | planning ms | execution ms |")
print("| --- | --- | --- | --- | --- | --- | --- | --- |")
for version, db in (("base", "rail8_bench_base"), ("head", "rail8_bench_head")):
    for caller in ("whole", "typical", "at-limit"):
        token = sql(db, f"select t.id from tokens t join users u on u.id = t.user_id where u.name = 'bench-{caller}'")
        for changes in ((False,) if version == "base" else (False, True)):
            text = statement(version, token, changes)
            size = sql(db, f"select octet_length(row_to_json(q)::text) from ({text}) q")
            plans = [json.loads(sql(db, f"explain (analyze, buffers, format json) {text}"))[0] for _ in range(22)][1:]
            rows = sum(n["Actual Rows"] * n["Actual Loops"] for n in walk(plans[0]["Plan"]))
            top = plans[0]["Plan"]
            print(f"| {version} | {caller} | {'change' if changes else 'GET'} | {size} | {rows:.0f} | {top['Shared Hit Blocks']} / {top['Shared Read Blocks']} |"
                  f" {statistics.median(p['Planning Time'] for p in plans):.3f} | {statistics.median(p['Execution Time'] for p in plans):.3f} |")
PY
