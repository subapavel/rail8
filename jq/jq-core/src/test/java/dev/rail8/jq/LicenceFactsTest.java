package dev.rail8.jq;

import static dev.rail8.jq.ExplainLines.nodeLines;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.ExplainLines.Line;
import dev.rail8.jq.query.compile.CompileMode;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The in-place licence facts at the explain seam: {@link JqFilter#explain()} shows {@code own=} on each node whose
 * licence is not NONE, {@code rhs=SOLE} on a SOLE MODIFY Update whose right side is licensed on the old leaf, and
 * {@code esc=} on a loop whose main walk failed. A case names every line that shows {@code own=} or {@code rhs=}, as
 * {@code <body> <id> own=<licence>[ rhs=SOLE]}, by freeze id.
 *
 * <ul>
 *   <li>A licence: G4, {@code add}, {@code join}, {@code INDEX}, {@code from_entries}, {@code pick} and {@code
 *       fromstream}, an Update on the chain, a MODIFY whose right side is licensed and one whose right side keeps the
 *       old leaf twice, a nested reduce that inherits, and a condition that binds the chain and can raise nothing.
 *   <li>No licence (STRINGS sites, OWN Updates): the chain held twice through a Comma, a Bind, an Alt or a condition
 *       of many results; {@code . + .}; a TRACKED Update; a Bind of a part; a value that is no VALUE; a value of many
 *       results that reads nothing; a dynamic key in a Foreach's extract; a condition, a guard, a right side or a value
 *       that binds the chain or a part of it and may raise it as an error's payload; a nested reduce whose source
 *       reads the chain, which owns alone; a reduce in a right side, which owns alone.
 *   <li>Path mode: nothing in a PathOf body holds a licence.
 * </ul>
 */
class LicenceFactsTest {

  /** The lines of {@code filter} that show {@code own=} or {@code rhs=}, as the cases name them. */
  private static List<String> licences(JqEngine engine, String filter) {
    List<String> shown = new ArrayList<>();
    for (Line line : nodeLines(engine, filter)) {
      String own = line.facts().get("own");
      String rhs = line.facts().get("rhs");
      if (own != null || rhs != null) {
        shown.add(line.fields().get(0) + " " + line.fields().get(1) + (own == null ? "" : " own=" + own) + (rhs == null ? "" : " rhs=" + rhs));
      }
    }
    return shown;
  }

  /** The lines of {@code filter} that show {@code esc=}, as {@code <body> <id> esc=<id>}. */
  private static List<String> escapes(JqEngine engine, String filter) {
    return nodeLines(engine, filter).stream()
        .filter(l -> l.facts().containsKey("esc"))
        .map(l -> l.fields().get(0) + " " + l.fields().get(1) + " esc=" + l.facts().get("esc"))
        .toList();
  }

  static Stream<Arguments> cases() {
    return Stream.of(
        // Licensed: the chain enters at _state, `. + [$x]` is a SOLE site, a reduce owns.
        Arguments.argumentSet("G4", "reduce .[] as $x ([]; . + [$x])", List.of("main 1 own=OWNS", "main 11 own=SOLE@1")),
        Arguments.argumentSet("add", "add", List.of("main 1 own=OWNS", "main 8 own=SOLE@1")),
        Arguments.argumentSet("join: a move whose value is an If", "join(\",\")", List.of("main 4 own=OWNS", "main 40 own=SOLE@4", "main 43 own=SOLE@4")),
        Arguments.argumentSet("INDEX: an ASSIGN of WALK shape", "INDEX(.id)", List.of("main 1 own=OWNS", "main 8 own=SOLE@1")),
        Arguments.argumentSet("from_entries", "from_entries", List.of("main 26 own=OWNS", "main 33 own=SOLE@26")),
        Arguments.argumentSet("pick: setpath, whose target is its input", "pick(.a)", List.of("main 3 own=OWNS", "main 16 own=SOLE@3")),
        Arguments.argumentSet(
            "fromstream: a Foreach, its emit retires, a + in a borrow stays STRINGS",
            "fromstream(.[])",
            List.of("main 4 own=OWNS", "main 8 own=RETIRES@4", "main 40 own=SOLE@4", "main 57 own=STRINGS@4", "main 60 own=SOLE@4", "main 77 own=SOLE@4")),
        Arguments.argumentSet(
            ".[$k] += [$x]: a MODIFY whose right side is licensed",
            "reduce .[] as [$k,$x] ({}; .[$k] += [$x])",
            List.of("main 1 own=OWNS", "main 21 own=SOLE@1 rhs=SOLE", "main 24 own=SOLE@1")),
        Arguments.argumentSet(".a |= [.x,.x]: a right side that keeps the old leaf twice", "reduce .[] as $x ({}; .a |= [.x,.x])", List.of("main 1 own=OWNS", "main 8 own=SOLE@1")),
        Arguments.argumentSet(
            "a nested reduce inherits",
            "reduce .[] as $r ({}; reduce $r[] as $w (.; .[$w] += 1))",
            List.of("main 1 own=OWNS", "main 9 own=INHERITS@1", "main 20 own=SOLE@1 rhs=SOLE", "main 23 own=SOLE@1")),
        Arguments.argumentSet(
            "a condition that binds a part and raises nothing",
            "reduce .[] as $x ([]; if (. as $q | $q | length) > 0 then . + [$x] else . end)",
            List.of("main 1 own=OWNS", "main 21 own=SOLE@1")),
        // No licence: the sites stay STRINGS and the Updates OWN.
        Arguments.argumentSet("(. + [$x]), (. + [0]): both sides read", "reduce .[] as $x ([]; (. + [$x]), (. + [0]))", List.of("main 1 own=OWNS", "main 12 own=STRINGS@1", "main 18 own=STRINGS@1")),
        Arguments.argumentSet(". as $s | . + [$x] | [$s,.]: a Bind of the chain", "reduce .[] as $x ([]; . as $s | . + [$x] | [$s,.])", List.of("main 1 own=OWNS", "main 14 own=STRINGS@1")),
        Arguments.argumentSet("(. + [$x]) // .: the right side reads", "reduce .[] as $x ([]; (. + [$x]) // .)", List.of("main 1 own=OWNS", "main 12 own=STRINGS@1")),
        Arguments.argumentSet("a condition of many results", "reduce .[] as $x ([]; if (true,true) then . + [1] else . end)", List.of("main 1 own=OWNS", "main 15 own=STRINGS@1")),
        Arguments.argumentSet(". + .: the chain is both operands", "reduce .[] as $x ([]; . + .)", List.of("main 1 own=OWNS", "main 8 own=STRINGS@1")),
        Arguments.argumentSet("a TRACKED Update on the chain", "reduce .[] as $x ({}; (.a,.b) |= [$x])", List.of("main 8 own=OWN")),
        Arguments.argumentSet("a Bind of a part", "reduce .[] as $x ({}; .a as $y | .b += [$y])", List.of("main 1 own=OWNS", "main 13 own=OWN", "main 15 own=STRINGS@1")),
        Arguments.argumentSet("a Try is no VALUE", "reduce .[] as $x ({}; (try error(.a) catch .) as $y | .a += [1] | [$y])", List.of("main 1 own=OWNS", "main 18 own=OWN", "main 20 own=STRINGS@1")),
        Arguments.argumentSet("a free value of many results", "reduce 1 as $x ([]; (1,2) as $y | . + [$y])", List.of("main 1 own=OWNS", "main 15 own=STRINGS@1")),
        Arguments.argumentSet("a value that keeps its arguments", "reduce (1,2) as $x ([]; (. + [$x]) as $y | $y + [length])", List.of("main 1 own=OWNS", "main 14 own=STRINGS@1", "main 20 own=STRINGS@1")),
        Arguments.argumentSet(".b = .a", "reduce .[] as $x ({}; .b = .a)", List.of("main 10 own=OWN")),
        Arguments.argumentSet("a dynamic key in a Foreach's extract", "foreach .[] as $k ({}; .[$k] = 1; .[$k])", List.of("main 8 own=OWN")),
        Arguments.argumentSet(
            "a condition that binds the chain and raises it",
            "reduce (1,2) as $x ([]; try (. + [$x] | if (. as $q | $q | error) then . else . end) catch [., .] | .[0] += [9])",
            List.of("main 1 own=OWNS", "main 16 own=STRINGS@1", "main 34 own=OWN", "main 37 own=STRINGS@1")),
        Arguments.argumentSet(
            "a guard that binds a part and calls a function that raises it",
            "def g: if . == null then (null|g) else error end; reduce 1 as $x ({a:{b:[]}}; try (.a.b += [$x] | (.a | select(.b as $q | $q | g)) |= 1) catch [., .] | .[0] += [9])",
            List.of("main 1 own=OWNS", "main 18 own=OWN", "main 22 own=STRINGS@1", "main 25 own=OWN", "main 44 own=OWN", "main 47 own=STRINGS@1")),
        Arguments.argumentSet(
            "a right side whose condition binds the old leaf and raises it",
            "reduce .[] as $x ({}; .a |= (if (. as $q | $q | error) then . + [1] else . end))",
            List.of("main 1 own=OWNS", "main 8 own=SOLE@1", "main 19 own=STRINGS@1")),
        Arguments.argumentSet(
            "a value whose condition binds the chain and raises it",
            "reduce .[] as $x ([]; (if (. as $q | $q | error) then 1 else 2 end) as $n | . + [$n])",
            List.of("main 1 own=OWNS", "main 20 own=STRINGS@1")),
        Arguments.argumentSet(
            "a nested reduce whose source reads the chain owns alone",
            "reduce .[] as $r ({}; reduce .a[] as $w (.; .[$w] += 1))",
            List.of("main 9 own=OWNS", "main 20 own=SOLE@9 rhs=SOLE", "main 23 own=SOLE@9")),
        Arguments.argumentSet(
            "a reduce in a right side is no link of the child walk",
            "reduce .[] as $x ({}; .a |= reduce $x[] as $y (.; . + [$y]))",
            List.of("main 1 own=OWNS", "main 8 own=SOLE@1", "main 11 own=OWNS", "main 23 own=SOLE@11")),
        // Path mode: a loop in a PathOf body holds no licence, nor do its sites.
        Arguments.argumentSet("a loop in path mode", "path(reduce .[] as $x ([]; . + [$x]))", List.of()));
  }

  /** The optimised compile shows each case's licences. */
  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("cases")
  void licenceFacts(String filter, List<String> expected) {
    assertThat(licences(JqEngine.builder().build(), filter)).as("licences of %s", filter).isEqualTo(expected);
  }

  /** A loop whose main walk failed names the node it escaped at; a licensed loop names none. */
  @Test
  void aFailedWalkNamesWhereItEscaped() {
    JqEngine engine = JqEngine.builder().build();
    // The Comma at 8 holds the chain on both sides; the Foreach's extract at 12 is a dynamic key.
    assertThat(escapes(engine, "reduce .[] as $x ([]; (. + [$x]), (. + [0]))")).containsExactly("main 1 esc=8");
    assertThat(escapes(engine, "foreach .[] as $k ({}; .[$k] = 1; .[$k])")).containsExactly("main 0 esc=12");
    assertThat(escapes(engine, "reduce .[] as $x ([]; . + [$x])")).isEmpty();
  }

  /**
   * The conservative compile, and copy-only with it, runs no dataflow: every site in a loop's region is STRINGS and
   * its loop OWNS, every Update OWN, and an OWNS Foreach's emit retires; no SOLE, INHERITS or {@code rhs=}.
   */
  @Test
  void conservativeLicencesRunNoDataflow() {
    for (CompileMode mode : List.of(CompileMode.CONSERVATIVE, CompileMode.COPY_ONLY)) {
      JqEngine engine = JqEngine.builder().compileMode(mode).build();
      assertThat(licences(engine, "reduce .[] as $x ([]; . + [$x])")).as("G4 under %s", mode).containsExactly("main 1 own=OWNS", "main 11 own=STRINGS@1");
      assertThat(licences(engine, "INDEX(.id)")).as("INDEX under %s", mode).containsExactly("main 8 own=OWN");
      assertThat(licences(engine, "reduce .[] as $r ({}; reduce $r[] as $w (.; .[$w] += 1))"))
          .as("a nested reduce under %s", mode)
          .containsExactly("main 9 own=OWNS", "main 20 own=OWN", "main 23 own=STRINGS@9");
      assertThat(licences(engine, "fromstream(.[])"))
          .as("fromstream under %s", mode)
          .containsExactly("main 4 own=OWNS", "main 8 own=RETIRES@4", "main 40 own=STRINGS@4", "main 57 own=STRINGS@4", "main 60 own=STRINGS@4", "main 77 own=STRINGS@4");
    }
  }

  /**
   * Every prelude definition, called as {@code name(.;…)}, compiles in each mode with its licences checked: the facts'
   * own check runs as an assertion when they are made, and fails the compile on a table that breaks what the backend
   * relies on. The tests run with assertions on.
   */
  @Test
  void theBuiltinLibraryPassesTheLicenceCheck() {
    assertThat(dev.rail8.jq.query.analysis.Facts.class.desiredAssertionStatus()).as("assertions on in query-core's analysis").isTrue();
    List<String> failed = new ArrayList<>();
    for (CompileMode mode : CompileMode.values()) {
      JqEngine engine = JqEngine.builder().compileMode(mode).build();
      for (String signature : PreludeSignatures.DEFINITIONS) {
        String filter = PreludeSignatures.call(signature);
        try {
          engine.compile(filter);
        } catch (JqCompileException stub) {
          // A Stub, as PreludeCompileTest pins it.
        } catch (AssertionError e) {
          failed.add(mode + " " + filter + ": " + e.getMessage());
        }
      }
    }
    assertThat(failed).as("prelude calls whose licences fail the check").isEmpty();
  }
}
