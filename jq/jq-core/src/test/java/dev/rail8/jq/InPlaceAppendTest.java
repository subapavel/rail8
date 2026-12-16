package dev.rail8.jq;

import static dev.rail8.jq.ExplainLines.nodeLines;
import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.assertBudget;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.ExplainLines.Line;
import dev.rail8.jq.JqTermination.Budget;
import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqValue;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * String appends in place at the public API. A {@code +} of two strings in a loop that owns its run appends past the
 * left string's end without a copy while that string ends where its buffer is filled, so {@code join} and {@code add}
 * on 10⁵ strings build bytes linear in the result, in the optimised and the conservative compile; the copy-only
 * compile copies the whole string at every {@code +}, so the same run there ends with BYTES_BUILT under the same
 * budget. A string, once made, never changes, however many appends start from it. Each run has the bytes-built budget
 * {@link #BUDGET} and no other.
 *
 * <p>The expected results are jq-ref 1.8.2's, observed 2026-12-16: on null, {@code [range(1e5)|tostring] | join(",")
 * | length, .[0:10], .[-12:]} gives 588889, "0,1,2,3,4," and ",99998,99999"; {@code [range(1e5)|tostring] | add |
 * length, .[0:10], .[-12:]} gives 488890, "0123456789" and "979999899999"; {@code [range(300) | [range(333)|tostring]]
 * | reduce .[] as $r (""; reduce $r[] as $w (.; . + $w)) | length, .[0:12], .[-6:]} gives 266700, "012345678910" and
 * "331332"; the three appends that start from one string give the values {@link #appends} lists.
 */
class InPlaceAppendTest {
  /** The bytes-built budget of every run: 64 MiB, far below what a copy per append of 10⁵ strings builds. */
  private static final long BUDGET = 64L << 20;

  static List<Object[]> linear() {
    return List.of(
        new Object[] {"[range(1e5)|tostring] | join(\",\") | length, .[0:10], .[-12:]", List.of("588889", "\"0,1,2,3,4,\"", "\",99998,99999\"")},
        new Object[] {"[range(1e5)|tostring] | add | length, .[0:10], .[-12:]", List.of("488890", "\"0123456789\"", "\"979999899999\"")});
  }

  @ParameterizedTest
  @MethodSource("linear")
  void inPlaceKeepsBytesBuiltLinear(String filter, List<String> expected) {
    for (CompileMode mode : List.of(CompileMode.OPTIMISED, CompileMode.CONSERVATIVE)) {
      assertThat(results(mode, filter)).as("%s under %s", filter, mode).isEqualTo(expected);
    }
  }

  /**
   * An inner reduce that inherits reads the outer loop's owner cell: its sites append to the string the outer run
   * owns, so 300 rows of 333 strings build bytes linear in the result. The site's licence names the outer loop.
   */
  @Test
  void aSiteInAnInheritingReduceAppendsUnderTheOuterOwner() {
    String filter = "[range(300) | [range(333)|tostring]] | reduce .[] as $r (\"\"; reduce $r[] as $w (.; . + $w)) | length, .[0:12], .[-6:]";
    assertThat(results(CompileMode.OPTIMISED, filter)).containsExactly("266700", "\"012345678910\"", "\"331332\"");
    List<String> shown = new ArrayList<>();
    for (Line line : nodeLines(engine(CompileMode.OPTIMISED), "reduce .[] as $r (\"\"; reduce $r[] as $w (.; . + $w))")) {
      String own = line.facts().get("own");
      if (own != null) {
        shown.add(line.fields().get(1) + " own=" + own);
      }
    }
    assertThat(shown).as("the licences of the nested reduce").containsExactly("1 own=OWNS", "9 own=INHERITS@1", "18 own=SOLE@1");
  }

  /** The witness that the budget bounds the copies: copy-only copies the whole string at each of the 10⁵ appends. */
  @ParameterizedTest
  @EnumSource(value = CompileMode.class, names = "COPY_ONLY")
  void theCopyOnlyCompileCopiesAtEveryAppend(CompileMode mode) {
    JqEngine engine = engine(mode);
    assertBudget(
        () -> engine.compile("[range(1e5)|tostring] | join(\",\")").run(JqNull.NULL, NONE, new Results(), engine.newWorkspace()),
        Budget.BYTES_BUILT,
        "the copy-only join of 10⁵ strings");
  }

  /**
   * Appends that start from one string, each against jq-ref: the first grows the buffer, and every later one copies,
   * since the string no longer ends where the buffer is filled; no append changes a string already made.
   */
  static List<Arguments> appends() {
    return List.of(
        Arguments.of("[foreach range(3) as $i (\"\"; . + \"x\"; . as $s | ($s + \"a\"), ($s + \"b\"))]", "[\"xa\",\"xb\",\"xxa\",\"xxb\",\"xxxa\",\"xxxb\"]"),
        Arguments.of("reduce range(2) as $i (\"s\"; . as $s | ($s + \"a\") as $x | $s + \"b\" | . + $x)", "\"sbsabsbsaa\""),
        Arguments.of("reduce (\"a\",\"b\") as $x (\"s\"; . as $s | . + $x | [., $s + \"c\"] | .[0] + .[1])", "\"sascbsascc\""));
  }

  @ParameterizedTest
  @MethodSource("appends")
  void anAppendNeverChangesAStringAlreadyMade(String filter, String expected) {
    for (CompileMode mode : CompileMode.values()) {
      assertThat(results(mode, filter)).as("%s under %s", filter, mode).containsExactly(expected);
    }
  }

  private static List<String> results(CompileMode mode, String filter) {
    JqEngine engine = engine(mode);
    Results results = new Results();
    assertThat(engine.compile(filter).run(JqNull.NULL, NONE, results, engine.newWorkspace())).as("run's answer for %s", filter).isTrue();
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
