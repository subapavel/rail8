package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.JqEngine;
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

/** The ownership-v1 Generator over its whole seed range, with the bounds of its freeze that need no recording. */
class OwnershipV1Test {

  /** Every test draws the range itself: PIT credits a static initializer to no test, so its mutants would live. */
  private final List<OwnershipV1.Generated> generated = all();

  private static List<OwnershipV1.Generated> all() {
    List<OwnershipV1.Generated> out = new ArrayList<>();
    for (long seed = OwnershipV1.FROM; seed < OwnershipV1.TO; seed++) out.add(OwnershipV1.generate(seed));
    return out;
  }

  /** Every name a filter may hold: the loops, the writes, the control flow, the value tests and the keys. */
  private static final Set<String> NAMES =
      Set.of(
          "reduce", "foreach", "as", "label", "break", "out", "first", "limit", "if", "then", "elif", "else", "end", "try", "catch",
          "error", "select", "empty", "setpath", "delpaths", "type", "length", "tostring", "range", "null", "true", "false", "a", "b",
          "c", "h", "p", "q", "s");

  /** The names a filter must never hold. */
  private static final Set<String> NEVER = Set.of("debug", "stderr", "input", "inputs", "path", "getpath", "env", "halt", "now");

  private static final Pattern STRING = Pattern.compile("\"[^\"]*\"");

  /** A name or a field name after a dot, not a variable. */
  private static final Pattern NAME = Pattern.compile("(?<![$\\w])[a-z_][a-z0-9_]*");

  private static Set<String> names(String filter) {
    Set<String> out = new HashSet<>();
    Matcher m = NAME.matcher(STRING.matcher(filter).replaceAll("\"\""));
    while (m.find()) out.add(m.group());
    return out;
  }

  private long count(Predicate<OwnershipV1.Generated> p) {
    return generated.stream().filter(p).count();
  }

  @Test
  void theSeedRangeIsTwoHundredSeedsPerForm() {
    assertThat(OwnershipV1.FROM).isZero();
    assertThat(OwnershipV1.TO).isEqualTo(1200);
    assertThat(OwnershipV1.FAMILY).isEqualTo("gen/ownership-v1");
    Map<Integer, Integer> seeds = new TreeMap<>();
    for (OwnershipV1.Generated g : generated) {
      assertThat(g.form()).as("seed %d", g.seed()).isEqualTo((int) (g.seed() % 6));
      seeds.merge(g.form(), 1, Integer::sum);
    }
    assertThat(seeds).hasSize(6).allSatisfy((form, n) -> assertThat(n).as("form %d", form).isEqualTo(200));
  }

  @Test
  void sameSeedSameBytes() {
    for (long seed = OwnershipV1.TO - 1; seed >= OwnershipV1.FROM; seed--) {
      assertThat(OwnershipV1.generate(seed).block()).as("seed %d", seed).isEqualTo(generated.get((int) seed).block());
    }
  }

  @Test
  void eachBlockIsOneCaseOfTheFamily() {
    for (OwnershipV1.Generated g : generated) {
      DiffCase c = DiffCase.of("ownership-v1.cases", CaseFormat.parse("ownership-v1.cases", OwnershipV1.FAMILY, g.block().getBytes(UTF_8)).getFirst());
      assertThat(c.id()).isEqualTo("gen/ownership-v1/" + g.seed());
      assertThat(c.args()).containsExactly("-c", g.filter());
      assertThat(c.stdin()).isEqualTo(g.stdin());
      assertThat(c.deviation()).isNull();
    }
  }

