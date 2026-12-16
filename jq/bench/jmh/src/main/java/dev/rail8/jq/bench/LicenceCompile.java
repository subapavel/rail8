package dev.rail8.jq.bench;

import dev.rail8.jq.JqEngine;
import dev.rail8.jq.JqFilter;
import dev.rail8.jq.Limits;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * A diagnostic with no bench id: the optimised compile of the filters whose loops the in-place licence analysis
 * licenses, with Gates' JMH settings. Its operation is one {@link JqEngine#compile} of {@link #filter} on an engine
 * built once under {@link Limits#embedded()}, so it times the parse, the IR, the analyses and the backend, and not the
 * prelude's parse.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(
    value = 2,
    jvmArgs = {"-Xms2g", "-Xmx2g"})
@Warmup(iterations = 3, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Threads(1)
@State(Scope.Thread)
public class LicenceCompile {

  /** G4's filter, then builtins whose loops hold a licence. */
  @Param({"reduce .[] as $x ([]; . + [$x])", "INDEX(.id)", "join(\",\")", "pick(.a)", "fromstream(.[])"})
  public String filter;

  private JqEngine engine;

  /** Builds the engine and compiles the filter once, so the prelude is parsed before the first operation. */
  @Setup
  public void setUp() {
    engine = JqEngine.builder().limits(Limits.embedded()).build();
    engine.compile(filter);
  }

  /** One compile of the filter. */
  @Benchmark
  public JqFilter compile() {
    return engine.compile(filter);
  }
}
