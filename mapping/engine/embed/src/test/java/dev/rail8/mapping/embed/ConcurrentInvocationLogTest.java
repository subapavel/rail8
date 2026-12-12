package dev.rail8.mapping.embed;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.TRACE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class ConcurrentInvocationLogTest {
  @Test
  void oneCompiledMappingInterleavesTwoInvocationContextsInsideTheSameRuntime() throws Exception {
    Mapping mapping = MappingTest.compile("format-num-zero.mapping.json");
    var overlap = new CyclicBarrier(2);
    var trace = new Lines(TRACE, overlap);
    var debug = new Lines(DEBUG, overlap);
    byte[] input = "<Orders><Order><Line><Qty>7</Qty></Line></Order></Orders>".getBytes(UTF_8);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var first =
          threads.submit(
              () -> mapping.run(input, 1000, OffsetDateTime.parse("2026-01-01T00:00Z"), trace));
      var second =
          threads.submit(
              () -> mapping.run(input, 1000, OffsetDateTime.parse("2026-02-02T00:00Z"), debug));
      assertEquals(
          new String(first.get(10, TimeUnit.SECONDS), UTF_8),
          new String(second.get(10, TimeUnit.SECONDS), UTF_8));
    }
    assertEquals(1, trace.traceEvaluations);
    assertEquals(0, debug.traceEvaluations);
    assertTrue(trace.lines.stream().anyMatch(line -> line.contains("2026-01-01")));
    assertTrue(debug.lines.stream().noneMatch(line -> line.contains("2026-01-01")));
    assertTrue(debug.lines.stream().anyMatch(line -> line.contains("2026-02-02")));
  }

  static final class Lines implements System.Logger {
    final Level threshold;
    final CyclicBarrier overlap;
    final List<String> lines = new ArrayList<>();
    int traceEvaluations;

    Lines(Level threshold, CyclicBarrier overlap) {
      this.threshold = threshold;
      this.overlap = overlap;
    }

    @Override
    public String getName() {
      return "test";
    }

    @Override
    public boolean isLoggable(Level level) {
      if (level == TRACE) {
        try {
          overlap.await(5, TimeUnit.SECONDS);
        } catch (Exception timeout) {
          throw new AssertionError("both calls must reach their own emission guard", timeout);
        }
      }
      return level.getSeverity() >= threshold.getSeverity();
    }

    @Override
    public void log(Level level, Supplier<String> message) {
      if (level == TRACE) traceEvaluations++;
      lines.add(message.get());
    }

    @Override
    public void log(Level level, ResourceBundle bundle, String message, Throwable failure) {
      throw new AssertionError("expected lazy emission");
    }

    @Override
    public void log(Level level, ResourceBundle bundle, String message, Object... params) {
      throw new AssertionError("expected lazy emission");
    }
  }
}