  @Test
  void eachFormHasItsShape() {
    for (OwnershipV1.Generated g : generated) {
      String f = g.filter();
      String as = "seed %d: %s";
      switch (g.form()) {
        case 0 -> assertThat(f).as(as, g.seed(), f).startsWith("reduce ");
        case 1 -> assertThat(f).as(as, g.seed(), f).startsWith("[foreach ").endsWith(")]");
        case 2 -> {
          assertThat(f).as(as, g.seed(), f).containsPattern("^(reduce|\\[foreach) ").containsPattern(" reduce .* as \\$y \\(");
          assertThat(g.hazards().contains(OwnershipV1.Hazard.NESTED)).as(as, g.seed(), f).isEqualTo(f.contains(" as $y (.; "));
        }
        case 3 -> assertThat(f).as(as, g.seed(), f).containsPattern(" (\\|=|=) ");
        case 4 -> assertThat(f).as(as, g.seed(), f).containsPattern("label \\$out|\\?//|limit\\(2; foreach|\\)\\? // \\(");
        default -> {
          assertThat(g.hazards()).as(as, g.seed(), f).contains(OwnershipV1.Hazard.INPUT);
          assertThat(f).as(as, g.seed(), f).containsPattern("\\(\\.; ");
        }
      }
      if (g.form() != 5) assertThat(g.hazards()).as(as, g.seed(), f).doesNotContain(OwnershipV1.Hazard.INPUT);
    }
  }

  /** G1: each Hazard in at least 60 seeds, and each Hazard's filter holds its shape. */
  @Test
  void eachHazardIsInAtLeastSixtySeeds() {
    for (OwnershipV1.Hazard h : OwnershipV1.Hazard.values()) {
      assertThat(count(g -> g.hazards().contains(h))).as(h.name()).isGreaterThanOrEqualTo(60);
    }
    Map<OwnershipV1.Hazard, Pattern> shapes = new TreeMap<>();
    shapes.put(OwnershipV1.Hazard.COMMA, Pattern.compile("\\), \\("));
    shapes.put(OwnershipV1.Hazard.BIND, Pattern.compile("\\. as \\$s \\| "));
    shapes.put(OwnershipV1.Hazard.ALT, Pattern.compile(" // "));
    shapes.put(OwnershipV1.Hazard.IF_MANY, Pattern.compile("if \\(.*, .*\\) then"));
    shapes.put(OwnershipV1.Hazard.TRY, Pattern.compile("try \\("));
    shapes.put(OwnershipV1.Hazard.LABEL, Pattern.compile("label \\$out \\||first\\(|limit\\(2; foreach"));
    shapes.put(OwnershipV1.Hazard.DESTRUCTURE, Pattern.compile("as \\[\\$[ax]] \\?// \\$[ax]"));
    shapes.put(OwnershipV1.Hazard.SLICE, Pattern.compile("\\[-?\\d*:-?\\d*]"));
    shapes.put(OwnershipV1.Hazard.ERROR, Pattern.compile("error"));
    shapes.put(OwnershipV1.Hazard.ALIAS, Pattern.compile("\\|= \\[\\., \\.]|\\|= \\{p: \\., q: \\.}|\\.h = \\.a"));
    shapes.put(OwnershipV1.Hazard.TRACKED, Pattern.compile("\\((\\.[a-z\\[\\]0-9.]+)\\S*, (\\.\\[0:1], )?\\1\\) \\|="));
    shapes.put(OwnershipV1.Hazard.MID_WALK, Pattern.compile("\\.\\[]\\? \\|= \\(if .* then (break \\$out|error\\(\"e\"\\)) else"));
    shapes.put(OwnershipV1.Hazard.NESTED, Pattern.compile("reduce .* as \\$y \\(\\.; "));
    shapes.put(OwnershipV1.Hazard.INPUT, Pattern.compile("as \\$x \\(\\.; "));
    for (OwnershipV1.Generated g : generated) {
      shapes.forEach((h, p) -> {
        if (g.hazards().contains(h)) assertThat(p.matcher(g.filter()).find()).as("%s in seed %d: %s", h, g.seed(), g.filter()).isTrue();
      });
    }
  }

