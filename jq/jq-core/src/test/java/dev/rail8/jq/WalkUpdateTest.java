package dev.rail8.jq;

import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.read;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqValue;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Updates whose left side the optimised compile walks in place, at the public API. G5, {@code .items[].price |= . * 1.2},
 * over 10⁵ items builds bytes linear in the items: one copy of the items array and of each item, never one per write;
 * {@code walk(.)} runs 20 000 levels deep, on the Java stack and on the trampoline; and an update whose left side meets
 * no path builds nothing. The expected results are jq-ref 1.8.2's, observed 2026-12-16: G5 on the items below gives
 * 100000 items, the first price 1.2 and the last 120000; {@code reduce range(20000) as $i (0; [.]) | walk(.)}
 * descended 20 000 times gives 0, and the same with {@code {a: .}} and {@code walk(if type == "number" then . + 1 else .
 * end)} gives 1; {@code {"a":[]} | .a[] |= 1} gives {@code {"a":[]}}.
 */
class WalkUpdateTest {
  /** The items of G5's document at 10⁵. */
  private static final int ITEMS = 100_000;

  /**
   * The bytes-built budget of G5 at 10⁵: 128 bytes an item and 1 MiB besides. One copy of each item and of the array
   * takes 104 bytes an item; a copy of the array per write would take 10⁵ times the array.
   */
  private static final long G5_BUDGET = 128L * ITEMS + (1L << 20);

  /** The engine whose Workspaces read the inputs; a run never reads, so no run charges for them. */
  private static final JqEngine READER = JqEngine.builder().build();

  @Test
  void g5At1e5BuildsBytesLinearInTheItems() {
    StringBuilder json = new StringBuilder("{\"orders\":[],\"items\":[");
    for (int i = 0; i < ITEMS; i++) {
      json.append(i == 0 ? "" : ",").append("{\"sku\":\"s").append(i).append("\",\"price\":").append(i + 1).append('}');
    }
    JqValue document = read(READER.newWorkspace(), json.append("],\"a\":{\"b\":{\"c\":\"x\"}}}").toString().getBytes(US_ASCII)).root();
    JqEngine engine = engine(CompileMode.OPTIMISED, G5_BUDGET, Limits.cli().stackBytes());

    assertThat(results(engine, ".items[].price |= . * 1.2 | .items | length, .[0].price, .[-1].price", document)).containsExactly("100000", "1.2", "120000");
  }

  @Test
  void walkRuns20000LevelsDeepOnTheStackAndOnTheTrampoline() {
    for (long stackBytes : new long[] {Limits.cli().stackBytes(), 0}) {
      JqEngine engine = engine(CompileMode.OPTIMISED, Limits.UNLIMITED, stackBytes);
      assertThat(results(engine, "reduce range(20000) as $i (0; [.]) | walk(.) | reduce range(20000) as $i (.; .[0])", JqNull.NULL))
          .as("walk(.) 20 000 arrays deep, declaring %d stack bytes", stackBytes)
          .containsExactly("0");
      assertThat(results(engine, "reduce range(20000) as $i (0; {a: .}) | walk(if type == \"number\" then . + 1 else . end) | reduce range(20000) as $i (.; .a)", JqNull.NULL))
          .as("walk updating a number 20 000 objects deep, declaring %d stack bytes", stackBytes)
          .containsExactly("1");
    }
  }

  @Test
  void anUpdateThatMeetsNoPathBuildsNothing() {
    JqValue document = read(READER.newWorkspace(), "{\"a\":[]}".getBytes(US_ASCII)).root();
    JqEngine engine = engine(CompileMode.OPTIMISED, 0, Limits.cli().stackBytes());
    assertThat(results(engine, ".a[] |= 1", document)).containsExactly("{\"a\":[]}");
  }

  private static List<String> results(JqEngine engine, String filter, JqValue input) {
    Results results = new Results();
    assertThat(engine.compile(filter).run(input, NONE, results, engine.newWorkspace())).as("run's answer for %s", filter).isTrue();
    return results.values.stream().map(JqValue::toJson).toList();
  }

  private static JqEngine engine(CompileMode mode, long bytesBuilt, long stackBytes) {
    Limits cli = Limits.cli();
    return JqEngine.builder()
        .limits(new Limits(Limits.UNLIMITED, Limits.UNLIMITED_TIME, cli.nestingDepth(), cli.recursionDepth(), bytesBuilt, Limits.UNLIMITED, cli.regexMatchTime(), stackBytes))
        .compileMode(mode)
        .build();
  }
}
