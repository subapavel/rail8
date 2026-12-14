package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.oracle.diff.CaseFormat;
import dev.rail8.jq.oracle.diff.DiffCase;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The paths-v1 Generator over its whole seed range, with the bounds of its freeze that need no recording. */
class PathsV1Test {

  /** Every test draws the range itself: PIT credits a static initializer to no test, so its mutants would live. */
  private final List<PathsV1.Generated> generated = all();

  private static List<PathsV1.Generated> all() {
    List<PathsV1.Generated> out = new ArrayList<>();
    for (long seed = PathsV1.FROM; seed < PathsV1.TO; seed++) out.add(PathsV1.generate(seed));
    return out;
  }

  /** Every name a filter may hold: the path builtins, the value tests and right sides, and the syntax. */
  private static final Set<String> NAMES =
      Set.of(
          "path", "select", "if", "then", "else", "end", "first", "limit", "getpath", "empty", "type", "length", "null", "true",
          "false", "del", "setpath", "delpaths", "pick", "paths", "to_entries", "with_entries", "value", "map_values", "walk",
          "tostream", "fromstream", "tostring", "as", "a", "b", "c");

  /** The names that a path position must never hold: they would reach a shape of {@code DEVIATIONS.md}. */
  private static final Set<String> NEVER =
      Set.of("reduce", "foreach", "last", "label", "break", "try", "catch", "input", "inputs", "sort", "env", "debug", "stderr");

  private static final Pattern STRING = Pattern.compile("\"[^\"]*\"");

  /** A name or a field name after a dot, not a variable: no number literal of the Generator has an exponent. */
  private static final Pattern NAME = Pattern.compile("(?<![$\\w])[a-z_][a-z0-9_]*");

  /** A fractional index {@code [1.5]} or a slice with a fractional bound. */
  static final Pattern FRACTIONAL = Pattern.compile("\\[-?\\d+\\.\\d+]|\\[-?\\d+\\.\\d+:|:-?\\d+\\.\\d+]|[\\[,]-?\\d+\\.\\d+[,\\]]");

  private static Set<String> names(String filter) {
    Set<String> out = new HashSet<>();
    Matcher m = NAME.matcher(STRING.matcher(filter).replaceAll("\"\""));
    while (m.find()) out.add(m.group());
    return out;
  }

  private long count(Predicate<PathsV1.Generated> p) {
    return generated.stream().filter(p).count();
  }

  @Test
  void theSeedRangeIsTwoHundredSeedsPerForm() {
    assertThat(PathsV1.FROM).isZero();
    assertThat(PathsV1.TO).isEqualTo(1400);
    assertThat(PathsV1.FAMILY).isEqualTo("gen/paths-v1");
    Map<Integer, Integer> seeds = new TreeMap<>();
    for (PathsV1.Generated g : generated) {
      assertThat(g.form()).as("seed %d", g.seed()).isEqualTo((int) (g.seed() % 7));
      seeds.merge(g.form(), 1, Integer::sum);
    }
    assertThat(seeds).hasSize(7).allSatisfy((form, n) -> assertThat(n).as("form %d", form).isEqualTo(200));
  }

  @Test
  void sameSeedSameBytes() {
    for (long seed = PathsV1.TO - 1; seed >= PathsV1.FROM; seed--) {
      assertThat(PathsV1.generate(seed).block()).as("seed %d", seed).isEqualTo(generated.get((int) seed).block());
    }
  }

  @Test
  void eachBlockIsOneCaseOfTheFamily() {
    for (PathsV1.Generated g : generated) {
      DiffCase c = DiffCase.of("paths-v1.cases", CaseFormat.parse("paths-v1.cases", PathsV1.FAMILY, g.block().getBytes(UTF_8)).getFirst());
      assertThat(c.id()).isEqualTo("gen/paths-v1/" + g.seed());
      assertThat(c.args()).containsExactly("-c", g.filter());
      assertThat(c.stdin()).isEqualTo(g.stdin());
      assertThat(c.deviation()).isNull();
    }
  }

