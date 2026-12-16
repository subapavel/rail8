package dev.rail8.jq.oracle.compile;

import static java.nio.charset.StandardCharsets.UTF_8;

import dev.rail8.jq.Bindings;
import dev.rail8.jq.JqCompileException;
import dev.rail8.jq.JqEngine;
import dev.rail8.jq.JqFilter;
import dev.rail8.jq.JqFilterException;
import dev.rail8.jq.JqSyntaxException;
import dev.rail8.jq.JqTermination;
import dev.rail8.jq.JsonDoc;
import dev.rail8.jq.JsonWriter;
import dev.rail8.jq.Limits;
import dev.rail8.jq.OutputOptions;
import dev.rail8.jq.Workspace;
import dev.rail8.jq.cli.Invocation;
import dev.rail8.jq.cli.Main;
import dev.rail8.jq.host.Host;
import dev.rail8.jq.oracle.diff.CaseDirectory;
import dev.rail8.jq.oracle.diff.DiffCase;
import dev.rail8.jq.oracle.diff.Outcome;
import dev.rail8.jq.oracle.jqtest.JqTestCase;
import dev.rail8.jq.query.compile.CompileMode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The compile-mode oracle's reach into the engine: the one class that reaches the
 * engine-internal switch, by reflection on the package-private {@code JqEngine.Builder.compileMode(CompileMode)}, on
 * the class path. A reflective failure is an {@link IllegalStateException}, never a second optimised run; renaming the
 * switch is a change to this class. It lives with the tests because the oracle module does not read jq-core.
 *
 * <p>A run goes through the command line's in-process entry for a differential case, or through the public API for a
 * jqtest case, and ends as a {@link Run}. An API run's outcome is this oracle's own encoding, compared between the two
 * modes only: each result as one compact line on stdout; a compile error as exit code 3 and its message; a filter
 * error as 5 and its value's JSON; an invalid input as 5 and the reader's message.
 */
final class CompileModes {

  private CompileModes() {}

  /**
   * {@link Limits#embedded()} without the deadline and the regex match time, so a slower mode cannot disagree by timing,
   * and with jq's recursion depth from {@link Limits#cli()}, so deep recursion is compared with jq's.
   */
  static Limits limits() {
    Limits e = Limits.embedded();
    return new Limits(
        e.steps(), Limits.UNLIMITED_TIME, e.nestingDepth(), Limits.cli().recursionDepth(), e.bytesBuilt(), e.bytesWritten(), Limits.UNLIMITED_TIME, e.stackBytes());
  }

  /**
   * The hook that gives a builder this oracle's {@link #limits()} and {@code mode}.
   *
   * @throws IllegalStateException when the switch is not there, or when the hook runs and the switch fails
   */
  static UnaryOperator<JqEngine.Builder> hook(CompileMode mode) {
    return new Hook(method(JqEngine.Builder.class, "compileMode", CompileMode.class), mode, limits());
  }

  /**
   * The hook of the trampoline run (F-58, ADR-0046): the conservative compile with this oracle's {@link #limits()} but
   * {@code stackBytes} 0, so main and every body run on the trampoline. It is a run setting, not a compile mode.
   *
   * @throws IllegalStateException as {@link #hook}
   */
  static UnaryOperator<JqEngine.Builder> trampoline() {
    return new Hook(method(JqEngine.Builder.class, "compileMode", CompileMode.class), CompileMode.CONSERVATIVE, trampolineLimits());
  }

  /**
   * The hook of {@code mode} with this oracle's limits but {@code stackBytes} 0, so main and every body run on the
   * trampoline. Under the optimised compile it runs the heap forms of the updates that walk their left side in place.
   *
   * @throws IllegalStateException as {@link #hook}
   */
  static UnaryOperator<JqEngine.Builder> stackZero(CompileMode mode) {
    return new Hook(method(JqEngine.Builder.class, "compileMode", CompileMode.class), mode, trampolineLimits());
  }

  /**
   * One of this oracle's hooks: it gives a builder {@code limits} and {@code mode} through {@code compileMode}, the
   * switch, so a case's {@code limit recursion-depth} can replace the budget of exactly those limits.
   */
  private record Hook(Method compileMode, CompileMode mode, Limits limits) implements UnaryOperator<JqEngine.Builder> {
    @Override
    public JqEngine.Builder apply(JqEngine.Builder b) {
      try {
        return (JqEngine.Builder) compileMode.invoke(b.limits(limits), mode);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("the compile-mode switch JqEngine.Builder.compileMode(CompileMode) failed for " + mode, e);
      }
    }

    /** This hook with a recursion-depth budget of {@code depth} (ADR-0047 #118). */
    Hook recursionDepth(long depth) {
      Limits l = limits;
      return new Hook(compileMode, mode, new Limits(l.steps(), l.deadline(), l.nestingDepth(), Math.toIntExact(depth), l.bytesBuilt(), l.bytesWritten(), l.regexMatchTime(), l.stackBytes()));
    }
  }

