package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.rail8.jq.oracle.diff.CaseFormat;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The {@code ownership-v1} Generator: a function from a Seed to one differential case, {@code gen/ownership-v1/<seed>},
 * that runs a reduce, a foreach or an update under {@code -c} on one small strict JSON document of its own. Like {@link
 * PathsV1} it uses only the JDK and {@link SplitMix64}, with the seed as the state and integer draws only. It is frozen
 * at the first merge of {@code diff/gen/ownership-v1.rec}: a change to any output byte makes it {@code ownership-v2}.
 *
 * <p>Its bodies write the loop's state with {@code +}, {@code +=}, {@code setpath} and {@code delpaths} on arrays,
 * objects and strings, and hold the state, or a part of it, where a write in place would show: twice through a comma, a
 * variable, an alternative, a condition of many results, a {@code try} whose error carries the state, a {@code label}
 * whose break leaves a write behind, a {@code ?//} pattern that runs its body again, a slice, a right side that keeps
 * its old leaf twice, a TRACKED left side with a descendant before its ancestor, and a foreach extract that emits only
 * on a condition. Each Hazard a seed draws is recorded with it. The State is the type the body writes: array, object or
 * string.
 *
 * <table>
 *   <caption>ownership-v1</caption>
 *   <tr><th>parameter</th><th>value</th></tr>
 *   <tr><td>seeds</td><td>[0, {@value #TO}), {@value #PER_FORM} per Form</td></tr>
 *   <tr><td>Form</td><td>{@code seed % }{@value #FORMS}: 0 {@code reduce S as $x (I; B)}; 1 {@code [foreach S as $x (I;
 *       B; E)]} 4, {@code [foreach S as $x (I; B)]} 1; 2 a nested reduce, below; 3 an update, below; 4 control around
 *       the loop, below; 5 the loop on the input itself, below</td></tr>
 *   <tr><td>State</td><td>array 5, object 4, string 2; Form 3 array or object 1 1; Form 5 the document's type</td></tr>
 *   <tr><td>S</td><td>{@code .[]?} 4, {@code (1, 2, 3)} 2, {@code (1, 2)} 1, {@code ("a", "b")} 1, {@code range(3)}
 *       1</td></tr>
 *   <tr><td>I</td><td>array: {@code []} 2, {@code [0]} 1, {@code [[0], [1]]} 2, {@code [[], {"a": []}]} 1, {@code
 *       [.[]?]} 1; object: {@code {}} 2, {@code {"a": []}} 2, {@code {"a": [0], "b": {"c": [1]}, "s": "x"}} 2, {@code
 *       {"a": .}} 1; string: {@code ""} 2, {@code "a"} 1</td></tr>
 *   <tr><td>B</td><td>a body of one unit 3 or two units joined by a pipe 2</td></tr>
 *   <tr><td>unit</td><td>a write W 4, or a Hazard: COMMA {@code (W), (W)} 2; BIND {@code . as $s | W | C($s)} 2; PART
 *       {@code P as $p | W | C($p)} 2; ALT {@code ((W) | select(T)) // (W)} 1 or {@code (W) // .} 1; IF_MANY {@code
 *       if (T, T) then W else W end} 1; IF {@code if T then W else W end} 1; TRY {@code try (W | X) catch H} 2;
 *       LABEL {@code label $out | ((W | if T then ., break $out else empty end), (W))} 1 or {@code first((W |
 *       select(T)), (W))} 1; DESTRUCTURE {@code . as [$a] ?// $a | W | C($a)} 1 or the same with {@code if ($a | type)
 *       == "number" then error else C($a) end} after W 1; ALIAS 1; TRACKED 1; MID_WALK 1. A W inside a Hazard is
 *       itself a unit with 20 % at depth 0</td></tr>
 *   <tr><td>W</td><td>array: {@code . + [$x]} 4, {@code . + [L]} 1, {@code . += [$x]} 1, {@code .[0] += [$x]} 1,
 *       {@code setpath([i]; $x)} i in 0..2 1, {@code delpaths([[i]])} i in 0..1 1, {@code .[i] = $x} 1, {@code .[1:] +
 *       [$x]} 1, {@code .[0:1] |= . + [$x]} 1; object: {@code .a += [$x]} 3, {@code . + {b: $x}} 1, {@code . +
 *       {($x | tostring): 1}} 1, {@code .[$x | tostring] = $x} 1, {@code setpath(["a", 0]; $x)} 1, {@code
 *       setpath(["b"]; $x)} 1, {@code delpaths([["a"]])} 1, {@code delpaths([["a", 0]])} 1, {@code .s += ($x |
 *       tostring)} 1, {@code .b |= Y} 1; string: {@code . + ($x | tostring)} 2, {@code . + "a"} 1, {@code . += "b"} 1,
 *       {@code . += ($x | tostring)} 1,
 *       {@code .[1:] + ($x | tostring)} 1, {@code setpath([]; . + "c")} 1, {@code delpaths([[]])} 1. {@code $x} is
 *       the loop's variable ({@code $y} in an inner loop)</td></tr>
 *   <tr><td>C(v)</td><td>array {@code . + [v]}, object {@code . + {h: v}}, string {@code . + (v | tostring)}</td></tr>
 *   <tr><td>Y</td><td>{@code (if type == "array" then . + [$x] elif type == "object" then . + {h: $x} elif type ==
 *       "string" then . + ($x | tostring) else [.] end)}: a right side for a leaf of any type</td></tr>
 *   <tr><td>P</td><td>array {@code .[0]} 2, {@code .[-1]} 1, {@code .[1:]} 2, {@code first(.[]?)} 1; object {@code .a}
 *       2, {@code .b} 1, {@code .b.c} 1; string {@code .[0:1]} 1, {@code .[1:]} 1; each slice also SLICE</td></tr>
 *   <tr><td>T</td><td>{@code length > 1}, {@code length > 2}, {@code . == null}, {@code type == "array"}, {@code $x ==
 *       1}, {@code true}, {@code false}, {@code ($x | type) == "number"}</td></tr>
 *   <tr><td>X, H</td><td>X: {@code error} 2, {@code error(.)} 1, {@code if T then error else . end} 2, {@code if (. as
 *       $q | $q | error) then . else . end} 1; H: {@code .} 2, {@code C(.)} 1, a W 1</td></tr>
 *   <tr><td>ALIAS</td><td>array: {@code .[0] |= [., .] | .[0][0] |= Y}, {@code .[0] |= {p: ., q: .} | .[0].p |=
 *       Y}; object: {@code .a |= [., .] | .a[0] |= Y}, {@code .h = .a | .a |= Y}; string: a BIND instead</td></tr>
 *   <tr><td>TRACKED</td><td>array: {@code (.[0][0], .[0]) |= Y}, {@code (.[0][0], .[0:1], .[0][0]) |= Y}; object:
 *       {@code (.a[0], .a) |= Y}, {@code (.b.c, .b) |= Y}; string: a W instead</td></tr>
 *   <tr><td>MID_WALK</td><td>{@code (label $out | .[]? |= (if T then break $out else Y end)) // (W)} 1, {@code (.[]?
 *       |= (if T then error("e") else Y end))? // (W)} 1; string: a W instead</td></tr>
 *   <tr><td>E</td><td>{@code .} 2, {@code if T then . else empty end} 3, {@code select(T)} 2, a key: array {@code
 *       .[0]}, object {@code .a}, string {@code .[0:1]} 2, {@code [., .]} 1, {@code length} 1</td></tr>
 *   <tr><td>Form 2</td><td>{@code reduce S as $x (I; N)} 4 or {@code [foreach S as $x (I; N; E)]} 1, N: {@code reduce
 *       S2 as $y (J; B)} 3, {@code B | reduce S2 as $y (J; B)} 1, {@code reduce S2 as $y (J; B) | B} 1 (the outer B
 *       with {@code $x}, the inner with {@code $y}); S2: {@code (1, 2)} 2, {@code $x} 1, {@code limit(2; .[]?)} 2, {@code
 *       ($x | .[]?)} 1; J: {@code .} 4, I 1; the inner body a W 1, a B 1</td></tr>
 *   <tr><td>Form 3</td><td>on I3, array {@code [[0], {"c": [1]}, "x"]} or object {@code {"a": [0], "b": {"c": [1]},
 *       "s": "x"}}: {@code reduce S as $x (I3; U)} 3, {@code I3 | K |= reduce S3 as $x (.; B)} 1, {@code I3 | K |=
 *       [foreach S3 as $x (.; B; E)]} 1, with K a key of I3 and B written for its leaf; S3: {@code (1, 2, 3)} 1,
 *       {@code .[]?} 1. U: {@code K |= (B)} 3, {@code .[]? |= Y} 1, {@code (.[]? | select(type == "array")) |= (B)} 1,
 *       TRACKED 1, ALIAS 1, {@code K = $x} 1</td></tr>
 *   <tr><td>Form 4</td><td>{@code [label $out | foreach S as $x (I; B; if T then ., break $out else E end)]} 2, {@code
 *       reduce S as [$x] ?// $x (I; B | if ($x | type) == "number" then error else . end)} 2, {@code reduce S as $x (I;
 *       M)} with M a MID_WALK and the State array or object 1 1, {@code [limit(2; foreach S as $x (I; B; E))]} 1</td></tr>
 *   <tr><td>Form 5</td><td>with S5 {@code .[]?} 3, {@code (1, 2)} 1, {@code range(3)} 1: {@code . as $in | reduce S5 as
 *       $x (.; B) | [$in, .]} 2, {@code [(reduce S5 as $x (.; B)), .]} 2, {@code [(foreach S5 as $x (.; B; E)), .]} 1,
 *       {@code (reduce S5 as $x (.; B)) as $r | [., $r]} 1</td></tr>
 *   <tr><td>L</td><td>{@code 0 1 "a" null [1] {"a":1}}</td></tr>
 *   <tr><td>documents</td><td>Forms 0–4: an array of 1–4 elements, empty with 10 %, each a number of {@code 0 1 2 3}
 *       30, a string {@code "a"} or {@code "x"} 15, {@code [n]} 15, {@code {"a":n}} 10, null 5, true 3, n in 0..3;
 *       Form 5: of the State's type, that array, an object {@code {"a":A,"b":{"c":A},"s":"x"}} with each key kept with
 *       75 % and A that array, or a string {@code "ab"} or {@code "x"}; compact, LF-terminated</td></tr>
 *   <tr><td>excluded</td><td>{@code debug}, {@code stderr}, {@code input}, {@code $__loc__}, {@code path}, {@code
 *       getpath}, environment and math builtins; a left side holds only navigation, a comma and {@code select}; a
 *       {@code break} is always inside its own {@code label}, with no {@code try} or {@code ?} between them; no {@code
 *       ?//} where a break can reach it: in an update's right side, between a label and its break, in the argument of
 *       {@code first} or {@code limit}, or in the body of a foreach whose extract breaks</td></tr>
 *   <tr><td>printing</td><td>every compound unit, operand and right side in parentheses</td></tr>
 * </table>
 */
public final class OwnershipV1 {

  /** The Generator's name: the family is {@code gen/ownership-v1}. */
  public static final String NAME = "ownership-v1";

  public static final String FAMILY = "gen/" + NAME;

  public static final int FORMS = 6;

  public static final int PER_FORM = 200;

  /** The recorded seed range, [{@value #FROM}, {@value #TO}). */
  public static final long FROM = 0;

  public static final long TO = (long) FORMS * PER_FORM;

  /** The percentage of W inside a Hazard that is itself a unit. */
  private static final int NEST = 20;

  /** The type a body writes. */
  public enum State {
    ARRAY,
    OBJECT,
    STRING
  }

  /** What a seed holds that a write in place could break. */
  public enum Hazard {
    COMMA,
    BIND,
    /** A variable that holds a part of the state. */
    PART,
    ALT,
    IF_MANY,
    IF,
    TRY,
    LABEL,
    DESTRUCTURE,
    SLICE,
    /** An {@code error} whose payload is the state or a part of it. */
    ERROR,
    /** A right side that keeps its old leaf twice, or an ASSIGN of one part to another. */
    ALIAS,
    /** A TRACKED left side with a descendant before its ancestor. */
    TRACKED,
    /** A break or an error in the middle of a walking update. */
    MID_WALK,
    /** A foreach extract that emits only on a condition, or a part of the state. */
    EXTRACT,
    /** A reduce inside a loop's body that starts from the state. */
    NESTED,
    /** The loop starts from the input, which the program still holds. */
    INPUT
  }

  /** A write of a State: the operation and the type it writes. */
  public enum Op {
    PLUS,
    PLUS_ASSIGN,
    SETPATH,
    DELPATHS
  }

  /**
   * One generated case.
   *
   * @param seed the seed it was generated from
   * @param form the Form, {@code seed % }{@value #FORMS}
   * @param hazards the Hazards drawn
   * @param writes each drawn write, as {@code <Op> <State>}
   * @param filter the filter, run with {@code -c}
   * @param stdin the document
   */
  public record Generated(long seed, int form, Set<Hazard> hazards, Set<String> writes, String filter, byte[] stdin) {
    public Generated {
      hazards = Set.copyOf(hazards);
      writes = Set.copyOf(writes);
    }

    /** The case block, LF-terminated: {@code case}, {@code arg -c}, {@code filter}, {@code stdin}, {@code end}. */
    public String block() {
      return "case " + FAMILY + '/' + seed + "\narg -c\nfilter " + CaseFormat.escape(filter.getBytes(UTF_8)) + "\nstdin " + CaseFormat.escape(stdin)
          + "\nend\n";
    }
  }

  private OwnershipV1() {}

  /**
   * The text of {@code diff/gen/ownership-v1.cases} for the seeds [{@code from}, {@code to}): a header naming the
   * Generator, one {@code # dropped <seed> <reason>} line per Dropped seed, then the block of every other seed, each
   * after a blank line.
   *
   * @param dropped the reason ({@code rc3} or {@code timeout}) by Dropped seed, in seed order
   */
  public static String file(long from, long to, Map<Long, String> dropped) {
    StringBuilder b = new StringBuilder();
    b.append("# Generated cases of ownership-v1, seeds [").append(from).append(", ").append(to).append("): ");
    b.append("oracle/src/main/java/dev/rail8/jq/oracle/gen/OwnershipV1.java.\n");
    b.append("# Written with ownership-v1.rec by scripts/oracle-record.sh --generate ownership-v1 ").append(from).append(' ').append(to);
    b.append(", never by hand; a seed that hits a deviation keeps its block and gains deviation and engine-* lines.\n");
    for (Map.Entry<Long, String> d : dropped.entrySet()) b.append("# dropped ").append(d.getKey()).append(' ').append(d.getValue()).append('\n');
    for (long seed = from; seed < to; seed++) {
      if (!dropped.containsKey(seed)) b.append('\n').append(generate(seed).block());
    }
    return b.toString();
  }

  /** The case of one seed, {@code seed >= 0}. */
  public static Generated generate(long seed) {
    Draw d = new Draw(new SplitMix64(seed));
    int form = (int) (seed % FORMS);
    String filter;
    byte[] stdin;
    if (form == 5) {
      State s = d.state();
      stdin = d.document(s);
      filter = d.input(s);
    } else {
      stdin = d.document(State.ARRAY);
      filter =
          switch (form) {
            case 0 -> d.reduce();
            case 1 -> d.foreach();
            case 2 -> d.nested();
            case 3 -> d.update();
            default -> d.control();
          };
    }
    return new Generated(seed, form, d.hazards, d.writes, filter, stdin);
  }

  /** The draws of one seed: the PRNG, and the Hazards and writes drawn so far. */
  private static final class Draw {
    private final SplitMix64 r;
    final Set<Hazard> hazards = EnumSet.noneOf(Hazard.class);
    final Set<String> writes = new TreeSet<>();

    /**
     * Above 0 while drawing where a break can reach: an update's right side (jq's {@code _modify} breaks out of it),
     * between a label and its break, the argument of {@code first} or {@code limit}, and the body of a foreach whose
     * extract breaks. No {@code ?//} is drawn there,
     * since jq's {@code ?//} catches a break and the engine's does not.
     */
    private int breakable;

    Draw(SplitMix64 r) {
      this.r = r;
    }

    State state() {
      return State.values()[pick(5, 4, 2)];
    }

    /** Form 0. */
    String reduce() {
      State s = state();
      return "reduce " + source() + " as $x (" + init(s) + "; " + body(s, "$x") + ")";
    }

    /** Form 1. */
    String foreach() {
      State s = state();
      String head = "foreach " + source() + " as $x (" + init(s) + "; " + body(s, "$x");
      return r.below(5) == 0 ? "[" + head + ")]" : "[" + head + "; " + extract(s, "$x") + ")]";
    }

    /** Form 2: a reduce inside the loop's body. */
    String nested() {
      State s = state();
      String source2 =
          switch (pick(2, 1, 2, 1)) {
            case 0 -> "(1, 2)";
            case 1 -> "$x";
            case 2 -> {
              hazards.add(Hazard.PART);
              yield "limit(2; .[]?)";
            }
            default -> "($x | .[]?)";
          };
      String from = r.below(5) == 0 ? init(s) : ".";
      if (from.equals(".")) hazards.add(Hazard.NESTED);
      String inner = "reduce " + source2 + " as $y (" + from + "; " + (r.below(2) == 0 ? write(s, "$y") : body(s, "$y")) + ")";
      String n =
          switch (pick(3, 1, 1)) {
            case 0 -> inner;
            case 1 -> body(s, "$x") + " | " + inner;
            default -> inner + " | " + body(s, "$x");
          };
      String source = source();
      String i = init(s);
      if (r.below(5) == 0) return "[foreach " + source + " as $x (" + i + "; " + n + "; " + extract(s, "$x") + ")]";
      return "reduce " + source + " as $x (" + i + "; " + n + ")";
    }

    /** Form 3: an update in the loop's body, or a loop in an update's right side. */
    String update() {
      boolean array = r.below(2) == 0;
      String i3 = array ? "[[0], {\"c\": [1]}, \"x\"]" : "{\"a\": [0], \"b\": {\"c\": [1]}, \"s\": \"x\"}";
      State s = array ? State.ARRAY : State.OBJECT;
      int which = pick(3, 1, 1);
      if (which > 0) {
        Key k = key(array);
        String s3 = r.below(2) == 0 ? "(1, 2, 3)" : ".[]?";
        if (s3.equals(".[]?")) hazards.add(Hazard.PART);
        breakable++;
        String loop =
            which == 1
                ? "reduce " + s3 + " as $x (.; " + body(k.leaf(), "$x") + ")"
                : "[foreach " + s3 + " as $x (.; " + body(k.leaf(), "$x") + "; " + extract(k.leaf(), "$x") + ")]";
        breakable--;
        return i3 + " | " + k.text() + " |= " + loop;
      }
      breakable++;
      String u =
          switch (pick(3, 1, 1, 1, 1, 1)) {
            case 0 -> {
              Key k = key(array);
              yield k.text() + " |= (" + body(k.leaf(), "$x") + ")";
            }
            case 1 -> ".[]? |= " + typed("$x");
            case 2 -> "(.[]? | select(type == \"array\")) |= (" + body(State.ARRAY, "$x") + ")";
            case 3 -> tracked(s, "$x");
            case 4 -> alias(s, "$x");
            default -> key(array).text() + " = $x";
          };
      breakable--;
      return "reduce " + source() + " as $x (" + i3 + "; " + u + ")";
    }

    /** A key of Form 3's I3, with the type of its leaf. */
    private record Key(String text, State leaf) {}

    private Key key(boolean array) {
      if (array) {
        return switch (pick(2, 1, 1, 1)) {
          case 0 -> new Key(".[0]", State.ARRAY);
          case 1 -> new Key(".[1]", State.OBJECT);
          case 2 -> new Key(".[2]", State.STRING);
          default -> new Key(".[1].c", State.ARRAY);
        };
      }
      return switch (pick(2, 1, 1, 1)) {
        case 0 -> new Key(".a", State.ARRAY);
        case 1 -> new Key(".b", State.OBJECT);
        case 2 -> new Key(".s", State.STRING);
        default -> new Key(".b.c", State.ARRAY);
      };
    }

    /** Form 4: a label, a {@code ?//} pattern or a break around or in the loop. */
    String control() {
      int which = pick(2, 2, 1, 1);
      State s = which == 2 ? State.values()[r.below(2)] : state();
      return switch (which) {
        case 0 -> {
          hazards.add(Hazard.LABEL);
          breakable++;
          String head = "foreach " + source() + " as $x (" + init(s) + "; " + body(s, "$x");
          breakable--;
          yield "[label $out | " + head + "; if " + test("$x") + " then ., break $out else " + extract(s, "$x") + " end)]";
        }
        case 1 -> {
          hazards.add(Hazard.DESTRUCTURE);
          String head = "reduce " + source() + " as [$x] ?// $x (" + init(s) + "; ";
          yield head + body(s, "$x") + " | if ($x | type) == \"number\" then error else . end)";
        }
        case 2 -> "reduce " + source() + " as $x (" + init(s) + "; " + midWalk(s, "$x") + ")";
        default -> {
          hazards.add(Hazard.LABEL);
          breakable++;
          String head = "[limit(2; foreach " + source() + " as $x (" + init(s) + "; " + body(s, "$x");
          breakable--;
          yield head + "; " + extract(s, "$x") + "))]";
        }
      };
    }

    /** Form 5: the loop starts from the input, which the program still holds. */
    String input(State s) {
      hazards.add(Hazard.INPUT);
      String source =
          switch (pick(3, 1, 1)) {
            case 0 -> {
              hazards.add(Hazard.PART);
              yield ".[]?";
            }
            case 1 -> "(1, 2)";
            default -> "range(3)";
          };
      return switch (pick(2, 2, 1, 1)) {
        case 0 -> ". as $in | reduce " + source + " as $x (.; " + body(s, "$x") + ") | [$in, .]";
        case 1 -> "[(reduce " + source + " as $x (.; " + body(s, "$x") + ")), .]";
        case 2 -> "[(foreach " + source + " as $x (.; " + body(s, "$x") + "; " + extract(s, "$x") + ")), .]";
        default -> "(reduce " + source + " as $x (.; " + body(s, "$x") + ")) as $r | [., $r]";
      };
    }

    private String source() {
      return switch (pick(4, 2, 1, 1, 1)) {
        case 0 -> ".[]?";
        case 1 -> "(1, 2, 3)";
        case 2 -> "(1, 2)";
        case 3 -> "(\"a\", \"b\")";
        default -> "range(3)";
      };
    }

    private String init(State s) {
      return switch (s) {
        case ARRAY -> List.of("[]", "[0]", "[[0], [1]]", "[[], {\"a\": []}]", "[.[]?]").get(pick(2, 1, 2, 1, 1));
        case OBJECT -> List.of("{}", "{\"a\": []}", "{\"a\": [0], \"b\": {\"c\": [1]}, \"s\": \"x\"}", "{\"a\": .}").get(pick(2, 2, 2, 1));
        case STRING -> r.below(3) == 0 ? "\"a\"" : "\"\"";
      };
    }

    /** A body B: one unit, or two joined by a pipe. */
    String body(State s, String x) {
      if (pick(3, 2) == 0) return unit(s, x, 0);
      return unit(s, x, 0) + " | " + unit(s, x, 0);
    }

    /** A W inside a Hazard: a write, or with {@value #NEST} % a unit of its own at depth 1. */
    private String inner(State s, String x, int depth) {
      if (depth == 0 && r.below(100) < NEST) return "(" + unit(s, x, depth + 1) + ")";
      return "(" + write(s, x) + ")";
    }

    /** A unit: a write, or a Hazard around one. */
    String unit(State s, String x, int depth) {
      int i = pick(4, 2, 2, 2, 2, 1, 1, 2, 2, breakable > 0 ? 0 : 2, 1, 1, 1);
      return switch (i) {
        case 0 -> write(s, x);
        case 1 -> {
          hazards.add(Hazard.COMMA);
          yield inner(s, x, depth) + ", " + inner(s, x, depth);
        }
        case 2 -> bind(s, x, depth);
        case 3 -> {
          hazards.add(Hazard.PART);
          String p = part(s);
          yield p + " as $p | " + inner(s, x, depth) + " | " + combine(s, "$p");
        }
        case 4 -> {
          hazards.add(Hazard.ALT);
          if (r.below(2) == 0) yield "(" + inner(s, x, depth) + " | select(" + test(x) + ")) // " + inner(s, x, depth);
          yield inner(s, x, depth) + " // .";
        }
        case 5 -> {
          hazards.add(Hazard.IF_MANY);
          String t = "(" + test(x) + ", " + test(x) + ")";
          yield "if " + t + " then " + inner(s, x, depth) + " else " + inner(s, x, depth) + " end";
        }
        case 6 -> {
          hazards.add(Hazard.IF);
          yield "if " + test(x) + " then " + inner(s, x, depth) + " else " + inner(s, x, depth) + " end";
        }
        case 7 -> tryUnit(s, x, depth);
        case 8 -> {
          hazards.add(Hazard.LABEL);
          breakable++;
          String w = inner(s, x, depth);
          if (r.below(2) == 0) {
            breakable--;
            yield "label $out | ((" + w + " | if " + test(x) + " then ., break $out else empty end), " + inner(s, x, depth) + ")";
          }
          String rest = inner(s, x, depth);
          breakable--;
          yield "first((" + w + " | select(" + test(x) + ")), " + rest + ")";
        }
        case 9 -> {
          hazards.add(Hazard.DESTRUCTURE);
          String w = inner(s, x, depth);
          if (r.below(2) == 0) yield ". as [$a] ?// $a | " + w + " | " + combine(s, "$a");
          yield ". as [$a] ?// $a | " + w + " | if ($a | type) == \"number\" then error else " + combine(s, "$a") + " end";
        }
        case 10 -> s == State.STRING ? bind(s, x, depth) : alias(s, x);
        case 11 -> s == State.STRING ? write(s, x) : tracked(s, x);
        default -> midWalk(s, x);
      };
    }

    private String bind(State s, String x, int depth) {
      hazards.add(Hazard.BIND);
      return ". as $s | " + inner(s, x, depth) + " | " + combine(s, "$s");
    }

    private String tryUnit(State s, String x, int depth) {
      hazards.add(Hazard.TRY);
      String w = inner(s, x, depth);
      String raise =
          switch (pick(2, 1, 2, 1)) {
            case 0 -> "error";
            case 1 -> "error(.)";
            case 2 -> "if " + test(x) + " then error else . end";
            default -> "if (. as $q | $q | error) then . else . end";
          };
      hazards.add(Hazard.ERROR);
      String handler =
          switch (pick(2, 1, 1)) {
            case 0 -> ".";
            case 1 -> "(" + combine(s, ".") + ")";
            default -> "(" + write(s, x) + ")";
          };
      return "try (" + w + " | " + raise + ") catch " + handler;
    }

    /** A MID_WALK unit, or a write on a string. */
    private String midWalk(State s, String x) {
      if (s == State.STRING) return write(s, x);
      hazards.add(Hazard.MID_WALK);
      if (r.below(2) == 0) {
        hazards.add(Hazard.LABEL);
        return "(label $out | .[]? |= (if " + test(x) + " then break $out else " + typed(x) + " end)) // (" + write(s, x) + ")";
      }
      return "(.[]? |= (if " + test(x) + " then error(\"e\") else " + typed(x) + " end))? // (" + write(s, x) + ")";
    }

    /** An ALIAS unit of an array or an object. */
    private String alias(State s, String x) {
      hazards.add(Hazard.ALIAS);
      if (s == State.ARRAY) {
        return r.below(2) == 0 ? ".[0] |= [., .] | .[0][0] |= " + typed(x) : ".[0] |= {p: ., q: .} | .[0].p |= " + typed(x);
      }
      return r.below(2) == 0 ? ".a |= [., .] | .a[0] |= " + typed(x) : ".h = .a | .a |= " + typed(x);
    }

    /** A TRACKED unit of an array or an object. */
    private String tracked(State s, String x) {
      hazards.add(Hazard.TRACKED);
      if (s == State.ARRAY) {
        if (r.below(2) == 0) return "(.[0][0], .[0]) |= " + typed(x);
        hazards.add(Hazard.SLICE);
        return "(.[0][0], .[0:1], .[0][0]) |= " + typed(x);
      }
      return (r.below(2) == 0 ? "(.a[0], .a)" : "(.b.c, .b)") + " |= " + typed(x);
    }

    /** A part P of the state. */
    private String part(State s) {
      String p =
          switch (s) {
            case ARRAY -> List.of(".[0]", ".[-1]", ".[1:]", "first(.[]?)").get(pick(2, 1, 2, 1));
            case OBJECT -> List.of(".a", ".b", ".b.c").get(pick(2, 1, 1));
            case STRING -> r.below(2) == 0 ? ".[0:1]" : ".[1:]";
          };
      if (p.contains(":")) hazards.add(Hazard.SLICE);
      return p;
    }

    /** C(v): v added to the state. */
    private static String combine(State s, String v) {
      return switch (s) {
        case ARRAY -> ". + [" + v + "]";
        case OBJECT -> ". + {h: " + v + "}";
        case STRING -> ". + (" + v + " | tostring)";
      };
    }

    /** Y: a right side for a leaf of any type. */
    private static String typed(String x) {
      return "(if type == \"array\" then . + [" + x + "] elif type == \"object\" then . + {h: " + x + "} elif type == \"string\" then . + (" + x
          + " | tostring) else [.] end)";
    }

    /** A write W of the State {@code s}, recorded in {@link #writes}. */
    String write(State s, String x) {
      return switch (s) {
        case ARRAY ->
            switch (pick(4, 1, 1, 1, 1, 1, 1, 1, 1)) {
              case 0 -> op(Op.PLUS, s, ". + [" + x + "]");
              case 1 -> op(Op.PLUS, s, ". + [" + one(List.of("0", "1", "\"a\"", "null", "[1]", "{\"a\":1}")) + "]");
              case 2 -> op(Op.PLUS_ASSIGN, s, ". += [" + x + "]");
              case 3 -> op(Op.PLUS_ASSIGN, s, ".[0] += [" + x + "]");
              case 4 -> op(Op.SETPATH, s, "setpath([" + r.between(0, 2) + "]; " + x + ")");
              case 5 -> op(Op.DELPATHS, s, "delpaths([[" + r.between(0, 1) + "]])");
              case 6 -> ".[" + r.between(0, 2) + "] = " + x;
              case 7 -> slice(op(Op.PLUS, s, ".[1:] + [" + x + "]"));
              default -> slice(".[0:1] |= . + [" + x + "]");
            };
        case OBJECT ->
            switch (pick(3, 1, 1, 1, 1, 1, 1, 1, 1, 1)) {
              case 0 -> op(Op.PLUS_ASSIGN, s, ".a += [" + x + "]");
              case 1 -> op(Op.PLUS, s, ". + {b: " + x + "}");
              case 2 -> op(Op.PLUS, s, ". + {(" + x + " | tostring): 1}");
              case 3 -> ".[" + x + " | tostring] = " + x;
              case 4 -> op(Op.SETPATH, s, "setpath([\"a\", 0]; " + x + ")");
              case 5 -> op(Op.SETPATH, s, "setpath([\"b\"]; " + x + ")");
              case 6 -> op(Op.DELPATHS, s, "delpaths([[\"a\"]])");
              case 7 -> op(Op.DELPATHS, s, "delpaths([[\"a\", 0]])");
              case 8 -> op(Op.PLUS_ASSIGN, s, ".s += (" + x + " | tostring)");
              default -> ".b |= " + typed(x);
            };
        case STRING ->
            switch (pick(2, 1, 1, 1, 1, 1, 1)) {
              case 0 -> op(Op.PLUS, s, ". + (" + x + " | tostring)");
              case 1 -> op(Op.PLUS, s, ". + \"a\"");
              case 2 -> op(Op.PLUS_ASSIGN, s, ". += \"b\"");
              case 3 -> op(Op.PLUS_ASSIGN, s, ". += (" + x + " | tostring)");
              case 4 -> slice(op(Op.PLUS, s, ".[1:] + (" + x + " | tostring)"));
              case 5 -> op(Op.SETPATH, s, "setpath([]; . + \"c\")");
              default -> op(Op.DELPATHS, s, "delpaths([[]])");
            };
      };
    }

    private String op(Op op, State s, String text) {
      writes.add(op + " " + s);
      return text;
    }

    private String slice(String text) {
      hazards.add(Hazard.SLICE);
      return text;
    }

    /** A foreach extract E of the State {@code s}. */
    String extract(State s, String x) {
      int i = pick(2, 3, 2, 2, 1, 1);
      if (i == 1 || i == 2 || i == 3) hazards.add(Hazard.EXTRACT);
      return switch (i) {
        case 0 -> ".";
        case 1 -> "if " + test(x) + " then . else empty end";
        case 2 -> "select(" + test(x) + ")";
        case 3 ->
            switch (s) {
              case ARRAY -> ".[0]";
              case OBJECT -> ".a";
              case STRING -> slice(".[0:1]");
            };
        case 4 -> "[., .]";
        default -> "length";
      };
    }

    private String test(String x) {
      return List.of("length > 1", "length > 2", ". == null", "type == \"array\"", x + " == 1", "true", "false", "(" + x + " | type) == \"number\"")
          .get(r.below(8));
    }

    /** The document of a seed: an array for Forms 0–4, of the State's type for Form 5. */
    byte[] document(State s) {
      String text =
          switch (s) {
            case ARRAY -> array();
            case OBJECT -> {
              StringBuilder b = new StringBuilder("{");
              if (r.below(4) > 0) b.append("\"a\":").append(array());
              if (r.below(4) > 0) b.append(b.length() > 1 ? "," : "").append("\"b\":{\"c\":").append(array()).append('}');
              if (r.below(4) > 0) b.append(b.length() > 1 ? "," : "").append("\"s\":\"x\"");
              yield b.append('}').toString();
            }
            case STRING -> r.below(2) == 0 ? "\"ab\"" : "\"x\"";
          };
      return (text + "\n").getBytes(UTF_8);
    }

    private String array() {
      if (r.below(10) == 0) return "[]";
      StringBuilder b = new StringBuilder("[");
      for (int n = r.between(1, 4), k = 0; k < n; k++) {
        if (k > 0) b.append(',');
        int v = r.between(0, 3);
        b.append(
            switch (pick(30, 15, 15, 10, 5, 3)) {
              case 0 -> Integer.toString(v);
              case 1 -> r.below(2) == 0 ? "\"a\"" : "\"x\"";
              case 2 -> "[" + v + "]";
              case 3 -> "{\"a\":" + v + "}";
              case 4 -> "null";
              default -> "true";
            });
      }
      return b.append(']').toString();
    }

    private <T> T one(List<T> pool) {
      return pool.get(r.below(pool.size()));
    }

    /** An index drawn by integer weights. */
    private int pick(int... weights) {
      int total = 0;
      for (int w : weights) total += w;
      int x = r.below(total);
      int i = 0;
      while (x >= weights[i]) x -= weights[i++];
      return i;
    }
  }
}