  /** G2: {@code +}, {@code +=}, {@code setpath} and {@code delpaths} each on each State in at least 40 seeds. */
  @Test
  void eachWriteIsOnEachStateInAtLeastFortySeeds() {
    for (OwnershipV1.Op op : OwnershipV1.Op.values()) {
      for (OwnershipV1.State s : OwnershipV1.State.values()) {
        String w = op + " " + s;
        assertThat(count(g -> g.writes().contains(w))).as(w).isGreaterThanOrEqualTo(40);
      }
    }
    for (OwnershipV1.Generated g : generated) {
      String f = g.filter();
      if (g.writes().stream().anyMatch(w -> w.startsWith("PLUS_ASSIGN "))) assertThat(f).as("seed %d", g.seed()).contains(" += ");
      if (g.writes().stream().anyMatch(w -> w.startsWith("SETPATH "))) assertThat(f).as("seed %d", g.seed()).contains("setpath(");
      if (g.writes().stream().anyMatch(w -> w.startsWith("DELPATHS "))) assertThat(f).as("seed %d", g.seed()).contains("delpaths(");
    }
  }

  /**
   * A write is recorded under the State the body writes, not under the type of the leaf it changes: a seed's writes
   * name one State, and in Form 5, whose document is of the State's type, that State is the document's type.
   */
  @Test
  void eachWriteIsRecordedUnderTheStateItWrites() {
    for (OwnershipV1.Generated g : generated) {
      Set<String> states = new HashSet<>();
      for (String w : g.writes()) states.add(w.substring(w.indexOf(' ') + 1));
      assertThat(states).as("seed %d: %s", g.seed(), g.filter()).hasSizeLessThanOrEqualTo(1);
      if (g.form() == 5 && !states.isEmpty()) {
        String type =
            switch (g.stdin()[0]) {
              case '[' -> "ARRAY";
              case '{' -> "OBJECT";
              default -> "STRING";
            };
        assertThat(states).as("seed %d: %s", g.seed(), g.filter()).containsExactly(type);
      }
    }
  }

  /** G3: a filter holds only the closed list of names, and only the variables the Generator binds. */
  @Test
  void aFilterHoldsOnlyTheClosedNameList() {
    for (OwnershipV1.Generated g : generated) {
      Set<String> names = names(g.filter());
      assertThat(names).as("seed %d: %s", g.seed(), g.filter()).isSubsetOf(NAMES).doesNotContainAnyElementsOf(NEVER);
      assertThat(g.filter().replaceAll("\\$(x|y|s|p|a|q|in|r|out)\\b", "")).as("seed %d", g.seed()).doesNotContain("$");
    }
  }

  /**
   * G3: every {@code break $out} sits inside its own {@code label $out}, with no {@code try} or {@code ?} between
   * them, and no {@code ?//} sits where a break can reach it.
   */
  @Test
  void noBreakReachesAnAltPatternOrACatch() {
    long breaks = 0;
    for (OwnershipV1.Generated g : generated) {
      List<String> faults = BreakScan.faults(g.filter());
      assertThat(faults).as("seed %d: %s", g.seed(), g.filter()).isEmpty();
      if (g.filter().contains("break $out")) breaks++;
    }
    assertThat(breaks).isGreaterThanOrEqualTo(100);
  }

