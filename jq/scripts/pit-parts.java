// The parts of the nightly PIT run (jq-nightly.yml, job mutation): each part mutates a share of a run's classes, and
// the parts' reports merge into the one report the run alone would write. Single-file source launcher, no
// dependencies:
//
//   java scripts/pit-parts.java classes <run> <parts> <part> <module>...
//       the classes part <part> (1 to <parts>) of <run> mutates, as PIT's targetClasses: comma-separated globs, each
//       class with its nested classes. The classes are the top-level classes compiled into each <module>/target/classes.
//       Their measured seconds for <run> in quality/pit-weights.tsv split them so that the parts take about the same
//       time: the slowest class first, each into the part with the fewest seconds so far (ties: the lower part, then
//       the class name). A class without a measured line, one with no mutant or one new since the measurement,
//       counts as 1 second, so such classes spread over the parts.
//   java scripts/pit-parts.java merge <out> <report>...
//       one PIT XML report (mutations.xml) with every mutation of the reports, in their order; fails if a mutant
//       (class, method, descriptor, line, mutator, indexes) is in two of them.
//   java scripts/pit-parts.java weights <run> <log>
//       the lines of quality/pit-weights.tsv for <run> from the log of a PIT run with -Dverbose=true: for each
//       top-level class, the seconds its mutants took, and for each start of a minion on it (the first one and one
//       after each mutant that never ended, a TIMED_OUT or MEMORY_ERROR) its slowest mutant's seconds again, since a
//       minion runs the tests that cover its class once before its first mutant.
//
// Environment: PIT_PARTS_ROOT, the engine's root (default: the current directory).
// Exit codes: 0 ok, 1 a failure, 2 usage.

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class pit_parts {

  static final Path ROOT = Path.of(System.getenv().getOrDefault("PIT_PARTS_ROOT", "."));
  static final Path WEIGHTS = ROOT.resolve("quality/pit-weights.tsv");

  public static void main(String[] args) throws IOException {
    int rc;
    if (args.length >= 5 && args[0].equals("classes")) {
      rc = classes(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]), List.of(args).subList(4, args.length));
    } else if (args.length >= 3 && args[0].equals("merge")) {
      rc = merge(Path.of(args[1]), List.of(args).subList(2, args.length).stream().map(Path::of).toList());
    } else if (args.length == 3 && args[0].equals("weights")) {
      rc = weights(args[1], Path.of(args[2]));
    } else {
      rc = usage();
    }
    System.exit(rc);
  }

  static int usage() {
    System.err.println(
        "usage: java scripts/pit-parts.java classes <run> <parts> <part> <module>... | merge <out> <report>... | weights <run> <log>");
    return 2;
  }

  // --- classes

  static int classes(String run, int parts, int part, List<String> modules) throws IOException {
    if (parts < 1 || part < 1 || part > parts) return usage();
    TreeSet<String> names = new TreeSet<>();
    for (String module : modules) {
      Path dir = ROOT.resolve(module).resolve("target/classes");
      if (!Files.isDirectory(dir)) {
        System.err.println("no " + dir + ": compile " + module + " first");
        return 1;
      }
      try (Stream<Path> files = Files.walk(dir)) {
        files
            .map(f -> dir.relativize(f).toString().replace('\\', '/'))
            .filter(f -> f.endsWith(".class") && !f.contains("$"))
            .filter(f -> !f.endsWith("module-info.class") && !f.endsWith("package-info.class"))
            .forEach(f -> names.add(f.substring(0, f.length() - ".class".length()).replace('/', '.')));
      }
    }
    Map<String, Long> measured = new HashMap<>();
    if (Files.exists(WEIGHTS)) {
      for (String line : Files.readAllLines(WEIGHTS, StandardCharsets.UTF_8)) {
        String[] c = line.split("\t");
        if (c.length == 3 && c[0].equals(run)) measured.put(c[1], Long.parseLong(c[2]));
      }
    }
    Map<String, Long> weight = new HashMap<>();
    for (String name : names) weight.put(name, measured.getOrDefault(name, 1L));
    List<String> order = new ArrayList<>(names);
    order.sort(Comparator.comparing((String n) -> weight.get(n)).reversed().thenComparing(n -> n));
    long[] load = new long[parts];
    List<List<String>> out = new ArrayList<>();
    for (int i = 0; i < parts; i++) out.add(new ArrayList<>());
    for (String name : order) {
      int least = 0;
      for (int i = 1; i < parts; i++) if (load[i] < load[least]) least = i;
      load[least] += weight.get(name);
      out.get(least).add(name);
    }
    List<String> globs = new ArrayList<>();
    for (String name : new TreeSet<>(out.get(part - 1))) {
      globs.add(name);
      globs.add(name + "$*");
    }
    System.out.println(String.join(",", globs));
    System.err.println("part " + part + " of " + parts + " of " + run + ": " + out.get(part - 1).size() + " classes, "
        + load[part - 1] + " s measured");
    return 0;
  }

  // --- merge

  static final Pattern ROOT_TAG = Pattern.compile("<mutations\\b[^>]*>");
  static final Pattern MUTATION = Pattern.compile("<mutation\\b[^>]*?(?:/>|>.*?</mutation>)", Pattern.DOTALL);
  static final List<String> KEY = List.of("mutatedClass", "mutatedMethod", "methodDescription", "lineNumber", "mutator", "indexes");

  static int merge(Path out, List<Path> reports) throws IOException {
    StringBuilder body = new StringBuilder();
    String rootTag = null;
    Set<String> seen = new HashSet<>();
    int count = 0;
    for (Path report : reports) {
      if (!Files.exists(report)) {
        System.err.println("no report " + report);
        return 1;
      }
      String xml = Files.readString(report, StandardCharsets.UTF_8);
      Matcher root = ROOT_TAG.matcher(xml);
      int end = xml.lastIndexOf("</mutations>");
      if (!root.find() || end < root.end()) {
        System.err.println("not a PIT XML report: " + report);
        return 1;
      }
      if (rootTag == null) rootTag = root.group();
      Matcher m = MUTATION.matcher(xml.substring(root.end(), end));
      while (m.find()) {
        String key = key(m.group());
        if (!seen.add(key)) {
          System.err.println("a mutant in two reports, the second " + report + ": " + key.replace('\t', ' '));
          return 1;
        }
        body.append(m.group()).append('\n');
        count++;
      }
    }
    if (out.getParent() != null) Files.createDirectories(out.getParent());
    Files.writeString(out, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + rootTag + "\n" + body + "</mutations>\n",
        StandardCharsets.UTF_8);
    System.out.println(out + ": " + count + " mutations from " + reports.size() + " reports");
    return 0;
  }

  static String key(String mutation) {
    StringBuilder key = new StringBuilder();
    for (String field : KEY) {
      int from = mutation.indexOf("<" + field + ">");
      int to = from < 0 ? -1 : mutation.indexOf("</" + field + ">", from);
      key.append(to < 0 ? "" : mutation.substring(from + field.length() + 2, to)).append('\t');
    }
    return key.toString();
  }

  // --- weights

  /** PIT's time of day on a line it prints, as in "4:40:38 PM PIT >>" (any one character before AM or PM). */
  static final Pattern TIME = Pattern.compile("(\\d{1,2}):(\\d{2}):(\\d{2}).([AP])M PIT >>");
  /** A minion's line that starts a mutant, and the one that gives its verdict. */
  static final Pattern STARTED = Pattern.compile("stderr  : .*Running mutation MutationDetails \\[id=MutationIdentifier \\[location=Location \\[clazz=([^,]+), ");
  static final Pattern DETECTED = Pattern.compile("stderr  : .*FINE : Mutation MutationIdentifier \\[location=Location \\[clazz=([^,]+), .* detected");
  static final Pattern EXITED = Pattern.compile("PIT >> WARNING : Minion exited abnormally");
  static final Pattern PROCESSED = Pattern.compile("stderr  : .*FINE : processed mutation in (\\d+) ms");

  /**
   * A class is one unit of PIT: one minion runs its mutants one after another, and a new minion goes on with the rest
   * after one that never ends. Its seconds are those from its first mutant's start to its last verdict, which hold its
   * mutants, its timeouts and its minions' restarts, plus one start of a minion before its first mutant: the mean of
   * its restarts (the time from a minion's abnormal exit to the class's next mutant), or its slowest mutant when it had
   * none. A nested class's seconds go to its top-level class.
   */
  static int weights(String run, Path log) throws IOException {
    // first start, last verdict, restart sum, restarts, slowest ms, a mutant started without its verdict yet (1)
    Map<String, long[]> perClass = new HashMap<>();
    long now = -1, day = 0, lastExit = -1;
    String lastDetected = null;
    Set<String> awaitingRestart = new HashSet<>();
    try (BufferedReader in = Files.newBufferedReader(log, StandardCharsets.UTF_8)) {
      for (String line; (line = in.readLine()) != null; ) {
        Matcher t = TIME.matcher(line);
        if (t.find()) {
          long s = (Integer.parseInt(t.group(1)) % 12 + (t.group(4).equals("P") ? 12 : 0)) * 3600L
              + Integer.parseInt(t.group(2)) * 60L + Integer.parseInt(t.group(3)) + day;
          if (now >= 0 && s < now - 12 * 3600) {
            day += 24 * 3600;
            s += 24 * 3600;
          }
          now = s;
        }
        if (EXITED.matcher(line).find()) {
          // The minion that exited ran one of the classes with a mutant in flight: the one whose next line is a start.
          lastExit = now;
          perClass.forEach((clazz, c) -> {
            if (c[5] == 1) awaitingRestart.add(clazz);
          });
          continue;
        }
        Matcher m = STARTED.matcher(line);
        if (m.find()) {
          long[] c = perClass.computeIfAbsent(m.group(1), k -> new long[] {-1, -1, 0, 0, 0, 0});
          if (c[0] < 0) c[0] = now;
          if (awaitingRestart.remove(m.group(1))) {
            c[2] += now - lastExit;
            c[3]++;
          }
          c[5] = 1;
          continue;
        }
        m = DETECTED.matcher(line);
        if (m.find()) {
          lastDetected = m.group(1);
          awaitingRestart.remove(lastDetected);
          long[] c = perClass.get(lastDetected);
          if (c != null) {
            c[1] = now;
            c[5] = 0;
          }
          continue;
        }
        m = PROCESSED.matcher(line);
        if (m.find() && lastDetected != null && perClass.containsKey(lastDetected)) {
          long[] c = perClass.get(lastDetected);
          c[4] = Math.max(c[4], Long.parseLong(m.group(1)));
        }
      }
    }
    Map<String, Long> seconds = new TreeMap<>();
    for (Map.Entry<String, long[]> e : perClass.entrySet()) {
      long[] c = e.getValue();
      long start = c[3] > 0 ? Math.round((double) c[2] / c[3]) : Math.round(c[4] / 1000.0);
      long span = c[1] >= c[0] ? c[1] - c[0] : 0;
      int nested = e.getKey().indexOf('$');
      seconds.merge(nested < 0 ? e.getKey() : e.getKey().substring(0, nested), span + start, Long::sum);
    }
    seconds.forEach((clazz, s) -> System.out.println(run + "\t" + clazz + "\t" + Math.max(1, s)));
    return 0;
  }
}
