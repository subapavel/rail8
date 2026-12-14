package dev.rail8.jq;

import static dev.rail8.jq.ExplainLines.nodeLines;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.ExplainLines.Line;
import dev.rail8.jq.query.compile.CompileMode;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The path-shape facts at the explain seam (ADR-0007 "Path shape" with its amendments, ADR-0022's WALK key steps):
 * {@link JqFilter#explain()} shows {@code shape=<FIXED|WALK|TRACKED>} on each Update and PathOf line, and on no other.
 * A case names the shape of every Update and PathOf of its filter, in the order of their lines.
 *
 * <ul>
 *   <li>FIXED: a chain of steps by constant keys and indexes, the empty chain {@code .} among them.
 *   <li>WALK: a chain of field, index and iterate steps, of dynamic steps whose key has at most one result and does
 *       not read {@code .}, a key bound around the chain among them, and of guards: an If of at most one result whose
 *       condition has at most one and whose branches are chains or operations that make no path, {@code select} among
 *       them.
 *   <li>TRACKED: everything else, every chain of 10 000 steps or more, and a run of more than 512 constant steps, which
 *       the resolver fuses into one operation.
 * </ul>
 */
class PathShapeFactsTest {

  /** The shapes the Update and PathOf lines of {@code filter} show under {@code engine}, in line order. */
  private static List<String> shapes(JqEngine engine, String filter) {
    List<Line> lines = nodeLines(engine, filter);
    assertThat(lines)
        .as("lines of %s that are no Update or PathOf", filter)
        .filteredOn(l -> !isPathNode(l))
        .allSatisfy(l -> assertThat(l.facts()).as("facts of %s", l.fields()).doesNotContainKey("shape"));
    return lines.stream().filter(PathShapeFactsTest::isPathNode).map(l -> l.facts().get("shape")).toList();
  }

  private static boolean isPathNode(Line line) {
    String kind = line.fields().get(2);
    return kind.equals("Update") || kind.equals("PathOf");
  }

  /** {@code step} written {@code n} times. */
  private static String chain(String step, int n) {
    return step.repeat(n);
  }

  static Stream<Arguments> cases() {
    return Stream.of(
        // FIXED: constant keys and indexes, quiet ones too, and the empty chain.
        Arguments.argumentSet("FIXED: .a.b |= 1", ".a.b |= 1", List.of("FIXED")),
        Arguments.argumentSet("FIXED: .a[0].b = 1", ".a[0].b = 1", List.of("FIXED")),
        Arguments.argumentSet("FIXED: .[\"a\"][2] |= 1", ".[\"a\"][2] |= 1", List.of("FIXED")),
        Arguments.argumentSet("FIXED: .a? |= 5", ".a? |= 5", List.of("FIXED")),
        Arguments.argumentSet("FIXED: . |= 1", ". |= 1", List.of("FIXED")),
        Arguments.argumentSet("FIXED: path(.a[1].b)", "path(.a[1].b)", List.of("FIXED")),
        Arguments.argumentSet("FIXED: .a += 1", ".a += 1", List.of("FIXED")),
        // WALK: iterate steps, dynamic keys of one result that read no `.`, and INDEX's key step.
        Arguments.argumentSet("WALK: .items[].price |= . * 1.2", ".items[].price |= . * 1.2", List.of("WALK")),
        Arguments.argumentSet("WALK: INDEX's key step", "INDEX(.id)", List.of("WALK")),
        Arguments.argumentSet("WALK: INDEX(.[]; .k)", "INDEX(.[]; .k)", List.of("WALK")),
        Arguments.argumentSet("WALK: .[]? |= 1", ".[]? |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a variable key", "\"a\" as $k | .[$k] |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a null key", ".[null] |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a negated index, computed", ".[-1] |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a key computed from a variable", "\"a\" as $k | .[$k | tostring] |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a key bound around the chain", "{\"x\":\"a\"} as $r | .b[][$r.x] |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: .[$k] += [$x] in a reduce", "reduce (1,2) as $x ({}; .[$x|tostring] += [$x])", List.of("WALK")),
        Arguments.argumentSet("WALK: path(.a[])", "path(.a[])", List.of("WALK")),
        Arguments.argumentSet("WALK: map_values", "map_values(. + 1)", List.of("WALK")),
        // WALK: guards, select's If among them.
        Arguments.argumentSet("WALK: (.[] | select(.a > 1)) |= 5", "(.[] | select(.a > 1)) |= 5", List.of("WALK")),
        Arguments.argumentSet("WALK: a step after select", "(.[] | select(.a) | .b) |= 5", List.of("WALK")),
        Arguments.argumentSet("WALK: path(.[] | select(.a))", "path(.[] | select(.a))", List.of("WALK")),
        Arguments.argumentSet("WALK: a guard of two chains", "(if .a then .b.c else .d end) |= 1", List.of("WALK")),
        Arguments.argumentSet("WALK: a guard with an operation that makes no path", "(if .a then . else length end) |= 1", List.of("WALK")),
        // TRACKED: a descendant visited before its ancestor, keys that read `.` or have many results, slices, calls.
        Arguments.argumentSet("TRACKED: (.[] | (.[], .)) |= f", "(.[] | (.[], .)) |= length", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a key that reads .", ".[.k] |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: .[length] = 1", ".[length] = 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a key of many results", ".[\"a\", \"b\"] |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a slice", ".[1:2] |= [9]", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: (.a, .b) |= 1", "(.a, .b) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: .. |= 1", ".. |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: getpath", "getpath([\"a\"]) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: first(.[])", "first(.[]) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: (.a | .b)? |= 1", "(.a | .b)? |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: an Update on the left", "(.a |= 1) |= 2", List.of("TRACKED", "FIXED")),
        Arguments.argumentSet("TRACKED: a variable on the left", ". as $v | $v |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: del", "del(.a, .b)", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a guard's condition of many results", "(if (.a, .b) then . else empty end) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a guard's branch of many results", "(if .a then .[] else empty end) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: a branch that is no chain", "(if .a then . else 1 end) |= 1", List.of("TRACKED")),
        Arguments.argumentSet("FIXED: del(.a)", "del(.a)", List.of("FIXED")),
        // A run of more than 512 constant steps is fused into one operation that stands for them all: TRACKED.
        Arguments.argumentSet("FIXED: 512 field steps", chain(".a", 512) + " |= 1", List.of("FIXED")),
        Arguments.argumentSet("TRACKED: 513 field steps, fused", chain(".a", 513) + " |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: 10 000 field steps, fused", chain(".a", 10_000) + " |= 1", List.of("TRACKED")),
        // The 10 000-step rule: a chain of 10 000 steps or more is TRACKED.
        Arguments.argumentSet("WALK: 9 999 iterate steps", chain(".[]", 9_999) + " |= 1", List.of("WALK")),
        Arguments.argumentSet("TRACKED: 10 000 iterate steps", chain(".[]", 10_000) + " |= 1", List.of("TRACKED")),
        Arguments.argumentSet("TRACKED: 10 001 iterate steps", "path(" + chain(".[]", 10_001) + ")", List.of("TRACKED")));
  }

  /** The optimised compile shows each case's shapes. */
  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("cases")
  void pathShapeFacts(String filter, List<String> expected) {
    assertThat(shapes(JqEngine.builder().build(), filter)).as("shapes of %s", filter).isEqualTo(expected);
  }

  /** Under CONSERVATIVE and COPY_ONLY every shape is TRACKED, where the optimised compile shows FIXED and WALK. */
  @Test
  void conservativeShapesAreTracked() {
    String filter = ".a.b |= 1, (.items[].price |= . * 1.2), path(.a[0])";

    assertThat(shapes(JqEngine.builder().build(), filter)).as("optimised").containsExactly("FIXED", "WALK", "FIXED");
    for (CompileMode mode : List.of(CompileMode.CONSERVATIVE, CompileMode.COPY_ONLY)) {
      assertThat(shapes(JqEngine.builder().compileMode(mode).build(), filter)).as("%s", mode).containsExactly("TRACKED", "TRACKED", "TRACKED");
    }
  }
}
