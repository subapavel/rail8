package dev.rail8.jq;

import static dev.rail8.jq.RunBudgets.NONE;
import static dev.rail8.jq.RunBudgets.read;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import dev.rail8.jq.RunBudgets.Results;
import dev.rail8.jq.query.compile.CompileMode;
import dev.rail8.jq.value.JqNull;
import dev.rail8.jq.value.JqValue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Updates never change what they read but did not build: a constant of the filter, a host variable's value built by an
 * earlier run, and the input document, across many runs of one filter and across two threads that run it at once on the
 * same document and the same host variable, in every compile mode. Each run gives the same results, and afterwards the
 * document, its bytes and the host variable read as before.
 */
class SharedInputsTest {

  /** The input document every run reads. */
  private static final String DOCUMENT = "{\"a\":[1,2],\"b\":{\"c\":[3,4]}}";

  /** The text of the host variable {@code $x}: a value the host took from an earlier run's error. */
  private static final String X = "[[1,2],{\"a\":[3]}]";

  /** Updates of the input, of {@code $x} and of a constant, each followed by what it updated. */
  private static final String FILTER =
      "(.a[] |= .+1), (.a[0] = 9), del(.b.c[0]), (.b.c += [5]), ($x | .[0][] |= .+1), ($x | .[1].a[0] = 9),"
          + " ($x | del(.[0][0])), ([[1,2],[3]] as $c | ($c | .[0][0] |= 9), $c), (.b | .c[1:] |= [7]),"
          + " [foreach (1,2) as $i ($x; .[0][0] |= .+$i)], [foreach (1,2) as $i (.; .a[0] |= .+$i)],"
          + " (reduce (1,2) as $i ($x; .[1].a += [$i])), $x, .";

  /**
   * jq-ref 1.8.2's results of {@link #FILTER} on {@link #DOCUMENT} with {@code --argjson x} {@link #X}, observed
   * 2026-12-14.
   */
  private static final List<String> EXPECTED =
      List.of(
          "{\"a\":[2,3],\"b\":{\"c\":[3,4]}}",
          "{\"a\":[9,2],\"b\":{\"c\":[3,4]}}",
          "{\"a\":[1,2],\"b\":{\"c\":[4]}}",
          "{\"a\":[1,2],\"b\":{\"c\":[3,4,5]}}",
          "[[2,3],{\"a\":[3]}]",
          "[[1,2],{\"a\":[9]}]",
          "[[2],{\"a\":[3]}]",
          "[[9,2],[3]]",
          "[[1,2],[3]]",
          "{\"c\":[3,7]}",
          "[[[2,2],{\"a\":[3]}],[[4,2],{\"a\":[3]}]]",
          "[{\"a\":[2,2],\"b\":{\"c\":[3,4]}},{\"a\":[4,2],\"b\":{\"c\":[3,4]}}]",
          "[[1,2],{\"a\":[3,1,2]}]",
          X,
          DOCUMENT);

  /** The runs of each thread. */
  private static final int RUNS = 200;

  @ParameterizedTest
  @EnumSource(CompileMode.class)
  void sharedInputsNeverChange(CompileMode mode) throws InterruptedException {
    JqEngine engine = JqEngine.builder().compileMode(mode).build();
    byte[] bytes = DOCUMENT.getBytes(UTF_8);
    byte[] before = bytes.clone();
    JqValue document = read(engine.newWorkspace(), bytes).root();
    JqValue x = builtByAnEarlierRun(engine);
    JqFilter filter = engine.compile(FILTER, Set.of("x"));
    Bindings bindings = Bindings.builder().put("x", x).build();
    List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

    List<Thread> threads = new ArrayList<>();
    for (int t = 0; t < 2; t++) {
      threads.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      Workspace workspace = engine.newWorkspace();
                      for (int run = 0; run < RUNS; run++) {
                        Results results = new Results();
                        filter.run(document, bindings, results, workspace);
                        assertThat(results.values.stream().map(JqValue::toJson).toList()).as("run %d under %s", run, mode).isEqualTo(EXPECTED);
                      }
                    } catch (Throwable e) {
                      failures.add(e);
                    }
                  }));
    }
    for (Thread thread : threads) thread.join();

    assertThat(failures).as("the failures of both threads under %s", mode).isEmpty();
    assertThat(document.toJson()).as("the document after the runs under %s", mode).isEqualTo(DOCUMENT);
    assertThat(bytes).as("the document's bytes after the runs under %s", mode).isEqualTo(before);
    assertThat(x.toJson()).as("$x after the runs under %s", mode).isEqualTo(X);
  }

  /** {@link #X} as the host has it after an earlier run raised it: a value the engine built, detached. */
  private static JqValue builtByAnEarlierRun(JqEngine engine) {
    return assertThatExceptionOfType(JqFilterException.class)
        .isThrownBy(() -> engine.compile(X + " | error").run(JqNull.NULL, NONE, new Results(), engine.newWorkspace()))
        .actual()
        .value();
  }
}
