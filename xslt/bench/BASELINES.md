# Baselines on Saxon-HE

What the engine is measured against: today's `xslt` step and `xpath` conditions on Saxon-HE, scenario by
scenario. Written by `Reports` in this module from one run on the machine below; no number here comes from
anywhere else. `baselines.tsv` holds the same numbers for tools.

## Machine

- CPU: Intel(R) Xeon(R) Processor @ 2.10GHz, 4 logical processors as the OS reports them
- Memory: 16473224 kB
- OS: Linux 6.18.44-fc-v1607 amd64
- JDK: Java HotSpot(TM) 64-Bit Server VM 25.0.5.1+4-LTS-20, the JVM's default garbage collector; each benchmark's heap is set by its `@Fork`
- JVM options from the environment: `-XX:+UnlockDiagnosticVMOptions -XX:DisableIntrinsic=_base64_encodeBlock,_base64_decodeBlock`
- Saxon: 12.4, the version the platform's `xslt` step pins
- JMH: 1.37
- Run started: 2026-12-14T13:13:41.538104811Z

## Scenarios

The score is JMH's mean with its 99.9% error; time per operation unless the unit says operations per second.
Runs are forks × (warm-up + measured iterations). Allocation is bytes allocated per operation, from JMH's GC
profiler.

| Scenario | Benchmark | Params | Score | Allocation per op | Runs |
| --- | --- | --- | --- | --- | --- |
| S1 | `StepBench.ingressOnly` | bodyBytes=100000 | 94.665 ± 3.746 us/op | 196.1 KiB | 2 × (3 + 5) |
| S1 | `StepBench.s1Invoice` | bodyBytes=100000 | 3412.662 ± 126.851 us/op | 4.6 MiB | 2 × (3 + 5) |
| S2 | `FirstMessageBench.s2FirstMessageAfterDeploy` | bodyBytes=100000 | 164.375 ± 28.650 ms/op | 51.2 MiB | 10 × (0 + 1) |
| S2 | `FirstMessageBench.s2FirstMessageAfterDeploy` | bodyBytes=2000 | 79.908 ± 15.732 ms/op | 44.9 MiB | 10 × (0 + 1) |
| S2 | `StepBench.s2FiveConditionsThenStep` | bodyBytes=100000 | 3720.832 ± 36.412 us/op; p50 3588.1, p99 6645.8 us/op | 5.2 MiB | 2 × (3 + 5) |
| S2 | `StepBench.s2FiveConditionsThenStep` | bodyBytes=2000 | 111.819 ± 0.798 us/op; p50 100.0, p99 236.4 us/op | 285.2 KiB | 2 × (3 + 5) |
| S2 | `StepBench.s2OneCondition` | bodyBytes=100000 | 2027.721 ± 13.993 us/op; p50 1972.2, p99 3319.9 us/op | 1.1 MiB | 2 × (3 + 5) |
| S2 | `StepBench.s2OneCondition` | bodyBytes=2000 | 56.474 ± 0.314 us/op; p50 51.3, p99 115.3 us/op | 88.3 KiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3GroupSort` |  | 508.882 ± 59.073 ms/op | 253.1 MiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3GroupSort200MB` |  | 5502.649 ± 10541.081 ms/op | 2500.7 MiB | 1 × (1 + 3) |
| S3 | `ProcessorBench.s3IdentityModify` |  | 848.473 ± 519.908 ms/op | 413.9 MiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3IdentityModify200MB` |  | 9183.639 ± 38478.967 ms/op | 4100.4 MiB | 1 × (1 + 3) |
| S4 | not measured: see below | | | | |
| S5 | `ProcessorBench.s5AnalyzeStringFormatDateTime` |  | 187.119 ± 8.269 ms/op | 263.5 MiB | 2 × (3 + 5) |
| S6 | `ProcessorBench.s6ParseJson` |  | 50.558 ± 3.204 ms/op | 72.9 MiB | 2 × (3 + 5) |
| S6 | `ProcessorBench.s6XmlToJson` |  | 31.199 ± 4.689 ms/op | 35.0 MiB | 2 × (3 + 5) |
| S7 | `ProcessorBench.s7CompileFiftyModules` |  | 1054.071 ± 943.619 ms/op | 370.3 MiB | 2 × (3 + 5) |
| S7 | `ProcessorBench.s7CompileTodaysStylesheet` |  | 0.550 ± 0.479 ms/op | 204.2 KiB | 2 × (3 + 5) |
| S8 | `StepBench.s8Aggregate` | bodyBytes=100000 | 1361.130 ± 393.011 ops/s | 1.4 MiB | 2 × (3 + 5), 8 threads |
| S8 | `StepBench.s8Filter` | bodyBytes=100000 | 1139.672 ± 173.333 ops/s | 1.6 MiB | 2 × (3 + 5), 8 threads |
| S8 | `StepBench.s8Split` | bodyBytes=100000 | 813.957 ± 111.608 ops/s | 2.8 MiB | 2 × (3 + 5), 8 threads |
| S9 | not measured: see below | | | | |
| S10 | not measured: see below | | | | |

### What each scenario ran

- S1: Today's step: the invoice-to-partner stylesheet over a 100 KB invoice, ingress write included.
- S2: Five xpath conditions then the step, and one condition alone, at 2 KB and 100 KB; and the first message after deploy, in a fresh JVM.
- S3: Identity-modify and grouping/sort/keys/format-number over a 20 MB and a 200 MB invoice, bytes to bytes.
- S4: Streaming split of 1 GB.
- S5: analyze-string and format-dateTime over 10 000 rows.
- S6: parse-json and xml-to-json of 1 MB.
- S7: Compiling fifty modules of 2 MB in all, and today's invoice stylesheet, each through a fresh step factory.
- S8: Three streamable shapes (filter, aggregate, split) at 100 KB, eight threads.
- S9: Streaming over 2 GB.
- S10: Strict validation against a schema.

### Peak heap of S3

The sum of the heap pools' peaks in each fork, an upper bound of the fork's peak heap; it includes the input's
bytes, which the benchmark holds for the whole fork.

| Benchmark | Input | Peak heap |
| --- | --- | --- |
| `ProcessorBench.s3GroupSort` | 19.1 MiB | 3271.1 MiB |
| `ProcessorBench.s3IdentityModify` | 19.1 MiB | 2721.9 MiB |
| `ProcessorBench.s3GroupSort200MB` | 190.7 MiB | 3787.1 MiB |
| `ProcessorBench.s3IdentityModify200MB` | 190.7 MiB | 6206.4 MiB |

## Not measured

- S4: Saxon-HE does not stream: it builds the whole tree, and a 1 GB input does not fit the scenario's point. Streaming is a Saxon-EE feature, which this bench does not use.
- S9: Saxon-HE does not stream (see S4); a 2 GB tree is past what this machine's 15 GB holds comfortably.
- S10: Saxon-HE has no schema validator; validation is a Saxon-EE feature, which this bench does not use.
- S1 here is the step in one process, the body written to the test kit's in-memory blob store; the node's
  end-to-end S1 (HTTP in, journal, Postgres, HTTP out) is the node bench's, and is not repeated here.
- S3, S5 and S6 run on the step's processor without the step around it: their inputs are past the step's body
  limit (S3), or the scenario measures the functions, not the envelope (S5, S6).
- S8 runs today's step, which builds a tree; no shape streams on Saxon-HE.
- Saxon-EE and Saxon-PE: not measured; they are commercial, and this bench runs only open-source code.
- Other machines, other JDKs, other garbage collectors than the JVM's default: not measured.

## Running it again

From `xslt/`: `../mvnw -B -Pbench -DskipTests package -pl bench -am`, then
`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Reports bench bench/target/reports`.
It takes about twenty minutes and rewrites this file, `baselines.tsv` and `PROFILE.md`.