  /** The scan itself: it finds each kind of fault. */
  @Test
  void theBreakScanFindsEachFault() {
    assertThat(BreakScan.faults("label $out | (1 | ., break $out)")).isEmpty();
    assertThat(BreakScan.faults("break $out")).containsExactly("a break outside its label at 0");
    assertThat(BreakScan.faults("label $out | try (break $out) catch .")).containsExactly("a try between a label and its break at 13");
    assertThat(BreakScan.faults("label $out | (.[]? |= (break $out))? // 1")).containsExactly("a ? between a label and its break at 13");
    assertThat(BreakScan.faults(".a |= (. as [$a] ?// $a | $a)")).containsExactly("a ?// in an update's right side at 17");
    assertThat(BreakScan.faults(".a |= reduce (. as [$a] ?// $a | $a) as $x (.; .)")).containsExactly("a ?// in an update's right side at 24");
    assertThat(BreakScan.faults("label $out | ((. as [$a] ?// $a | 1 | ., break $out), (. as [$a] ?// $a | $a))"))
        .containsExactly("a ?// between a label and its break at 25");
    assertThat(BreakScan.faults("first((. as [$a] ?// $a | $a), (. as [$a] ?// $a | $a))"))
        .containsExactly("a ?// in first or limit at 17", "a ?// in first or limit at 42");
    assertThat(BreakScan.faults("[limit(2; foreach (1, 2) as $x (0; . as [$a] ?// $a | $a; .))]")).containsExactly("a ?// in first or limit at 45");
    assertThat(BreakScan.faults(".a |= 1 | . as [$a] ?// $a | $a")).isEmpty();
    assertThat(BreakScan.faults("(.[0:1] |= . + [1] | . as [$a] ?// $a | $a)")).isEmpty();
    assertThat(BreakScan.faults("label $out | ((1 | ., break $out), (. as [$a] ?// $a | $a))")).isEmpty();
    assertThat(BreakScan.faults("reduce .[] as [$x] ?// $x (0; .a |= 1)")).isEmpty();
  }

  /** G4: every document is compact JSON of at most 128 bytes, LF-terminated. */
  @Test
  void documentsAreSmallCompactJsonOfTheirOwn() {
    for (OwnershipV1.Generated g : generated) {
      String d = new String(g.stdin(), UTF_8);
      assertThat(g.stdin().length).as("seed %d", g.seed()).isLessThanOrEqualTo(128);
      assertThat(d).as("seed %d", g.seed()).endsWith("\n").doesNotContain(" ").doesNotContain("\n\n");
      Scan.of(g.stdin());
      char first = d.charAt(0);
      if (g.form() != 5) assertThat(first).as("seed %d", g.seed()).isEqualTo('[');
    }
    assertThat(count(g -> g.form() == 5 && new String(g.stdin(), UTF_8).startsWith("{"))).isGreaterThanOrEqualTo(40);
    assertThat(count(g -> g.form() == 5 && new String(g.stdin(), UTF_8).startsWith("\""))).isGreaterThanOrEqualTo(20);
  }

  /**
   * G5: the net reaches licensed code. Under the optimised compile at least 250 seeds hold a SOLE site or Update, 25
   * an INHERITS loop and 40 an Update whose right side is licensed.
   */
  @Test
  void theNetReachesLicensedCode() {
    JqEngine engine = JqEngine.builder().build();
    long sole = 0;
    long inherits = 0;
    long rhs = 0;
    for (OwnershipV1.Generated g : generated) {
      String explain = engine.compile(g.filter()).explain();
      if (explain.contains(" own=SOLE@")) sole++;
      if (explain.contains(" own=INHERITS@")) inherits++;
      if (explain.contains(" rhs=SOLE")) rhs++;
    }
    assertThat(sole).as("seeds with a SOLE site or Update").isGreaterThanOrEqualTo(250);
    assertThat(inherits).as("seeds with an INHERITS loop").isGreaterThanOrEqualTo(25);
    assertThat(rhs).as("seeds with an rhs=SOLE Update").isGreaterThanOrEqualTo(40);
  }

  /**
   * An independent reading of a filter's breaks and {@code ?//} patterns: it pairs each
   * {@code break $out} with the innermost {@code label $out} whose scope holds it, and gives each shape the class
   * excludes.
   */
  static final class BreakScan {

    private BreakScan() {}

