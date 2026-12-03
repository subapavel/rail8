package dev.rail8.runtime.node;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A node refuses to start when the event loops' task queue is bounded, since a full queue would refuse a timer's task. */
class NodeTaskQueueTest {

    @TempDir Path data;

    @Test
    void anUnboundedQueueIsAcceptedAndABoundedOneRefusedNamingTheSetting() {
        Node.requireUnboundedTaskQueue(Integer.MAX_VALUE);
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> Node.requireUnboundedTaskQueue(1024));
        assertTrue(refused.getMessage().startsWith("io.netty.eventLoop.maxPendingTasks bounds"), refused.getMessage());
    }

    @Test
    void theBoundReadIsNettysAndThisJvmLeavesItUnbounded() {
        assertEquals(Integer.MAX_VALUE, Node.eventLoopTaskQueueBound());
    }

    /** A node in a JVM started with the setting refuses its start before Postgres, which is closed here, naming the setting. */
    @Test
    void aNodeInAJvmWithABoundedQueueRefusesItsStart() throws IOException, InterruptedException {
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-D" + Node.MAX_PENDING_TASKS + "=1024",
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")), NodeChild.class.getName());
        Path stderr = data.resolve("child-stderr.txt");
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(stderr.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        builder.environment().putAll(NodeTest.closedPostgres("dev", data));
        Process child = builder.start();
        try {
            child.getOutputStream().close();   // a node that started anyway closes and ends at once
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "the child ended");
        } finally {
            child.destroyForcibly();
        }
        String err = Files.readString(stderr, StandardCharsets.UTF_8);
        assertNotEquals(0, child.exitValue(), "the start failed; stderr: " + err);
        assertTrue(err.contains("io.netty.eventLoop.maxPendingTasks bounds each event loop's task queue at 1024"), err);
    }
}
