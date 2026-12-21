package dev.rail8.jq;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.jq.host.Host;
import dev.rail8.jq.internal.op.PathEdits;
import dev.rail8.jq.internal.parse.Parser;
import dev.rail8.jq.internal.parse.Resolver;
import dev.rail8.jq.internal.value.BuiltArray;
import dev.rail8.jq.internal.value.BuiltObject;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.query.compile.Compiler;
import dev.rail8.jq.query.ir.Program;
import dev.rail8.jq.query.run.Edit;
import dev.rail8.jq.query.run.FilterException;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.PathFormat;
import dev.rail8.jq.query.run.RunState;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * An update's own owner stamps a container it holds in one slot only: at each end of an update under an owner, of
 * a walking update ({@code PathFormat.end}) and of a tracked one ({@code Edit.end}), every container stamped with that
 * owner that the root reaches is the root itself, or is held in exactly one slot of one container, and that container
 * is stamped with the owner too. The owned delete leans on it to keep its deletes without a table when every key is
 * plain. The check runs on every differential case of the oracle's resources whose command line is {@code -c} and the
 * filter, with one document as its input, the generated families included, and on filters whose right side or input
 * holds one value in two places, under the optimised and the conservative compile, the two that write in place. Each
 * filter is compiled with every path format of its IR replaced by a format that checks before each end.
 */
class OwnerSlotsTest {
  /** The compiles whose updates write in place. */
  private static final List<CompileMode> MODES = List.of(CompileMode.OPTIMISED, CompileMode.CONSERVATIVE);

  /** Filters whose right side or input holds one value in two places, each run on null. */
  private static final List<String> SHARED =
      List.of(
          "[[1,2],[3,4]] | .[][] |= .",
          "[[1,2],[3,4]] | .[][] |= [.,.]",
          "[[1,2],[3,4]] | .[] |= [.,.] | .[][] |= (if type == \"array\" then .[0] else empty end)",
          "[1,2] as $outer | [[1,2],[3,4]] | .[] |= $outer | .[][] |= (if . == 1 then empty else . end)",
          "[1,2] as $outer | [[1,2],[3,4]] | (.[0], .[1]) |= $outer | (.[0][0], .[1][1]) |= empty",
          "{a:[1,2]} | (.a, .) |= [.,.]",
          "{a:[1,2]} | (.a, .) |= [.,.] | .[][][] |= (if . == 1 then empty else . end)",
          "[1,2] as $x | {a:$x, b:$x} | .[][] |= (if . == 1 then empty else . end)",
          "[1,2] as $x | {a:$x, b:$x} | (.a[0], .b[1]) |= empty",
          "[1,2] as $x | {a:$x, b:$x} | (.a[0] |= 9) | (.a[1], .b[0]) |= empty",
          "[[1,2]] as $x | [$x, $x] | .[][][] |= (if . == 1 then empty else . end)",
          "[range(10) | [., .]] as $x | $x | .[][] |= (if . % 2 == 0 then empty else . end), $x");

  @Test
  void anOwnedContainerIsHeldInOneSlotAtEveryEnd() {
    List<String[]> cases = new ArrayList<>();
    for (String filter : SHARED) {
      cases.add(new String[] {"shared: " + filter, filter, "null"});
    }
    cases.addAll(caseFiles());
    Checks checks = new Checks();
    for (String[] c : cases) {
      for (CompileMode mode : MODES) {
        checks.where = c[0] + " under " + mode;
        run(c[1], c[2], mode, checks);
      }
    }
    assertThat(checks.failures).as("the ends where an owned container was held in two slots or under an unstamped one").isEmpty();
    assertThat(cases).as("the cases run").hasSizeGreaterThan(5000);
    assertThat(checks.walking).as("the walking ends checked under an owner").isGreaterThan(1000);
    assertThat(checks.tracked).as("the tracked ends checked under an owner").isGreaterThan(1000);
  }

  /** Runs {@code filter} on {@code input} compiled in {@code mode} with the checking path format. */
  private static void run(String filter, String input, CompileMode mode, Checks checks) {
    JqFilter compiled;
    try {
      Resolver.Resolved resolved = Resolver.resolved(Parser.parse(filter), List.of());
      Resolver.Resolved checked = new Resolver.Resolved((Program) rewrite(resolved.program(), new Checking(checks)), resolved.names());
      compiled = new JqFilter(Compiler.compile(checked.program(), 0, mode), checked, Limits.embedded(), Host.sandboxed(), List.of());
    } catch (JqCompileException e) {
      return;
    }
    Workspace workspace = JqEngine.builder().build().newWorkspace();
    try (JsonDoc doc = workspace.read(MemorySegment.ofArray(input.getBytes(UTF_8)))) {
      compiled.run(doc.root(), Bindings.builder().build(), v -> true, workspace);
    } catch (JqFilterException | JqTermination | JqSyntaxException ended) {
      // The ends before it were checked all the same.
    }
  }

