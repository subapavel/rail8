package dev.rail8.jq.oracle.compile;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import dev.rail8.jq.Bindings;
import dev.rail8.jq.JqCompileException;
import dev.rail8.jq.JqEngine;
import dev.rail8.jq.JqFilter;
import dev.rail8.jq.JqFilterException;
import dev.rail8.jq.JqSyntaxException;
import dev.rail8.jq.JqTermination;
import dev.rail8.jq.JsonDoc;
import dev.rail8.jq.Workspace;
import dev.rail8.jq.host.Host;
import dev.rail8.jq.oracle.RunnerThread;
import dev.rail8.jq.oracle.diff.Corpus;
import dev.rail8.jq.oracle.diff.DiffCase;
import dev.rail8.jq.oracle.jqtest.JqTestCase;
import dev.rail8.jq.oracle.jqtest.JqTestCorpus;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.value.JqValue;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * A result the host keeps never changes later in the run: a sink keeps every result and its text as it was emitted, and
 * once the run has ended, by its end, an error or a termination, each kept result still reads as that text. It runs
 * every jqtest case that has results and every differential and generated case whose command line is {@code -c} and the
 * filter and whose stdin is one document, through the public API, under the optimised and the conservative compile,
 * the two whose updates write in place.
 */
class KeptResultsTest {

  /** The compiles whose updates write in place what they built. */
  private static final List<CompileMode> MODES = List.of(CompileMode.OPTIMISED, CompileMode.CONSERVATIVE);

  /** One case run through the API: its id, its program and its input's bytes. */
  record Case(String id, String program, byte[] input) {}

  @TestFactory
  Stream<DynamicTest> keptResultsNeverChange() {
    return cases().stream()
        .map(
            c ->
                dynamicTest(
                    c.id(),
                    () -> {
                      for (CompileMode mode : MODES) {
                        List<String> changed = RunnerThread.call(() -> changed(c, CompileModes.hook(mode)));
                        assertThat(changed).as("the kept results of %s that changed under %s", c.id(), mode).isEmpty();
                      }
                    }));
  }

  /**
   * The cases cover the differential cases of updates that write in place and the generated path cases: every case of
   * the families own-owner, gen/paths-v1 and gen/ownership-v1 runs.
   */
  @Test
  void theCasesCoverTheUpdateFamilies() {
    List<String> run = cases().stream().map(Case::id).toList();
    List<String> families =
        Corpus.cases().stream().map(e -> e.c().id()).filter(id -> id.startsWith("own-owner/") || id.startsWith("gen/paths-v1/") || id.startsWith("gen/ownership-v1/"))
            .toList();
    assertThat(families.stream().filter(id -> id.startsWith("gen/ownership-v1/"))).as("the cases of gen/ownership-v1").hasSizeGreaterThan(1000);
    assertThat(families).as("the cases of the three families").hasSizeGreaterThan(100);
    assertThat(run).as("the cases run").containsAll(families);
  }

  /** Every jqtest case with results, and every differential case of {@code -c}, a filter and one document. */
  static List<Case> cases() {
    List<Case> all = new ArrayList<>();
    for (JqTestCase c : JqTestCorpus.cases()) {
      if (c.mode() == JqTestCase.Mode.RESULTS && oneDocument(c.input().getBytes(UTF_8))) all.add(new Case(c.id(), c.program(), c.input().getBytes(UTF_8)));
    }
    for (var e : Corpus.cases()) {
      DiffCase c = e.c();
      if (c.args().size() == 2 && c.args().get(0).equals("-c") && c.recursionDepth() == null && oneDocument(c.stdin())) {
        all.add(new Case(c.id(), c.args().get(1), c.stdin()));
      }
    }
    return all;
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

  /**
   * Runs {@code c} under {@code hook} with a sink that keeps every result, and gives each kept result whose text after
   * the run differs from its text at its emit, as "result i: emitted -> now"; a program that does not compile gives
   * none.
   */
  private static List<String> changed(Case c, UnaryOperator<JqEngine.Builder> hook) {
    JqEngine engine = hook.apply(JqEngine.builder().host(Host.sandboxed())).build();
    JqFilter filter;
    try {
      filter = engine.compile(c.program());
    } catch (JqCompileException e) {
      return List.of();
    }
    Workspace workspace = engine.newWorkspace();
    List<JqValue> kept = new ArrayList<>();
    List<String> emitted = new ArrayList<>();
    try (JsonDoc doc = workspace.read(MemorySegment.ofArray(c.input()))) {
      try {
        filter.run(
            doc.root(),
            Bindings.builder().build(),
            v -> {
              kept.add(v);
              emitted.add(v.toJson());
              return true;
            },
            workspace);
      } catch (JqFilterException | JqTermination | JqSyntaxException ended) {
        // The results kept before the end are compared all the same.
      }
      List<String> changed = new ArrayList<>();
      for (int i = 0; i < kept.size(); i++) {
        String now = kept.get(i).toJson();
        if (!now.equals(emitted.get(i))) changed.add("result " + i + ": " + emitted.get(i) + " -> " + now);
      }
      return changed;
    }
  }
}
