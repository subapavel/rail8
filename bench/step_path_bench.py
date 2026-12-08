#!/usr/bin/env python3
"""What the step-path write costs intake: the step column as V49 left it (step_name, the steps' names) against V50's
(step_path, the steps' ids), written by pgbench in alternating rounds on the quickstart's Postgres in Docker, healthy and
charged as counts_bench.py measures it. Three shapes: the bench's (3 steps), the demo invoice's (6) and ten `to` steps (11).

Usage: python3 bench/step_path_bench.py <rounds> <messages a run> [<shape substring>]    writes bench/out/step-path.json
"""
import json, re, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import counts_bench as cb

SHAPES = {
 "bench (3 steps)": (["ingress","transform","deliver"], ["","k3f9x2","m8q1ab"]),
 "demo invoice (6 steps)": (["ingress","validate","extractKey","route","xslt","to"], ["","k3f9x2","m8q1ab","q81mzc","d4w7np","h2t6vr"]),
 "ten to (11 steps)": (["ingress", "to"] + [f"to{i}" for i in range(2, 11)], [""] + [f"{c}00001" for c in "abcdefghij"]),
}
def script(col, names, last_fail_step):
    vals = ", ".join(f"({i}, '{n}')" for i, n in enumerate(names))
    return f"""with g as materialized (
  select gen_random_uuid()::text as id, 'flow-' || lpad((1 + floor(random() * 20))::int::text, 2, '0') as flow,
         clock_timestamp() as t, random() < 0.01 as fail from generate_series(1, 100)),
k as (insert into message_keys(name, value, message_id, step) select 'order', g.id, g.id, 0 from g on conflict (name, value, message_id) do nothing)
insert into messages(id, step, flow, {col}, outcome, error, started_at, wall_ns, cpu_ns, headers, props, keys, body_hash,
                     hash_algorithm, body_key, body_size, versions, attempt, log)
select g.id, s.step, g.flow, s.name, case when s.step = {last_fail_step} and g.fail then 'failed' else 'ok' end,
       case when s.step = {last_fail_step} and g.fail then 'the partner answered 500' end, g.t + s.step * interval '1 millisecond',
       1000000, 500000, '{{"content-type": "application/xml"}}', '{{}}', jsonb_build_object('order', g.id),
       decode('0102030405060708', 'hex'), 'sha256-64', case when s.step = 0 then g.id end, 132, '{{"flow": "1"}}', 1, null
from g cross join (values {vals}) s(step, name)
on conflict (id, step, attempt) do nothing;
"""
def run(db, f, msgs):
    wal0 = cb.value("rail8", "select pg_current_wal_lsn()")
    r = cb.sh("docker","exec",cb.CONTAINER,"pgbench","-n","-U","rail8","-c","1","-t",str(msgs//100),"-f",f,db)
    tps = cb.pgbench_tps(r.stdout)
    lat = float(re.search(r"latency average = ([\d.]+) ms", r.stdout).group(1))
    n = int(re.search(r"actually processed: (\d+)", r.stdout).group(1))*100
    vs = cb.own_vacuum_seconds(db)
    wal = int(cb.value("rail8", f"select pg_wal_lsn_diff(pg_current_wal_lsn(), '{wal0}')"))
    rate = tps*100
    return {"rate": rate, "charged": cb.charged(n, rate, vs), "wal": wal/n, "lat_ms": lat, "vac": vs}
def main(rounds, msgs, only):
    cb.start()
    out = {}
    try:
        for si,(shape,(old,new)) in enumerate(SHAPES.items()):
            if only and only not in shape: continue
            dbs = {"A": f"a{si}", "B": f"b{si}"}
            cb.migrate(dbs["A"], 49); cb.migrate(dbs["B"], 50)
            for side,col,names in (("A","step_name",old),("B","step_path",new)):
                cb.sh("docker","exec","-i",cb.CONTAINER,"sh","-c",f"cat > /tmp/{side}.sql",stdin=script(col,names,len(names)-1))
            res = []
            for i in range(rounds):
                order = ["A", "B"] if i % 2 == 0 else ["B", "A"]
                rnd = {}
                for s in order:
                    cb.no_vacuum_then_checkpoint()
                    rnd[s] = run(dbs[s], f"/tmp/{s}.sql", msgs)
                res.append({"first": order[0], **rnd})
                print(shape, i+1, order[0], {s:(round(rnd[s]["charged"]), round(rnd[s]["rate"]), round(rnd[s]["wal"]), round(rnd[s]["lat_ms"],3)) for s in "AB"}, flush=True)
            out[shape] = res
            for d in dbs.values(): cb.psql("rail8", f"drop database {d}")
    finally:
        cb.stop()
        cb.OUT.mkdir(exist_ok=True)
        (cb.OUT / "step-path.json").write_text(json.dumps(out, indent=1))
main(int(sys.argv[1]), int(sys.argv[2]), sys.argv[3] if len(sys.argv)>3 else "")
