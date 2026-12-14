package dev.rail8.jq;

import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.assertBudget;
import static dev.rail8.jq.RunBudgets.read;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.JqTermination.Budget;
import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqValue;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/**
 * An update's own owner at the public API: one update run writes in place what it copied earlier in the same run, so an
 * update over n paths builds bytes linear in n, in the optimised and the conservative compile. The copy-only compile
 * copies at every write, so the same update there ends with BYTES_BUILT under the same budget. Each run has the
 * bytes-built budget {@link #BUDGET} and no other. The expected results are jq-ref 1.8.2's, observed 2026-12-14:
 * {@code [range(1e5)] | .[] |= .+1 | length, add, .[0], .[-1]} gives 100000, 5000050000, 1 and 100000 in 0.23 s;
 * {@code {} | .[range(1e5)|tostring] = 1 | length} and {@code null | .[range(1e5)] = 1 | length} give 100000;
 * {@code [range(1e5)] | .[range(1e5)] |= empty | length} gives 0; on an object of the keys "0" to "99999", each with its
 * own number, {@code .[] |= .+1 | length, add} gives 100000 and 5000050000.
 */
class UpdateOwnerTest {
  /** The bytes-built budget of every run: 64 MiB, far below what a copy per write of 10⁵ slots builds. */
  private static final long BUDGET = 64L << 20;

  /** The engine whose Workspaces read the inputs; a run never reads, so no run charges for them. */
  private static final JqEngine READER = JqEngine.builder().build();

  /** Each update over 10⁵ paths, on null, with what it gives. */
  static List<Object[]> updates() {
    return List.of(
        new Object[] {"[range(1e5)] | .[] |= .+1 | length, add, .[0], .[-1]", List.of("100000", "5000050000", "1", "100000")},
        new Object[] {"{} | .[range(1e5)|tostring] = 1 | length", List.of("100000")},
        new Object[] {"null | .[range(1e5)] = 1 | length", List.of("100000")},
        new Object[] {"[range(1e5)] | .[range(1e5)] |= empty | length", List.of("0")});
  }

  @ParameterizedTest
  @MethodSource("updates")
  void anUpdateOverManyPathsBuildsLinearBytes(String filter, List<String> expected) {
    for (CompileMode mode : List.of(CompileMode.OPTIMISED, CompileMode.CONSERVATIVE)) {
      assertThat(results(mode, filter, JqNull.NULL)).as("%s under %s", filter, mode).isEqualTo(expected);
    }
  }

  @Test
  void anUpdateOfEveryKeyOfALargeObjectBuildsLinearBytes() {
    StringBuilder json = new StringBuilder("{");
    for (int i = 0; i < 100_000; i++) {
      json.append(i == 0 ? "" : ",").append('"').append(i).append("\":").append(i);
    }
    JqValue object = read(READER.newWorkspace(), json.append('}').toString().getBytes(US_ASCII)).root();
    for (CompileMode mode : List.of(CompileMode.OPTIMISED, CompileMode.CONSERVATIVE)) {
      assertThat(results(mode, ".[] |= .+1 | length, add", object)).as("every key's update under %s", mode).containsExactly("100000", "5000050000");
    }
  }

  /** The witness that the budget bounds the copies: copy-only copies the array at each of the 10⁵ writes. */
  @ParameterizedTest
  @EnumSource(value = CompileMode.class, names = "COPY_ONLY")
  void theCopyOnlyCompileCopiesAtEveryWrite(CompileMode mode) {
    JqEngine engine = engine(mode);
    assertBudget(
        () -> engine.compile("[range(1e5)] | .[] |= .+1").run(JqNull.NULL, NONE, new Results(), engine.newWorkspace()),
        Budget.BYTES_BUILT,
        "the copy-only update of 10⁵ elements");
  }

  private static List<String> results(CompileMode mode, String filter, JqValue input) {
    JqEngine engine = engine(mode);
    Results results = new Results();
    assertThat(engine.compile(filter).run(input, NONE, results, engine.newWorkspace())).as("run's answer for %s", filter).isTrue();
    return results.values.stream().map(JqValue::toJson).toList();
  }

  private static JqEngine engine(CompileMode mode) {
    Limits cli = Limits.cli();
    return JqEngine.builder()
        .limits(new Limits(Limits.UNLIMITED, Limits.UNLIMITED_TIME, cli.nestingDepth(), cli.recursionDepth(), BUDGET, Limits.UNLIMITED, cli.regexMatchTime(), cli.stackBytes()))
        .compileMode(mode)
        .build();
  }
}