  /** {@code node} with every path format in it replaced by {@code format}: the IR is records all the way down. */
  private static Object rewrite(Object node, PathFormat format) {
    if (node instanceof PathFormat) {
      return format;
    }
    if (node instanceof List<?> list) {
      List<Object> out = new ArrayList<>(list.size());
      for (Object each : list) {
        out.add(rewrite(each, format));
      }
      return Collections.unmodifiableList(out);
    }
    if (node == null || !node.getClass().isRecord() || !node.getClass().getPackageName().equals(Program.class.getPackageName())) {
      return node;
    }
    RecordComponent[] parts = node.getClass().getRecordComponents();
    Object[] values = new Object[parts.length];
    Class<?>[] types = new Class<?>[parts.length];
    try {
      for (int i = 0; i < parts.length; i++) {
        values[i] = rewrite(parts[i].getAccessor().invoke(node), format);
        types[i] = parts[i].getType();
      }
      Constructor<?> canonical = node.getClass().getDeclaredConstructor(types);
      return canonical.newInstance(values);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot rebuild " + node.getClass(), e);
    }
  }

  /** What the checks found: each failure, and how many ends of each form were checked under an owner. */
  private static final class Checks {
    final List<String> failures = new ArrayList<>();
    String where;
    int walking;
    int tracked;

    /** Checks the one-slot rule for {@code o} on {@code root}. */
    void check(Owner o, Object root, String form) {
      Map<Object, Integer> slots = new IdentityHashMap<>();
      Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
      Deque<Object> open = new ArrayDeque<>();
      open.push(root);
      seen.add(root);
      while (!open.isEmpty()) {
        Object container = open.pop();
        for (Object member : members(container)) {
          if (stamped(member, o)) {
            if (!stamped(container, o)) {
              failures.add(where + ", " + form + ": " + json(member) + " stamped, under the unstamped " + json(container));
            }
            if (slots.merge(member, 1, Integer::sum) > 1 || member == root) {
              failures.add(where + ", " + form + ": " + json(member) + " stamped, held in two slots");
            }
          }
          if (seen.add(member)) {
            open.push(member);
          }
        }
      }
    }
  }

  /** The members of a built array or object; none of any other value, which holds no built value. */
  private static List<Object> members(Object v) {
    List<Object> out = new ArrayList<>();
    if (v instanceof BuiltArray array) {
      for (int i = 0; i < array.length(); i++) {
        out.add(array.get(i));
      }
    } else if (v instanceof BuiltObject object) {
      for (int i = 0; i < object.size(); i++) {
        out.add(object.value(i));
      }
    }
    return out;
  }

  private static boolean stamped(Object v, Owner o) {
    return (v instanceof BuiltArray a && a.stampedBy(o)) || (v instanceof BuiltObject b && b.stampedBy(o));
  }

  private static String json(Object v) {
    String text = ((dev.rail8.jq.value.JqValue) v).toJson();
    return text.length() > 80 ? text.substring(0, 80) + "…" : text;
  }

  /** {@link PathEdits#FORMAT}, checking the one-slot rule before each end under an owner. */
  private static final class Checking implements PathFormat {
    private static final PathEdits FORMAT = PathEdits.FORMAT;

    private final Checks checks;

    Checking(Checks checks) {
      this.checks = checks;
    }

    @Override
    public Object value(RunState s, dev.rail8.jq.query.run.Path p) {
      return FORMAT.value(s, p);
    }

    @Override
    public FilterException invalid(RunState s, Object result) {
      return FORMAT.invalid(s, result);
    }

    @Override
    public Edit modify(RunState s, Object root) {
      return checked(FORMAT.modify(s, root));
    }

    @Override
    public Edit assign(RunState s, Object root) {
      return checked(FORMAT.assign(s, root));
    }

    @Override
    public Object enter(RunState s, Owner o, Object level, boolean inPlaceAbove) {
      return FORMAT.enter(s, o, level, inPlaceAbove);
    }