  /**
   * The hook of a run of {@code c} under {@code hook}: for a case with {@code limit recursion-depth} (ADR-0047 #118), the
   * same hook with that budget, in every mode's run.
   *
   * @throws IllegalArgumentException when the case has the key and {@code hook} is not one of this oracle's, whose
   *     limits it could replace
   */
  static UnaryOperator<JqEngine.Builder> limited(DiffCase c, UnaryOperator<JqEngine.Builder> hook) {
    if (c.recursionDepth() == null) return hook;
    if (!(hook instanceof Hook h)) {
      throw new IllegalArgumentException("case " + c.id() + " has limit recursion-depth, which only a hook of CompileModes applies");
    }
    return h.recursionDepth(c.recursionDepth());
  }

  /** The trampoline run's limits: this oracle's {@link #limits()} with {@code stackBytes} 0. */
  static Limits trampolineLimits() {
    Limits l = limits();
    return new Limits(l.steps(), l.deadline(), l.nestingDepth(), l.recursionDepth(), l.bytesBuilt(), l.bytesWritten(), l.regexMatchTime(), 0);
  }

  /** The compile mode of {@code engine}, read back through the package-private {@code JqEngine.compileMode()}. */
  static CompileMode modeOf(JqEngine engine) throws ReflectiveOperationException {
    return (CompileMode) method(JqEngine.class, "compileMode").invoke(engine);
  }

  /**
   * The declared method {@code name} of {@code owner}, made accessible.
   *
   * @throws IllegalStateException when there is none or it cannot be made accessible
   */
  static Method method(Class<?> owner, String name, Class<?>... parameters) {
    try {
      Method m = owner.getDeclaredMethod(name, parameters);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("the compile-mode oracle cannot reach " + owner.getName() + "." + name, e);
    }
  }

  /**
   * Runs a differential case through {@link Main#run(Invocation, UnaryOperator)}, in a fresh working directory, under
   * its {@code limit recursion-depth} when it has one ({@link #limited}).
   *
   * @throws IllegalArgumentException as {@link #limited}, before the run
   */
  static Run cli(DiffCase c, Path scratch, UnaryOperator<JqEngine.Builder> hook) {
    UnaryOperator<JqEngine.Builder> run = limited(c, hook);
    try (CaseDirectory dir = CaseDirectory.of(c.files(), scratch)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      Invocation invocation = new Invocation(c.args(), c.environment(dir.path()), dir.path(), new ByteArrayInputStream(c.stdin()), out, err);
      try {
        int rc = Main.run(invocation, run);
        return new Run.Ended(new Outcome(rc, out.toByteArray(), err.toByteArray()));
      } catch (JqTermination t) {
        return termination(t, () -> new Outcome(t.exitCode(), out.toByteArray(), err.toByteArray()));
      } catch (RuntimeException e) {
        return new Run.Threw(e);
      }
    }
  }

  /** Runs a jqtest case through the public API with {@link Host#sandboxed()}; a FAIL case only compiles. */
  static Run api(JqTestCase c, UnaryOperator<JqEngine.Builder> hook) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      JqEngine engine = hook.apply(JqEngine.builder().host(Host.sandboxed())).build();
      JqFilter filter;
      try {
        filter = engine.compile(c.program());
      } catch (JqCompileException e) {
        return ended(3, out, e.getMessage());
      }
      if (c.mode() != JqTestCase.Mode.RESULTS) return ended(0, out, "");
      Workspace workspace = engine.newWorkspace();
      try (JsonDoc doc = workspace.read(MemorySegment.ofArray(c.input().getBytes(UTF_8)))) {
        // The error value and a halt's value are read while the document is open.
        try {
          filter.run(doc.root(), Bindings.builder().build(), JsonWriter.sink(workspace, out, OutputOptions.compact()), workspace);
          return ended(0, out, "");
        } catch (JqFilterException e) {
          return ended(5, out, e.value().toJson());
        } catch (JqTermination t) {
          return termination(t, () -> new Outcome(t.exitCode(), out.toByteArray(), t.value().toJson().getBytes(UTF_8)));
        }
      }
    } catch (JqSyntaxException e) {
      return ended(5, out, e.getMessage());
    } catch (RuntimeException e) {
      return new Run.Threw(e);
    }
  }

  /**
   * A halt ends the run with {@code halted}, compared like any result; every other termination (budget, stack, cancel,
   * stale view) leaves the case out.
   */
  static Run termination(JqTermination t, Supplier<Outcome> halted) {
    if (t.cause() == JqTermination.Cause.HALT) return new Run.Ended(halted.get());
    return new Run.Terminated(t.cause() + (t.budget() == null ? "" : " " + t.budget()));
  }

  private static Run ended(int rc, ByteArrayOutputStream out, String stderr) {
    return new Run.Ended(new Outcome(rc, out.toByteArray(), stderr.getBytes(UTF_8)));
  }
}
