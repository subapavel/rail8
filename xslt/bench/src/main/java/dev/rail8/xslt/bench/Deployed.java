package dev.rail8.xslt.bench;

import dev.rail8.api.BlobKey;
import dev.rail8.api.BlobStore;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Stage;
import dev.rail8.api.StepConfig;
import dev.rail8.api.StepFactory;
import dev.rail8.api.StepResources;
import dev.rail8.steps.xslt.SaxonXml;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.InMemoryBlobStore;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Today's {@code xslt} step and {@code xpath} conditions, deployed as a flow deploys them: the stylesheet a file of the flow's
 * package, compiled by the step's factory, and each message a fresh envelope whose body was written to the blob store.
 *
 * <p>One instance serves one thread. Its store forgets what it holds every so many messages, so a long run measures the step
 * and not a heap filling with old bodies.
 */
final class Deployed {

    /** Bodies held before the store starts afresh: enough for one message's input and output, far below a heap's worth. */
    private static final int KEEP = 256;

    private final FakeRuntime rt = FakeRuntime.create();
    private final RollingBlobStore blobs = new RollingBlobStore(rt);
    private final int keep;
    private final Path pkg;
    private final StepResources resources;
    private long next;

    Deployed() {
        this(KEEP);
    }

    /** A deployment whose store starts afresh once it holds {@code keep} bodies. */
    Deployed(int keep) {
        this.keep = keep;
        try {
            pkg = Files.createTempDirectory("rail8-xslt-bench");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        resources = new StepResources(rt.clock(), rt.timer(), rt.ids(), blobs, rt.hasher(), FakeRuntime.DEFAULT_TREE_LIMIT, pkg);
    }

    /** The step over {@code stylesheet}, compiled by {@code factory} from a file of the package named {@code name}. */
    Stage step(StepFactory factory, String name, String stylesheet) {
        write(name, stylesheet);
        return step(factory, name);
    }

    /** Writes the file {@code name} of the package. */
    void write(String name, String content) {
        try {
            Files.writeString(pkg.resolve(name), content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The step over the package's stylesheet {@code name}, compiled by {@code factory}. */
    Stage step(StepFactory factory, String name) {
        StepConfig config = new StepConfig(1, "xslt", "a00001", List.of(new StepConfig.Label(Optional.of("toPartner"), "xslt",
                Optional.empty())), false, Map.of("stylesheet", name));
        return factory.create(config, resources);
    }

    /** The condition {@code expression} of the xpath language, as a route evaluates it. */
    Predicate<Envelope> condition(SaxonXml xml, String expression) {
        return xml.languages().getFirst().predicate(expression, resources);
    }

    /** A fresh envelope whose body holds {@code bytes}, as ingress writes it. */
    Envelope message(Buffer bytes) {
        if (blobs.writes >= keep) blobs.roll();
        String id = "m" + next++;
        Body body = blobs.write(BlobKey.body(id, 0), bytes, FakeRuntime.DEFAULT_TREE_LIMIT).await();
        return Envelope.ingress(id, "bench", Headers.empty(), body);
    }

    /** The in-memory store of the test kit, started afresh on {@link #roll()}. */
    private static final class RollingBlobStore implements BlobStore {
        private final FakeRuntime rt;
        private InMemoryBlobStore store;
        private int writes;

        RollingBlobStore(FakeRuntime rt) {
            this.rt = rt;
            roll();
        }

        void roll() {
            store = new InMemoryBlobStore(rt.hasher(), FakeRuntime.DEFAULT_TREE_LIMIT);
            writes = 0;
        }

        @Override public long treeLimit() { return store.treeLimit(); }

        @Override public Future<Body> write(BlobKey key, Buffer whole, long maxSize) {
            writes++;
            return store.write(key, whole, maxSize);
        }

        @Override public Future<Body> write(BlobKey key, ReadStream<Buffer> in, long maxSize) {
            writes++;
            return store.write(key, in, maxSize);
        }

        @Override public ReadStream<Buffer> open(BlobKey key) { return store.open(key); }

        @Override public Future<Buffer> read(BlobKey key) { return store.read(key); }

        @Override public Future<Void> persist(BlobKey key) { return store.persist(key); }
    }
}