    @Override
    public Object put(RunState s, Owner o, Object entered, Object key, Object v) {
      return FORMAT.put(s, o, entered, key, v);
    }

    @Override
    public Object keep(RunState s, Object deletes, dev.rail8.jq.query.run.Path p) {
      return FORMAT.keep(s, deletes, p);
    }

    @Override
    public Object end(RunState s, Owner o, Object root, Object deletes) {
      if (o != Owner.NONE) {
        checks.walking++;
        checks.check(o, root, "a walking end");
      }
      return FORMAT.end(s, o, root, deletes);
    }

    /** {@code edit}, checking the one-slot rule on its root before its end under an owner. */
    private Edit checked(Edit edit) {
      return new Edit() {
        @Override
        public Object get(RunState s, dev.rail8.jq.query.run.Path p) {
          return edit.get(s, p);
        }

        @Override
        public void set(RunState s, Owner o, dev.rail8.jq.query.run.Path p, Object v) {
          edit.set(s, o, p, v);
        }

        @Override
        public void delete(RunState s, dev.rail8.jq.query.run.Path p) {
          edit.delete(s, p);
        }

        @Override
        public Object end(RunState s, Owner o) {
          if (o != Owner.NONE) {
            checks.tracked++;
            checks.check(o, root(edit), "a tracked end");
          }
          return edit.end(s, o);
        }
      };
    }

    /** The root an edit holds: its field {@code root}. */
    private static Object root(Edit edit) {
      try {
        Field root = edit.getClass().getDeclaredField("root");
        root.setAccessible(true);
        return root.get(edit);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("cannot read the root of " + edit.getClass(), e);
      }
    }
  }

  /**
   * Every case of the oracle's differential files, the generated ones included, whose command line is {@code -c} and
   * the filter and whose stdin is one document: its id, its filter and its stdin.
   */
  private static List<String[]> caseFiles() {
    Path dir = Path.of(System.getProperty("user.dir")).resolve("../oracle/src/test/resources/diff").normalize();
    List<String[]> cases = new ArrayList<>();
    try (Stream<Path> files = Files.walk(dir)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".cases")).sorted().toList()) {
        cases.addAll(cases(Files.readAllLines(file, UTF_8)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return cases;
  }

  /** The cases of one file that run {@code -c} and a filter, and nothing else, on one document. */
  private static List<String[]> cases(List<String> lines) {
    List<String[]> cases = new ArrayList<>();
    String id = null;
    List<String> args = new ArrayList<>();
    byte[] stdin = null;
    boolean other = false;
    for (String line : lines) {
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      int space = line.indexOf(' ');
      String key = space < 0 ? line : line.substring(0, space);
      String value = space < 0 ? "" : line.substring(space + 1);
      switch (key) {
        case "case" -> {
          id = value;
          args = new ArrayList<>();
          stdin = null;
          other = false;
        }
        case "arg", "filter" -> args.add(new String(unescape(value), UTF_8));
        case "stdin" -> stdin = unescape(value);
        case "end" -> {
          if (!other && args.size() == 2 && args.get(0).equals("-c") && stdin != null && oneDocument(stdin)) {
            cases.add(new String[] {id, args.get(1), new String(stdin, UTF_8)});
          }
        }
        default -> other = true;
      }
    }
    return cases;
  }

  /** The case format's escapes: {@code \n}, {@code \t}, {@code \\} and {@code \xHH}. */
  private static byte[] unescape(String value) {
    byte[] in = value.getBytes(UTF_8);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < in.length; i++) {
      if (in[i] != '\\') {
        out.write(in[i]);
        continue;
      }
      char next = (char) in[++i];
      switch (next) {
        case 'n' -> out.write('\n');
        case 't' -> out.write('\t');
        case '\\' -> out.write('\\');
        case 'x' -> {
          out.write(Integer.parseInt(new String(in, i + 1, 2, UTF_8), 16));
          i += 2;
        }
        default -> throw new IllegalArgumentException("an escape the case format does not have: \\" + next);
      }
    }
    return out.toByteArray();
  }

  /** The Workspace that tells one document from other inputs. */
  private static final Workspace READER = JqEngine.builder().build().newWorkspace();

  /** Whether {@code bytes} are exactly one JSON document. */
  private static boolean oneDocument(byte[] bytes) {
    try {
      READER.read(MemorySegment.ofArray(bytes)).close();
      return true;
    } catch (JqSyntaxException e) {
      return false;
    }
  }
}
