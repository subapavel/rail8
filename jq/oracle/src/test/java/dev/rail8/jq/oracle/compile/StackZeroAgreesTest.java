package dev.rail8.jq.oracle.compile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import dev.rail8.jq.oracle.RunnerThread;
import dev.rail8.jq.oracle.diff.Corpus;
import dev.rail8.jq.oracle.diff.DiffCase;
import dev.rail8.jq.oracle.diff.Verdict;
import dev.rail8.jq.query.compile.CompileMode;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The optimised compile gives the same output and error with {@code stackBytes} 0 as with its default stack, on every
 * case of the generated path family gen/paths-v1 and of path-walk, the updates whose left side is walked in place. The
 * trampoline run of the compile-mode oracle is conservative, so it never runs the heap forms of those updates; this
 * test does.
 */
class StackZeroAgreesTest {

  @TempDir Path scratch;

  /** The cases: every case of gen/paths-v1 and path-walk. */
  static List<DiffCase> cases() {
    return Corpus.cases().stream().map(e -> e.c()).filter(c -> c.id().startsWith("gen/paths-v1/") || c.id().startsWith("path-walk/")).toList();
  }

  @TestFactory
  Stream<DynamicTest> theOptimisedCompileAgreesOnTheTrampoline() {
    return cases().stream()
        .map(
            c ->
                dynamicTest(
                    c.id(),
                    () -> {
                      Run stack = RunnerThread.call(() -> CompileModes.cli(c, scratch, CompileModes.hook(CompileMode.OPTIMISED)));
                      Run heap = RunnerThread.call(() -> CompileModes.cli(c, scratch, CompileModes.stackZero(CompileMode.OPTIMISED)));
                      Verdict v = CompileModeRunner.judge(c.id(), stack, "trampoline", heap, c.recursionDepth() != null);
                      assertThat(v.kind()).as("%s optimised with stackBytes 0 against its default stack: %s%n%s", c.id(), v.detail(), v.diff()).isEqualTo(Verdict.Kind.PASS);
                    }));
  }

  @Test
  void theCasesCoverBothFamilies() {
    List<String> ids = cases().stream().map(DiffCase::id).toList();
    assertThat(ids.stream().filter(id -> id.startsWith("gen/paths-v1/"))).as("the gen/paths-v1 cases").hasSizeGreaterThan(1000);
    assertThat(ids.stream().filter(id -> id.startsWith("path-walk/"))).as("the path-walk cases").hasSizeGreaterThan(30);
  }
}