    /** The faults of {@code f}, each as a reason and the offset it was found at. */
    static List<String> faults(String f) {
      List<String> out = new ArrayList<>();
      int[] close = closers(f);
      for (int at = f.indexOf("break $out"); at >= 0; at = f.indexOf("break $out", at + 1)) {
        int label = labelOf(f, close, at);
        if (label < 0) {
          out.add("a break outside its label at " + at);
          continue;
        }
        for (int t = f.indexOf("try (", label); t >= 0 && t < at; t = f.indexOf("try (", t + 1)) {
          if (close[t + 4] > at) out.add("a try between a label and its break at " + t);
        }
        for (int o = label; o < at; o++) {
          if (f.charAt(o) == '(' && close[o] > at && close[o] + 1 < f.length() && f.charAt(close[o] + 1) == '?') {
            out.add("a ? between a label and its break at " + o);
          }
        }
      }
      for (int at = f.indexOf("?//"); at >= 0; at = f.indexOf("?//", at + 1)) {
        if (inUpdateRhs(f, close, at)) out.add("a ?// in an update's right side at " + at);
        for (int l = f.indexOf("label $out", 0); l >= 0 && l < at; l = f.indexOf("label $out", l + 1)) {
          int end = scopeEnd(f, close, l);
          int lastBreak = f.lastIndexOf("break $out", end);
          if (lastBreak > at && labelOf(f, close, lastBreak) == l) out.add("a ?// between a label and its break at " + at);
        }
        for (String head : List.of("first(", "limit(2; ")) {
          for (int h = f.indexOf(head); h >= 0 && h < at; h = f.indexOf(head, h + 1)) {
            int open = h + head.indexOf('(');
            if (at < close[open]) out.add("a ?// in first or limit at " + at);
          }
        }
      }
      return out;
    }

    /** For each {@code (} or {@code [}, the offset of its partner; strings hold no brackets in these filters. */
    private static int[] closers(String f) {
      int[] close = new int[f.length()];
      java.util.ArrayDeque<Integer> open = new java.util.ArrayDeque<>();
      boolean string = false;
      for (int i = 0; i < f.length(); i++) {
        char c = f.charAt(i);
        if (c == '"') string = !string;
        if (string) continue;
        if (c == '(' || c == '[' || c == '{') open.push(i);
        if (c == ')' || c == ']' || c == '}') close[open.pop()] = i;
      }
      return close;
    }

    /**
     * The end of an update's right side that starts at {@code start} with no bracket: the first {@code |}, {@code ,} or
     * {@code //} outside the brackets it opens, which bind looser than {@code |=}, or the end of its group.
     */
    private static int termEnd(String f, int[] close, int start) {
      int end = groupEnd(close, start, f.length());
      for (int i = start; i < end; i++) {
        char c = f.charAt(i);
        if (c == '(' || c == '[' || c == '{') {
          i = close[i];
        } else if (f.startsWith(" | ", i) || f.startsWith(", ", i) || f.startsWith(" // ", i)) {
          return i;
        }
      }
      return end;
    }

    /** The end of the innermost group that holds {@code at}, or the filter's length. */
    private static int groupEnd(int[] close, int at, int length) {
      int end = length;
      for (int o = 0; o < at; o++) {
        if (close[o] > at && close[o] < end) end = close[o];
      }
      return end;
    }

    /** A label's scope: from the label to the end of its group, its pipe being the loosest operator. */
    private static int scopeEnd(String f, int[] close, int label) {
      return groupEnd(close, label, f.length());
    }

    /** The innermost {@code label $out} whose scope holds {@code at}, or -1. */
    private static int labelOf(String f, int[] close, int at) {
      int best = -1;
      for (int l = f.indexOf("label $out"); l >= 0 && l < at; l = f.indexOf("label $out", l + 1)) {
        if (scopeEnd(f, close, l) >= at) best = l;
      }
      return best;
    }

    /**
     * Whether {@code at} is in the right side of an {@code |=}: the right side is the group that follows it, or, when
     * no bracket follows, the term up to the end of the group that holds the operator.
     */
    private static boolean inUpdateRhs(String f, int[] close, int at) {
      for (int u = f.indexOf(" |= "); u >= 0 && u < at; u = f.indexOf(" |= ", u + 1)) {
        int start = u + 4;
        char c = f.charAt(start);
        int end = c == '(' || c == '[' || c == '{' ? close[start] : termEnd(f, close, start);
        if (at < end) return true;
      }
      return false;
    }
  }
}
