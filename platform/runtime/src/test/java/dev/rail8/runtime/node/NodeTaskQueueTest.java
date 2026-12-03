package dev.rail8.runtime.node;

import io.netty.channel.ChannelFactory;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEventLoop;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SingleThreadIoEventLoop;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.InternetProtocolFamily;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import io.vertx.core.Vertx;
import io.vertx.core.spi.transport.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A node refuses to start when its event loops' task queue is bounded, since a full queue would refuse a timer's task. */
class NodeTaskQueueTest {

    static final String REFUSAL = "the event loops' task queue is bounded (io.netty.eventLoop.maxPendingTasks";

    @TempDir Path data;

    @Test
    void aVertxWithUnboundedLoopsIsAccepted() {
        Vertx vertx = Vertx.vertx();
        try {
            Node.requireUnboundedTaskQueue(vertx);
        } finally {
            vertx.close().await();
        }
    }

    /** Loops a transport builds with a bound of their own, while the default stays unbounded, are refused. */
    @Test
    void aVertxWhoseTransportBoundsItsLoopsIsRefused() {
        Vertx vertx = Vertx.builder().withTransport(new Bounded(io.vertx.core.transport.Transport.NIO, 2048)).build();
        try {
            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> Node.requireUnboundedTaskQueue(vertx));
            assertTrue(refused.getMessage().startsWith(REFUSAL), refused.getMessage());
        } finally {
            vertx.close().await();
        }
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
        assertTrue(err.contains(REFUSAL), err);
    }

    /** A transport whose event loops hold at most {@code bound} pending tasks; everything else is {@code base}'s. */
    record Bounded(io.vertx.core.transport.Transport base, int bound) implements io.vertx.core.transport.Transport {
        @Override public String name() { return "bounded-" + base.name(); }
        @Override public boolean available() { return base.available(); }
        @Override public Throwable unavailabilityCause() { return base.unavailabilityCause(); }
        @Override public Transport implementation() {
            Transport spi = base.implementation();
            int max = bound;
            return new Transport() {
                @Override public IoHandlerFactory ioHandlerFactory() { return spi.ioHandlerFactory(); }
                @Override public EventLoopGroup eventLoopGroup(int type, int threads, ThreadFactory factory, int ioRatio) {
                    return new MultiThreadIoEventLoopGroup(threads, factory, ioHandlerFactory()) {
                        @Override protected IoEventLoop newChild(Executor executor, IoHandlerFactory handlers, Object... args) {
                            return new SingleThreadIoEventLoop(this, executor, handlers, max, RejectedExecutionHandlers.reject(), 100);
                        }
                    };
                }
                @Override public DatagramChannel datagramChannel(InternetProtocolFamily family) { return spi.datagramChannel(family); }
                @Override public ChannelFactory<? extends DatagramChannel> datagramChannelFactory() { return spi.datagramChannelFactory(); }
                @Override public ChannelFactory<? extends io.netty.channel.Channel> channelFactory(boolean domain) { return spi.channelFactory(domain); }
                @Override public ChannelFactory<? extends io.netty.channel.ServerChannel> serverChannelFactory(boolean domain) { return spi.serverChannelFactory(domain); }
            };
        }
    }
}
