package dev.rail8.jq.oracle.gen;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.rail8.jq.oracle.diff.CaseFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code paths-v1} Generator: a function from a Seed to one differential case, {@code gen/paths-v1/<seed>}, that
 * runs a path expression or an update under {@code -c} on one small strict JSON document of its own. Like {@link
 * CoreV1} it uses only the JDK and {@link SplitMix64}, with the seed as the state and integer draws only. It is frozen
 * at the first merge of {@code diff/gen/paths-v1.rec}: a change to any output byte makes it {@code paths-v2}.
 *
 * <p>It draws the hazards of an update that writes in place: the same path twice, an ancestor and its descendant in
 * both orders, overlapping slices, right sides that return their input or a part of it, and fractional indexes, in
 * steps and slice bounds. A path expression is built from navigation and from the control flow that keeps the path
 * only, so no seed reaches a shape that {@code DEVIATIONS.md} lists. The document is drawn first, and most steps
 * follow it, so that most updates reach a value instead of stopping at the first error.
 *
 * <table>
 *   <caption>paths-v1</caption>
 *   <tr><th>parameter</th><th>value</th></tr>
 *   <tr><td>seeds</td><td>[0, {@value #TO}), {@value #PER_FORM} per Form</td></tr>
 *   <tr><td>Form</td><td>{@code seed % }{@value #FORMS}: 0 {@code [path(L)]}; 1 {@code L |= R}; 2 {@code L = Q}; 3
 *       {@code L op= Q} with op {@code += -= *= //=} 4 2 2 2; 4 {@code del(L)}; 5 a path builtin, below; 6 one or
 *       two updates U of Forms 1–4: {@code . as $o | U | [$o, .]} 2, {@code U | U} 1, {@code U, U} 1</td></tr>
 *   <tr><td>L</td><td>a Hazard: none 8, {@code (P, P)} with P drawn once 3, {@code (C, C D)} or {@code (C, C | P)} 2,
 *       the same two in the other order 2, {@code X | (.[a:b], .[c:d])} with {@code c} in {@code [a, b)} and either
 *       order 2, each bound made fractional by +0.5 with 50 %, where X leads to an array of the document when it has
 *       one (nothing when it is the document); none is a path P</td></tr>
 *   <tr><td>P</td><td>a chain C 8, {@code (P | P)} 2, {@code (P, P)} 2, {@code (C | select(T))} 2, {@code if T then P
 *       else P end} 1, {@code (P // P)} 1, {@code first(P)} 1, {@code limit(n; P)} with n in 0..2 1, {@code (P)?} 1,
 *       {@code ..} or {@code (C | ..)} 1, {@code getpath(K)} 1, {@code empty} 1; at depth 3 a chain</td></tr>
 *   <tr><td>C</td><td>1, 2 or 3 steps 4 4 2. A step follows the value it reaches in the document with 85 %: on an
 *       object a key it has ({@code .k} 6, {@code .k?} 1, {@code ["k"]} 1), or {@code .k} when it has none; on an array
 *       {@code [i]} within its length (i in 0..3 when it is empty) 3, a fractional index 3, a slice 2, {@code []} 2,
 *       {@code []?} 1; on null {@code .k} 3, {@code [i]} with i in 0..3 2, a slice 1, {@code []?} 1; on another scalar
 *       {@code []?} or {@code .k?}.
 *       Otherwise, and after a value the Generator does not follow (a fractional index, a step after {@code []} on an
 *       empty array, a compound P), a step drawn blind: {@code .k} 6, {@code [i]} with i in −2..3 3, a fractional
 *       index 2, a slice 2, {@code []} 2, {@code []?} 1, {@code .k?} 1, {@code ["k"]} 1. Keys {@code a b c};
 *       fractional indexes {@code 0.5 1.5 -0.5 2.7 -1.5 1.2}; a slice bound is left out 2, an int in −2..4 4, a
 *       fraction of {@code 0.5 1.5 2.7 -0.5} 2, never both left out</td></tr>
 *   <tr><td>R</td><td>the input {@code .} 3, a part of it: a chain of 1–2 steps from the leaf 4 or {@code first(.[]?)}
 *       1, a literal 2, {@code empty} 1, {@code [.]} 1, {@code {a: .}} 1, {@code length} 1, {@code tostring} 1, {@code
 *       (. + 1)} 1, an update {@code (C |= R)} 1, {@code del(C)} 1, {@code (., .)} 1</td></tr>
 *   <tr><td>Q</td><td>after {@code =}: the input 2, a chain of 1–2 steps from the document 4, a literal 3, {@code (V,
 *       V)} of two literals 1; after an arithmetic op: a number 3, a chain 2, the input 1, another literal 1</td></tr>
 *   <tr><td>Form 5</td><td>{@code getpath(K)} 2, {@code setpath(K; Q)} 2, {@code delpaths([K, K'])} with K' equal to
 *       K, a prefix of it or another key list 2, {@code getpath(K) |= R} 1, {@code pick(L)} 2, {@code [paths]} 1,
 *       {@code [paths(T)]} 1, {@code to_entries} 1, {@code with_entries(.value |= R)} 1, {@code map_values(R)} 1,
 *       {@code walk(if T then R else . end)} 1, {@code [tostream]} 1, {@code fromstream(tostream)} 1</td></tr>
 *   <tr><td>K</td><td>a key list of 1–3 keys, each following the document as a step does: a key it has, an int within
 *       an array's length; drawn blind a key 5, an int in −1..2 4, a fractional index 2, {@code {"start":1,"end":3}}
 *       1</td></tr>
 *   <tr><td>T</td><td>a test of the value: {@code type == "number"}, {@code type == "array"}, {@code type ==
 *       "object"}, {@code . == null}, {@code . != null}, {@code length > 1}, {@code . == 1}</td></tr>
 *   <tr><td>literals</td><td>{@code 0 1 2 -1 1.5 "a" "x" null true false [] [1,2] {} {"a":1}}; numbers {@code 0 1 2 -1
 *       1.5}</td></tr>
 *   <tr><td>documents</td><td>top object 50, array 40, scalar 10; depth ≤ 3; an array of 0–5 elements, an object of
 *       0–3 distinct keys of {@code a b c}, each empty with 10 %; values a number of {@code 0 1 2 3 -1 1.5 10} 30, a
 *       string of {@code "a" "x" ""} 15, true, false, null 5 each, an array 20 and an object 20 below depth 3; compact,
 *       LF-terminated, at most {@value #DOCUMENT_CAP} bytes (redrawn above)</td></tr>
 *   <tr><td>excluded</td><td>by construction: in a path position only navigation, {@code select}, {@code if}, {@code
 *       //}, {@code first}, {@code limit}, {@code ?}, {@code ..}, {@code getpath}, {@code empty}, the comma and the
 *       pipe, so no {@code as}, {@code ?//}, {@code reduce}, {@code foreach}, {@code last}, update or value builtin
 *       there; no {@code label}, {@code break}, {@code try}, {@code sort}, {@code input}, {@code $__loc__}, environment
 *       or math builtin anywhere; every index within −2..4 (4 only where X leads to an array) and every slice bound
 *       within −2..7.5, so no array grows past a handful of elements</td></tr>
 *   <tr><td>printing</td><td>every compound path, right side and operand in parentheses</td></tr>
 * </table>
 */
public final class PathsV1 {

  /** The Generator's name: the family is {@code gen/paths-v1}. */
  public static final String NAME = "paths-v1";

  public static final String FAMILY = "gen/" + NAME;

  public static final int FORMS = 7;

  public static final int PER_FORM = 200;

  /** The recorded seed range, [{@value #FROM}, {@value #TO}). */
  public static final long FROM = 0;

  public static final long TO = (long) FORMS * PER_FORM;

  /** The largest document in bytes, the trailing LF included. */
  static final int DOCUMENT_CAP = 256;

  /** The deepest path P: below it only chains. */
  private static final int PATH_DEPTH = 3;

  /** The percentage of steps that follow the document where the Generator knows the value. */
  private static final int FOLLOW = 85;

  private static final List<String> KEYS = List.of("a", "b", "c");

  /** The fractional indexes a step or a key list draws. */
  public static final List<String> FRACTIONS = List.of("0.5", "1.5", "-0.5", "2.7", "-1.5", "1.2");

  /** The fractional slice bounds. */
  public static final List<String> FRACTIONAL_BOUNDS = List.of("0.5", "1.5", "2.7", "-0.5");

  private static final List<String> LITERALS =
      List.of("0", "1", "2", "-1", "1.5", "\"a\"", "\"x\"", "null", "true", "false", "[]", "[1,2]", "{}", "{\"a\":1}");

  private static final List<String> NUMBERS = List.of("0", "1", "2", "-1", "1.5");

  private static final List<String> TESTS =
      List.of("type == \"number\"", "type == \"array\"", "type == \"object\"", ". == null", ". != null", "length > 1", ". == 1");

  private static final List<String> DOCUMENT_NUMBERS = List.of("0", "1", "2", "3", "-1", "1.5", "10");

  private static final List<String> DOCUMENT_STRINGS = List.of("\"a\"", "\"x\"", "\"\"");

  /** The hazard an update's left side was drawn with. */
  public enum Hazard {
    NONE,
    /** The same path expression twice: {@code (P, P)}. */
    REPEATED,
    /** An ancestor, then its descendant. */
    ANCESTOR_FIRST,
    /** A descendant, then its ancestor. */
    DESCENDANT_FIRST,
    /** Two slices of one array that share elements. */
    OVERLAPPING_SLICES
  }

  /** What an update's right side returns. */
  public enum Rhs {
    /** The right side's input itself: {@code .}. */
    INPUT,
    /** A part of the right side's input: a chain, or {@code first(.[]?)}. */
    PART,
    OTHER
  }

  /**
   * One generated case.
   *
   * @param form the Form, {@code seed % }{@value #FORMS}
   * @param hazards the Hazard of each left side L, in draw order; empty when the filter has none
   * @param rhs the kind of each right side, in draw order; empty when the filter has none
   * @param filter the filter, run with {@code -c}
   * @param stdin the document
   */
  public record Generated(long seed, int form, List<Hazard> hazards, List<Rhs> rhs, String filter, byte[] stdin) {
    public Generated {
      hazards = List.copyOf(hazards);
      rhs = List.copyOf(rhs);
    }

    /** The case block, LF-terminated: {@code case}, {@code arg -c}, {@code filter}, {@code stdin}, {@code end}. */
    public String block() {
      return "case " + FAMILY + '/' + seed + "\narg -c\nfilter " + CaseFormat.escape(filter.getBytes(UTF_8)) + "\nstdin " + CaseFormat.escape(stdin)
          + "\nend\n";
    }
  }

  private PathsV1() {}

  /**
   * The text of {@code diff/gen/paths-v1.cases} for the seeds [{@code from}, {@code to}): a header naming the
   * Generator, one {@code # dropped <seed> <reason>} line per Dropped seed, then the block of every other seed, each
   * after a blank line.
   *
   * @param dropped the reason ({@code rc3} or {@code timeout}) by Dropped seed, in seed order
   */
  public static String file(long from, long to, Map<Long, String> dropped) {
    StringBuilder b = new StringBuilder();
    b.append("# Generated cases of paths-v1, seeds [").append(from).append(", ").append(to).append("): ");
    b.append("oracle/src/main/java/dev/rail8/jq/oracle/gen/PathsV1.java.\n");
    b.append("# Written with paths-v1.rec by scripts/oracle-record.sh --generate paths-v1 ").append(from).append(' ').append(to);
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
    byte[] stdin = d.document();
    int form = (int) (seed % FORMS);
    String filter =
        switch (form) {
          case 0 -> "[path(" + d.left() + ")]";
          case 5 -> d.builtin();
          case 6 -> d.two();
          default -> d.update(form);
        };
    return new Generated(seed, form, d.hazards, d.rhs, filter, stdin);
  }

  /** A scalar of the document, as its JSON text. */
  private record Scalar(String text) {}

  /** A value the Generator does not follow: steps from it are drawn blind. */
  private static final Object UNKNOWN = new Object();

  private static final Scalar NULL = new Scalar("null");

  /** Drawn text, and the value of the document it reaches, or {@link #UNKNOWN}. */
  private record Drawn(String text, Object at) {}

  /** The draws of one seed: the PRNG, the document, and the Hazards and right sides drawn so far. */
  private static final class Draw {
    private final SplitMix64 r;
    final List<Hazard> hazards = new ArrayList<>();
    final List<Rhs> rhs = new ArrayList<>();

    /** The document as a tree: a {@link LinkedHashMap}, an {@link ArrayList} or a {@link Scalar}. */
    private Object root;

    Draw(SplitMix64 r) {
      this.r = r;
    }

    /** An update of Form 1, 2, 3 or 4. */
    String update(int form) {
      return switch (form) {
        case 1 -> {
          Drawn l = left(root);
          yield l.text() + " |= " + modifyRhs(l.at());
        }
        case 2 -> left() + " = " + assignRhs();
        case 3 -> {
          String l = left();
          String op = List.of(" += ", " -= ", " *= ", " //= ").get(pick(4, 2, 2, 2));
          yield l + op + arithmeticRhs();
        }
        default -> "del(" + left() + ")";
      };
    }

    /** Form 6: two updates. */
    String two() {
      int shape = pick(2, 1, 1);
      String u = update(r.between(1, 4));
      String v = shape == 0 ? null : update(r.between(1, 4));
      return switch (shape) {
        case 0 -> ". as $o | (" + u + ") | [$o, .]";
        case 1 -> "(" + u + ") | (" + v + ")";
        default -> "(" + u + "), (" + v + ")";
      };
    }

    /** Form 5: a path builtin. */
    String builtin() {
      return switch (pick(2, 2, 2, 1, 2, 1, 1, 1, 1, 1, 1, 1, 1)) {
        case 0 -> "getpath(" + print(keyList()) + ")";
        case 1 -> "setpath(" + print(keyList()) + "; " + assignRhs() + ")";
        case 2 -> {
          List<String> k = keyList();
          List<String> k2 =
              switch (pick(1, 1, 1)) {
                case 0 -> k;
                case 1 -> k.subList(0, r.between(1, k.size()));
                default -> keyList();
              };
          yield "delpaths([" + print(k) + ", " + print(k2) + "])";
        }
        case 3 -> "getpath(" + print(keyList()) + ") |= " + modifyRhs(UNKNOWN);
        case 4 -> "pick(" + left() + ")";
        case 5 -> "[paths]";
        case 6 -> "[paths(" + test() + ")]";
        case 7 -> "to_entries";
        case 8 -> "with_entries(.value |= " + modifyRhs(UNKNOWN) + ")";
        case 9 -> "map_values(" + modifyRhs(UNKNOWN) + ")";
        case 10 -> "walk(if " + test() + " then " + modifyRhs(UNKNOWN) + " else . end)";
        case 11 -> "[tostream]";
        default -> "fromstream(tostream)";
      };
    }

    String left() {
      return left(root).text();
    }

    /** A left side L from {@code at}: a path with its Hazard, recorded in {@link #hazards}. */
    Drawn left(Object at) {
      Hazard h = Hazard.values()[pick(8, 3, 2, 2, 2)];
      hazards.add(h);
      return switch (h) {
        case NONE -> path(1, at);
        case REPEATED -> {
          Drawn p = path(2, at);
          yield new Drawn("(" + p.text() + ", " + p.text() + ")", p.at());
        }
        case ANCESTOR_FIRST, DESCENDANT_FIRST -> {
          Drawn c = chain(r.between(1, 2), at);
          String descendant;
          if (r.below(2) == 0) {
            descendant = c.text() + steps(r.between(1, 2), c.at()).text();
          } else {
            descendant = "(" + c.text() + " | " + path(2, c.at()).text() + ")";
          }
          yield new Drawn(h == Hazard.ANCESTOR_FIRST ? "(" + c.text() + ", " + descendant + ")" : "(" + descendant + ", " + c.text() + ")", UNKNOWN);
        }
        case OVERLAPPING_SLICES -> {
          int a = r.between(0, 2);
          int b = a + r.between(1, 3);
          int c = r.between(a, b - 1);
          int d = c + r.between(1, 3);
          String first = slice(a, b);
          String second = slice(c, d);
          String pair = r.below(2) == 0 ? "(.[" + first + "], .[" + second + "])" : "(.[" + second + "], .[" + first + "])";
          String to = toArray(at);
          yield new Drawn(to.isEmpty() ? pair : "(" + to + " | " + pair + ")", UNKNOWN);
        }
      };
    }

    /**
     * A chain to one of the arrays of the document, keys and indexes within reach of two steps, drawn evenly; empty
     * when that array is the document itself, and a blind chain of one step when there is none.
     */
    private String toArray(Object at) {
      List<String> found = new ArrayList<>();
      arrays(at, "", 0, found);
      if (found.isEmpty()) return chain(1, UNKNOWN).text();
      return found.get(r.below(found.size()));
    }

    private static void arrays(Object at, String path, int depth, List<String> found) {
      if (at instanceof List<?> l) {
        found.add(path);
        if (depth < 2) for (int i = 0; i < l.size(); i++) arrays(l.get(i), (path.isEmpty() ? "." : path) + "[" + i + "]", depth + 1, found);
      } else if (at instanceof Map<?, ?> m && depth < 2) {
        for (Map.Entry<?, ?> e : m.entrySet()) arrays(e.getValue(), path + "." + e.getKey(), depth + 1, found);
      }
    }

    /** The slice {@code a:b}, either bound made fractional by +0.5 with 50 %; the slice keeps its overlap. */
    private String slice(int a, int b) {
      String from = r.below(2) == 0 ? a + ".5" : Integer.toString(a);
      String to = r.below(2) == 0 ? b + ".5" : Integer.toString(b);
      return from + ":" + to;
    }

    /** A path expression P at {@code depth}, on the value {@code at}. */
    Drawn path(int depth, Object at) {
      if (depth >= PATH_DEPTH) return chain(chainLength(), at);
      return switch (pick(8, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1)) {
        case 0 -> chain(chainLength(), at);
        case 1 -> {
          Drawn p = path(depth + 1, at);
          Drawn q = path(depth + 1, p.at());
          yield new Drawn("(" + p.text() + " | " + q.text() + ")", q.at());
        }
        case 2 -> unknown("(" + path(depth + 1, at).text() + ", " + path(depth + 1, at).text() + ")");
        case 3 -> {
          Drawn c = chain(chainLength(), at);
          yield new Drawn("(" + c.text() + " | select(" + test() + "))", c.at());
        }
        case 4 -> unknown("if " + test() + " then " + path(depth + 1, at).text() + " else " + path(depth + 1, at).text() + " end");
        case 5 -> unknown("(" + path(depth + 1, at).text() + " // " + path(depth + 1, at).text() + ")");
        case 6 -> {
          Drawn p = path(depth + 1, at);
          yield new Drawn("first(" + p.text() + ")", p.at());
        }
        case 7 -> {
          int n = r.between(0, 2);
          Drawn p = path(depth + 1, at);
          yield new Drawn("limit(" + n + "; " + p.text() + ")", p.at());
        }
        case 8 -> {
          Drawn p = path(depth + 1, at);
          yield new Drawn("(" + p.text() + ")?", p.at());
        }
        case 9 -> unknown(r.below(2) == 0 ? ".." : "(" + chain(1, at).text() + " | ..)");
        case 10 -> unknown("getpath(" + print(keyList()) + ")");
        default -> unknown("empty");
      };
    }

    private static Drawn unknown(String text) {
      return new Drawn(text, UNKNOWN);
    }

    private int chainLength() {
      return 1 + pick(4, 4, 2);
    }

    /** A chain C of {@code n} steps from {@code at}, starting with a dot. */
    Drawn chain(int n, Object at) {
      Drawn s = steps(n, at);
      return s.text().startsWith(".") ? s : new Drawn("." + s.text(), s.at());
    }

    /** {@code n} steps from {@code at}, each written to follow a chain: {@code .k} or a bracket. */
    private Drawn steps(int n, Object at) {
      StringBuilder b = new StringBuilder();
      for (int i = 0; i < n; i++) {
        Drawn s = step(at);
        b.append(s.text());
        at = s.at();
      }
      return new Drawn(b.toString(), at);
    }

    /** One step from {@code at}: it follows the value with {@value #FOLLOW} % where the value is known. */
    private Drawn step(Object at) {
      if (at == UNKNOWN || r.below(100) >= FOLLOW) return blind();
      if (at instanceof Map<?, ?> m) {
        if (m.isEmpty()) return new Drawn("." + one(KEYS), NULL);
        String k = (String) new ArrayList<>(m.keySet()).get(r.below(m.size()));
        String text =
            switch (pick(6, 1, 1)) {
              case 0 -> "." + k;
              case 1 -> "." + k + "?";
              default -> "[\"" + k + "\"]";
            };
        return new Drawn(text, m.get(k));
      }
      if (at instanceof List<?> l) {
        return switch (pick(3, 3, 2, 2, 1)) {
          case 0 -> {
            if (l.isEmpty()) yield new Drawn("[" + r.between(0, 3) + "]", NULL);
            int i = r.between(-Math.min(2, l.size()), Math.min(3, l.size() - 1));
            yield new Drawn("[" + i + "]", l.get(i < 0 ? l.size() + i : i));
          }
          case 1 -> new Drawn("[" + one(FRACTIONS) + "]", UNKNOWN);
          case 2 -> new Drawn("[" + bounds() + "]", at);
          case 3 -> new Drawn("[]", l.isEmpty() ? UNKNOWN : l.get(r.below(l.size())));
          default -> new Drawn("[]?", l.isEmpty() ? UNKNOWN : l.get(r.below(l.size())));
        };
      }
      if (at.equals(NULL)) {
        return switch (pick(3, 2, 1, 1)) {
          case 0 -> new Drawn("." + one(KEYS), NULL);
          case 1 -> new Drawn("[" + r.between(0, 3) + "]", NULL);
          case 2 -> new Drawn("[" + bounds() + "]", NULL);
          default -> new Drawn("[]?", NULL);
        };
      }
      return new Drawn(r.below(2) == 0 ? "[]?" : "." + one(KEYS) + "?", at);
    }

    /** A step drawn without the document. */
    private Drawn blind() {
      String text =
          switch (pick(6, 3, 2, 2, 2, 1, 1, 1)) {
            case 0 -> "." + one(KEYS);
            case 1 -> "[" + r.between(-2, 3) + "]";
            case 2 -> "[" + one(FRACTIONS) + "]";
            case 3 -> "[" + bounds() + "]";
            case 4 -> "[]";
            case 5 -> "[]?";
            case 6 -> "." + one(KEYS) + "?";
            default -> "[\"" + one(KEYS) + "\"]";
          };
      return unknown(text);
    }

    /** Slice bounds {@code from:to}, never both left out. */
    private String bounds() {
      String from = bound();
      String to = bound();
      if (from.isEmpty() && to.isEmpty()) from = "1";
      return from + ":" + to;
    }

    private String bound() {
      return switch (pick(2, 4, 2)) {
        case 0 -> "";
        case 1 -> Integer.toString(r.between(-2, 4));
        default -> one(FRACTIONAL_BOUNDS);
      };
    }

    /** A right side of {@code |=} on the leaf {@code at}, recorded in {@link #rhs}. */
    String modifyRhs(Object at) {
      int i = pick(3, 4, 1, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1);
      rhs.add(i == 0 ? Rhs.INPUT : i <= 2 ? Rhs.PART : Rhs.OTHER);
      return switch (i) {
        case 0 -> ".";
        case 1 -> chain(r.between(1, 2), at).text();
        case 2 -> "first(.[]?)";
        case 3 -> one(LITERALS);
        case 4 -> "empty";
        case 5 -> "[.]";
        case 6 -> "{a: .}";
        case 7 -> "length";
        case 8 -> "tostring";
        case 9 -> "(. + 1)";
        case 10 -> {
          Drawn c = chain(r.between(1, 2), at);
          yield "(" + c.text() + " |= " + modifyRhs(c.at()) + ")";
        }
        case 11 -> "del(" + chain(r.between(1, 2), at).text() + ")";
        default -> "(., .)";
      };
    }

    /** A right side of {@code =} or of {@code setpath}, run on the whole input, recorded in {@link #rhs}. */
    String assignRhs() {
      int i = pick(2, 4, 3, 1);
      rhs.add(i == 0 ? Rhs.INPUT : i == 1 ? Rhs.PART : Rhs.OTHER);
      return switch (i) {
        case 0 -> ".";
        case 1 -> chain(r.between(1, 2), root).text();
        case 2 -> one(LITERALS);
        default -> "(" + one(LITERALS) + ", " + one(LITERALS) + ")";
      };
    }

    /** A right side of an arithmetic update, run on the whole input, recorded in {@link #rhs}. */
    String arithmeticRhs() {
      int i = pick(3, 2, 1, 1);
      rhs.add(i == 1 ? Rhs.PART : i == 2 ? Rhs.INPUT : Rhs.OTHER);
      return switch (i) {
        case 0 -> one(NUMBERS);
        case 1 -> chain(r.between(1, 2), root).text();
        case 2 -> ".";
        default -> one(LITERALS);
      };
    }

    private String test() {
      return one(TESTS);
    }

    /** A key list K of 1–3 keys from the document. */
    private List<String> keyList() {
      List<String> out = new ArrayList<>();
      Object at = root;
      for (int n = r.between(1, 3); n > 0; n--) {
        if (at instanceof Map<?, ?> m && !m.isEmpty() && r.below(100) < FOLLOW) {
          String k = (String) new ArrayList<>(m.keySet()).get(r.below(m.size()));
          out.add("\"" + k + "\"");
          at = m.get(k);
        } else if (at instanceof List<?> l && !l.isEmpty() && r.below(100) < FOLLOW) {
          int i = r.below(Math.min(3, l.size()));
          out.add(Integer.toString(i));
          at = l.get(i);
        } else {
          at = UNKNOWN;
          out.add(
              switch (pick(5, 4, 2, 1)) {
                case 0 -> "\"" + one(KEYS) + "\"";
                case 1 -> Integer.toString(r.between(-1, 2));
                case 2 -> one(FRACTIONS);
                default -> "{\"start\":1,\"end\":3}";
              });
        }
      }
      return out;
    }

    private static String print(List<String> keys) {
      return "[" + String.join(",", keys) + "]";
    }

    /**
     * Draws the document into {@link #root} and returns its text: one strict JSON value, compact, LF-terminated,
     * redrawn while it is over {@value #DOCUMENT_CAP} bytes.
     */
    byte[] document() {
      byte[] out;
      do {
        root =
            switch (pick(50, 40, 10)) {
              case 0 -> object(1);
              case 1 -> array(1);
              default -> scalar(pick(30, 15, 5, 5, 5));
            };
        StringBuilder b = new StringBuilder();
        write(b, root);
        out = b.append('\n').toString().getBytes(UTF_8);
      } while (out.length > DOCUMENT_CAP);
      return out;
    }

    private static void write(StringBuilder b, Object v) {
      switch (v) {
        case Scalar s -> b.append(s.text());
        case List<?> l -> {
          b.append('[');
          for (int i = 0; i < l.size(); i++) {
            if (i > 0) b.append(',');
            write(b, l.get(i));
          }
          b.append(']');
        }
        case Map<?, ?> m -> {
          b.append('{');
          boolean first = true;
          for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append('"').append(e.getKey()).append("\":");
            write(b, e.getValue());
          }
          b.append('}');
        }
        default -> throw new IllegalStateException("not a document value: " + v);
      }
    }

    /** A member value inside a container at {@code depth}: containers only while {@code depth < 3}. */
    private Object value(int depth) {
      int nest = depth < 3 ? 20 : 0;
      int i = pick(30, 15, 5, 5, 5, nest, nest);
      if (i == 5) return array(depth + 1);
      if (i == 6) return object(depth + 1);
      return scalar(i);
    }

    private Scalar scalar(int kind) {
      return switch (kind) {
        case 0 -> new Scalar(one(DOCUMENT_NUMBERS));
        case 1 -> new Scalar(one(DOCUMENT_STRINGS));
        case 2 -> new Scalar("true");
        case 3 -> new Scalar("false");
        default -> NULL;
      };
    }

    private List<Object> array(int depth) {
      List<Object> out = new ArrayList<>();
      int n = r.below(10) == 0 ? 0 : r.between(1, 5);
      for (int k = 0; k < n; k++) out.add(value(depth));
      return out;
    }

    private Map<String, Object> object(int depth) {
      Map<String, Object> out = new LinkedHashMap<>();
      int n = r.below(10) == 0 ? 0 : r.between(1, 3);
      while (out.size() < n) {
        String k = one(KEYS);
        if (!out.containsKey(k)) out.put(k, value(depth));
      }
      return out;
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