  @Test
  void eachFormHasItsShape() {
    for (PathsV1.Generated g : generated) {
      String f = g.filter();
      String as = "seed %d: %s";
      switch (g.form()) {
        case 0 -> assertThat(f).as(as, g.seed(), f).startsWith("[path(").endsWith(")]");
        case 1 -> assertThat(f).as(as, g.seed(), f).contains(" |= ");
        case 2 -> assertThat(f).as(as, g.seed(), f).contains(" = ");
        case 3 -> assertThat(f).as(as, g.seed(), f).containsPattern(" (\\+|-|\\*|//)= ");
        case 4 -> assertThat(f).as(as, g.seed(), f).startsWith("del(");
        case 6 -> assertThat(g.hazards()).as(as, g.seed(), f).hasSizeBetween(1, 2);
        default -> assertThat(g.hazards()).as(as, g.seed(), f).hasSizeLessThanOrEqualTo(1);
      }
      if (g.form() < 5) assertThat(g.hazards()).as(as, g.seed(), f).hasSize(1);
      if (g.form() == 0 || g.form() == 4) assertThat(g.rhs()).as(as, g.seed(), f).isEmpty();
    }
  }

  /** Each Hazard in at least 120 seeds, and each Hazard's filter holds its shape. */
  @Test
  void eachHazardIsInAtLeastOneHundredTwentySeeds() {
    for (PathsV1.Hazard h : PathsV1.Hazard.values()) {
      assertThat(count(g -> g.hazards().contains(h))).as(h.name()).isGreaterThanOrEqualTo(120);
    }
    for (PathsV1.Generated g : generated) {
      if (g.hazards().contains(PathsV1.Hazard.REPEATED)) assertThat(g.filter()).as("seed %d", g.seed()).matches("(?s).*\\((.+), \\1\\).*");
      if (g.hazards().contains(PathsV1.Hazard.OVERLAPPING_SLICES)) {
        assertThat(g.filter()).as("seed %d", g.seed()).containsPattern("\\(\\.\\[[0-9.]+:[0-9.]+], \\.\\[[0-9.]+:[0-9.]+]\\)");
      }
      if (g.hazards().contains(PathsV1.Hazard.ANCESTOR_FIRST)) assertThat(g.filter()).as("seed %d", g.seed()).matches("(?s).*\\((\\.[^ ,]+), \\(?\\1.*");
      if (g.hazards().contains(PathsV1.Hazard.DESCENDANT_FIRST)) {
        assertThat(g.filter()).as("seed %d", g.seed()).matches("(?s).*\\(\\(?(\\.[^ ,|]+)[^ ,]*.*, \\1\\).*");
      }
    }
  }

  /** Overlapping slices share an element: the second slice starts inside the first. */
  @Test
  void overlappingSlicesShareAnElement() {
    Pattern pair = Pattern.compile("\\(\\.\\[([0-9.]+):([0-9.]+)], \\.\\[([0-9.]+):([0-9.]+)]\\)");
    long seen = 0;
    for (PathsV1.Generated g : generated) {
      if (!g.hazards().contains(PathsV1.Hazard.OVERLAPPING_SLICES)) continue;
      Matcher m = pair.matcher(g.filter());
      assertThat(m.find()).as("seed %d", g.seed()).isTrue();
      long[] x = {floor(m.group(1)), ceil(m.group(2)), floor(m.group(3)), ceil(m.group(4))};
      assertThat(Math.max(x[0], x[2])).as("seed %d: %s", g.seed(), g.filter()).isLessThan(Math.min(x[1], x[3]));
      seen++;
    }
    assertThat(seen).isGreaterThanOrEqualTo(120);
  }

  private static long floor(String bound) {
    return (long) Math.floor(Double.parseDouble(bound));
  }

  private static long ceil(String bound) {
    return (long) Math.ceil(Double.parseDouble(bound));
  }

