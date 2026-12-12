package dev.rail8.steps.mapping;

import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.api.VisitLog;
import dev.rail8.core.flow.FlowBuilder;
import dev.rail8.core.flow.FlowDefinition;
import dev.rail8.core.record.VisitSink;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.FakeIds;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class MappingFlowDiagnosticsTest {
    final FakeRuntime rt = FakeRuntime.create();
    final CountDownLatch beforeMapping = new CountDownLatch(1);
    final CountDownLatch debugEntered = new CountDownLatch(1);
    final Map<String, VisitSink.Visit> observed = new ConcurrentHashMap<>();
    final Map<String, VisitSink.Start> started = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> evaluated = new ConcurrentHashMap<>();
    final AtomicInteger compilations = new AtomicInteger();

    @Test
    void expiryAffectsOnlyTheNextExecutionAndBothUseTheSameCompiledMappingWithRecordingOff() throws Exception {
        Instant expires = rt.clock().instant().plusSeconds(1);
        VisitSink sink = new VisitSink() {
            @Override public Level level(String flow, Instant at) {
                if (at.isBefore(expires)) return Level.TRACE;
                if (at.isBefore(expires.plusSeconds(1))) return Level.DEBUG;
                return Level.ERROR;
            }
            @Override public void start(Start value) { started.put(value.message(), value); }
            @Override public void visit(Visit value) { if (value.step() == 1) observed.put(value.message(), value); }
            @Override public void terminal(Terminal value) {}
            @Override public void arrival(Arrival value) {}
        };
        var doc = Map.<String, Object>of("schemaVersion", 1, "kind", "flow", "id", "orders", "version", "1.0.0",
                "from", Map.of("endpoint", "in"), "delivery", Map.of("mode", "sync"), "limits", Map.of("maxBodyBytes", 65536),
                "recording", Map.of("level", "off"), "steps", List.of(Map.of("type", "mapping", "id", "a00001", "mapping", MappingStepFactoryTest.FORMAT_NUM)));
        var pipeline = new FlowBuilder(rt.runtime(), List.of(taggedMapping()), List.of(), Map.of()).visits(sink, new FakeIds("visit"))
                .build(FlowDefinition.from(doc), MappingStepFactoryTest.PACKAGE);
        var rootLogger = Logger.getLogger("");
        var previous = rootLogger.getLevel();
        rootLogger.setLevel(java.util.logging.Level.INFO);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var trace = message("trace");
            var first = pool.submit(() -> pipeline.apply(trace));
            assertTrue(beforeMapping.await(5, TimeUnit.SECONDS));
            rt.clock().advance(Duration.ofSeconds(1));
            var debug = message("debug");
            var second = pool.submit(() -> pipeline.apply(debug));
            assertEquals(first.get(8, TimeUnit.SECONDS).body().whole().toString(), second.get(8, TimeUnit.SECONDS).body().whole().toString());
            rt.clock().advance(Duration.ofSeconds(1));
            var error = message("error");
            pipeline.apply(error);
            assertEquals(1, compilations.get());
            assertEquals(VisitSink.Level.TRACE, started.get(trace.id()).level());
            assertEquals(VisitSink.Level.DEBUG, started.get(debug.id()).level());
            assertEquals(VisitSink.Level.ERROR, started.get(error.id()).level());
            assertEquals(1, evaluated.get(trace.id()).get());
            assertEquals(0, evaluated.get(debug.id()).get());
            assertEquals(0, evaluated.get(error.id()).get());
            var traceLines = observed.get(trace.id()).log().lines();
            assertTrue(traceLines.stream().anyMatch(l -> l.text().equals("tag " + trace.id())));
            assertTrue(traceLines.stream().anyMatch(l -> l.text().startsWith("Projected ")));
            assertTrue(observed.get(debug.id()).log().lines().stream().allMatch(l -> l.level() == System.Logger.Level.DEBUG));
            assertTrue(observed.get(debug.id()).log().lines().stream().anyMatch(l -> l.text().startsWith("Mapping started")));
            assertTrue(observed.get(error.id()).log().lines().isEmpty());
            assertTrue(observed.values().stream().allMatch(v -> v.input().isEmpty() && v.output().isEmpty()));
        } finally {
            debugEntered.countDown();
            rootLogger.setLevel(previous);
        }
    }

    Envelope message(String level) {
        return rt.ingress("orders", Headers.empty().with("fixture", level), Buffer.buffer(MappingStepFactoryTest.ORDERS));
    }

    StepFactory taggedMapping() {
        return new StepFactory() {
            @Override public String type() { return "mapping"; }
            @Override public String configSchema() { return MappingStepFactory.CONFIG_SCHEMA; }
            @Override public Stage create(StepConfig step, StepResources resources) {
                compilations.incrementAndGet();
                Stage shared = new MappingStepFactory().create(step, resources);
                return (e, rest) -> {
                    if ("trace".equals(e.headers().get("fixture"))) {
                        beforeMapping.countDown();
                        try {
                            assertTrue(debugEntered.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException stopped) {
                            throw new AssertionError(stopped);
                        }
                    } else {
                        debugEntered.countDown();
                    }
                    var calls = new AtomicInteger();
                    evaluated.put(e.id(), calls);
                    VisitLog.current().log(System.Logger.Level.TRACE, () -> {
                        calls.incrementAndGet();
                        return "tag " + e.id();
                    });
                    return shared.apply(e, rest);
                };
            }
        };
    }
}
