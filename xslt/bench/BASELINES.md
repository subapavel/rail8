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
- Run started: 2026-12-14T13:41:43.010906369Z

## Scenarios

The score is JMH's mean with its 99.9% error; time per operation unless the unit says operations per second.
Runs are forks × (warm-up + measured iterations). Allocation is bytes allocated per operation, from JMH's GC
profiler.

| Scenario | Benchmark | Params | Score | Allocation per op | Runs |
| --- | --- | --- | --- | --- | --- |
| S1 | `StepBench.ingressOnly` | bodyBytes=100000 | 97.477 ± 7.861 us/op | 196.2 KiB | 2 × (3 + 5) |
| S1 | `StepBench.s1Invoice` | bodyBytes=100000 | 3528.447 ± 213.851 us/op | 4.7 MiB | 2 × (3 + 5) |
| S2 | `FirstMessageBench.s2FirstMessageAfterDeploy` | bodyBytes=100000 | 154.571 ± 23.828 ms/op | 52.2 MiB | 10 × (0 + 1) |
| S2 | `FirstMessageBench.s2FirstMessageAfterDeploy` | bodyBytes=2000 | 75.713 ± 25.320 ms/op | 45.9 MiB | 10 × (0 + 1) |
| S2 | `StepBench.s2FiveConditionsThenStep` | bodyBytes=100000 | 3663.486 ± 30.197 us/op; p50 3547.1, p99 5595.1 us/op | 5.2 MiB | 2 × (3 + 5) |
| S2 | `StepBench.s2FiveConditionsThenStep` | bodyBytes=2000 | 137.588 ± 1.326 us/op; p50 123.1, p99 327.2 us/op | 284.8 KiB | 2 × (3 + 5) |
| S2 | `StepBench.s2OneCondition` | bodyBytes=100000 | 2024.368 ± 16.881 us/op; p50 1953.8, p99 3498.8 us/op | 1.1 MiB | 2 × (3 + 5) |
| S2 | `StepBench.s2OneCondition` | bodyBytes=2000 | 54.477 ± 0.370 us/op; p50 50.2, p99 106.9 us/op | 87.4 KiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3GroupSort` |  | 586.187 ± 91.562 ms/op | 253.1 MiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3GroupSort200MB` |  | 5529.839 ± 3149.645 ms/op | 2500.6 MiB | 1 × (1 + 3) |
| S3 | `ProcessorBench.s3IdentityModify` |  | 868.522 ± 439.514 ms/op | 412.7 MiB | 2 × (3 + 5) |
| S3 | `ProcessorBench.s3IdentityModify200MB` |  | 9926.188 ± 96878.783 ms/op | 4144.4 MiB | 1 × (1 + 3) |
| S4 | not measured: see below | | | | |
| S5 | `ProcessorBench.s5AnalyzeStringFormatDateTime` |  | 182.948 ± 16.711 ms/op | 263.3 MiB | 2 × (3 + 5) |
| S6 | `ProcessorBench.s6ParseJson` |  | 51.185 ± 3.962 ms/op | 72.9 MiB | 2 × (3 + 5) |
| S6 | `ProcessorBench.s6XmlToJson` |  | 33.746 ± 10.665 ms/op | 34.3 MiB | 2 × (3 + 5) |
| S7 | `ProcessorBench.s7CompileFiftyModules` |  | 1139.068 ± 723.160 ms/op | 369.9 MiB | 2 × (3 + 5) |
| S7 | `ProcessorBench.s7CompileTodaysStylesheet` |  | 0.968 ± 0.194 ms/op | 205.5 KiB | 2 × (3 + 5) |
| S8 | `StepBench.s8Accumulator` | bodyBytes=100000 | 480.043 ± 42.145 ops/s | 6.0 MiB | 2 × (3 + 5), 8 threads |
| S8 | `StepBench.s8Fork` | bodyBytes=100000 | 1298.519 ± 283.378 ops/s | 1.3 MiB | 2 × (3 + 5), 8 threads |
| S8 | `StepBench.s8Iterate` | bodyBytes=100000 | 1142.249 ± 167.032 ops/s | 1.7 MiB | 2 × (3 + 5), 8 threads |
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
- S8: Three streamable shapes at 100 KB, eight threads: identity-modify with an accumulator, xsl:iterate totals, and xsl:fork of two groupings.
- S9: Streaming over 2 GB.
- S10: Strict validation against a schema.

### Throughput and peak heap of S3 and S8

MB/s is the input's bytes over the mean time per operation, or times the operations per second of all
threads. Peak heap is the sum of the heap pools' peaks in each fork, an upper bound of the fork's peak heap:
it is set mostly by the heap the fork was given in its `@Fork`, and includes the inputs the benchmark holds
for the whole fork. It is not the live set.

| Benchmark | Input | MB/s | Peak heap |
| --- | --- | --- | --- |
| `StepBench.s8Accumulator` | 97.7 KiB | 48.0 | 2319.6 MiB |
| `StepBench.s8Fork` | 97.7 KiB | 129.9 | 1451.3 MiB |
| `StepBench.s8Iterate` | 97.7 KiB | 114.2 | 1461.8 MiB |
| `ProcessorBench.s3GroupSort` | 19.1 MiB | 34.1 | 3053.1 MiB |
| `ProcessorBench.s3IdentityModify` | 19.1 MiB | 23.0 | 2717.8 MiB |
| `ProcessorBench.s3GroupSort200MB` | 190.7 MiB | 36.2 | 3851.1 MiB |
| `ProcessorBench.s3IdentityModify200MB` | 190.7 MiB | 20.1 | 6211.1 MiB |

## Not measured

- S4: Saxon-HE does not stream: it builds the whole tree, and a 1 GB input does not fit the scenario's point. Streaming is a Saxon-EE feature, which this bench does not use.
- S9: Saxon-HE does not stream (see S4); its tree of a 2 GB input needs a heap several times that size, which this bench does not attempt.
- S10: Saxon-HE has no schema validator; validation is a Saxon-EE feature, which this bench does not use.
- S1 here is the step in one process, the body written to the test kit's in-memory blob store; the node's
  end-to-end S1 (HTTP in, journal, Postgres, HTTP out) is the node bench's, and is not repeated here.
- S3, S5 and S6 run on the step's processor without the step around it: their inputs are past the step's body
  limit (S3), or the scenario measures the functions, not the envelope (S5, S6).
- S8 runs today's step, which builds a tree; no shape streams on Saxon-HE. S8 above 100 KB is not measured
  here: Saxon is the comparison at 100 KB, and the larger sizes are measured on the engine's own paths.
- The live set of S3 and S8, as against the peak heap above.
- Saxon-EE and Saxon-PE: not measured; they are commercial, and this bench runs only open-source code.
- Other machines, other JDKs, other garbage collectors than the JVM's default: not measured.

## Running it again

From `xslt/`: `../mvnw -B -Pbench -DskipTests package -pl bench -am`, then
`java -cp bench/target/benchmarks.jar dev.rail8.xslt.bench.Reports bench bench/target/reports`.
It takes about twenty minutes and rewrites this file, `baselines.tsv` and `PROFILE.md`.