  @Test
  void rightSidesReturnTheirInputOrAPartOfIt() {
    assertThat(count(g -> g.rhs().contains(PathsV1.Rhs.INPUT))).isGreaterThanOrEqualTo(120);
    assertThat(count(g -> g.rhs().contains(PathsV1.Rhs.PART))).isGreaterThanOrEqualTo(200);
    assertThat(count(g -> g.filter().matches("(?s).*(\\|=|=|\\+=|-=|\\*=|//=) \\.($|[ )]).*"))).isGreaterThanOrEqualTo(120);
  }

  @Test
  void fractionalIndexesAreInAtLeastFourHundredFiftySeeds() {
    assertThat(count(g -> FRACTIONAL.matcher(g.filter()).find())).isGreaterThanOrEqualTo(450);
  }

  @Test
  void eachPathProductionIsInAtLeastFortySeeds() {
    Map<String, String> productions = new TreeMap<>();
    productions.put("select", "| select(");
    productions.put("if", "if ");
    productions.put("alternative", " // ");
    productions.put("first", "first(");
    productions.put("limit", "limit(");
    productions.put("optional", ")?");
    productions.put("recurse", "..");
    productions.put("getpath", "getpath(");
    productions.put("empty", "empty");
    productions.put("pipe", " | ");
    productions.put("comma", ", ");
    productions.forEach((name, text) -> assertThat(count(g -> g.filter().contains(text))).as(name).isGreaterThanOrEqualTo(40));
  }

  @Test
  void eachBuiltinOfFormFiveIsInAtLeastFiveSeeds() {
    List<String> builtins =
        List.of(
            "getpath(", "setpath(", "delpaths(", ") |= ", "pick(", "[paths]", "[paths(", "to_entries", "with_entries(", "map_values(", "walk(",
            "[tostream]", "fromstream(tostream)");
    for (String b : builtins) {
      assertThat(count(g -> g.form() == 5 && g.filter().contains(b))).as(b).isGreaterThanOrEqualTo(5);
    }
  }

  /** A filter holds only the closed list of names, never one that reaches a deviation, and only {@code $o}. */
  @Test
  void aFilterHoldsOnlyTheClosedNameList() {
    for (PathsV1.Generated g : generated) {
      Set<String> names = names(g.filter());
      assertThat(names).as("seed %d: %s", g.seed(), g.filter()).isSubsetOf(NAMES).doesNotContainAnyElementsOf(NEVER);
      assertThat(g.filter().replace("$o", "")).as("seed %d", g.seed()).doesNotContain("$").doesNotContain("?//");
      if (g.filter().contains(" as ")) assertThat(g.filter()).as("seed %d", g.seed()).startsWith(". as $o | (").endsWith(") | [$o, .]");
    }
  }

  /** Every number of a filter, an index or a slice bound among them, is within −2..7.5: no array grows past a handful of elements. */
  @Test
  void everyIndexIsSmall() {
    Pattern number = Pattern.compile("(?<![\\w.\"])-?\\d+(\\.\\d+)?");
    for (PathsV1.Generated g : generated) {
      Matcher m = number.matcher(STRING.matcher(g.filter()).replaceAll("\"\""));
      while (m.find()) assertThat(Double.parseDouble(m.group())).as("seed %d: %s", g.seed(), g.filter()).isBetween(-2.0, 7.5);
    }
  }

  @Test
  void documentsAreSmallCompactJsonOfTheirOwn() {
    Set<Character> starts = new HashSet<>();
    for (PathsV1.Generated g : generated) {
      String d = new String(g.stdin(), UTF_8);
      assertThat(g.stdin().length).as("seed %d", g.seed()).isLessThanOrEqualTo(256);
      assertThat(d).as("seed %d", g.seed()).endsWith("\n").doesNotContain(" ").doesNotContain("\n\n");
      starts.add(d.charAt(0));
    }
    assertThat(starts).contains('{', '[');
    assertThat(count(g -> new String(g.stdin(), UTF_8).startsWith("{"))).isGreaterThanOrEqualTo(500);
    assertThat(count(g -> new String(g.stdin(), UTF_8).startsWith("["))).isGreaterThanOrEqualTo(400);
  }
}
