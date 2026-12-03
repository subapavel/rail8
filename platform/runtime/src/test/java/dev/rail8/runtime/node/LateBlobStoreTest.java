package dev.rail8.runtime.node;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Body;
import dev.rail8.api.Envelope;
import dev.rail8.api.Hasher;
import dev.rail8.api.Headers;
import dev.rail8.api.Inbound;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.adapter.Adapter;
import dev.rail8.api.adapter.BodyNotTaken;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Mode;
import dev.rail8.api.adapter.Receive;
import dev.rail8.api.adapter.ReceiveSide;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.runtime.adapter.AdapterComponent;
import dev.rail8.testkit.FakeRuntime;
import dev.rail8.testkit.BlobStoreContract;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.InMemoryBlobStore;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CORE-4c2: the node's components are built before its journal opens, so they get a blob store that is bound to the node's
 * store later. Before the bind it answers its tree limit and refuses every body call; after it, every call is the node's store's.
 */
class LateBlobStoreTest {

    private static final BlobKey KEY = BlobKey.body("m-late", 0);

    @Test
    void beforeTheBindOnlyTheTreeLimitIsAnswered() {
        LateBlobStore late = new LateBlobStore(4096);
        assertEquals(4096, late.treeLimit(), "the limit a component may read while it is built");
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> late.write(KEY, Buffer.buffer("x"), 10));
        assertTrue(refused.getMessage().contains("journal"), "the refusal says why: " + refused.getMessage());
        assertThrows(IllegalStateException.class, () -> late.write(KEY, new ChunkedReadStream(List.of("x")), 10));
        assertThrows(IllegalStateException.class, () -> late.open(KEY));
        assertThrows(IllegalStateException.class, () -> late.read(KEY));
        assertThrows(IllegalStateException.class, () -> late.exists(KEY));
        assertThrows(IllegalStateException.class, () -> late.persist(KEY));
    }

    @Test
    void afterTheBindEveryCallIsTheNodeStores() {
        InMemoryBlobStore node = new InMemoryBlobStore(Hasher.sha256(), 1 << 20);
        LateBlobStore late = new LateBlobStore(4096);
        late.bind(node);

        Body whole = BlobStoreContract.await(late.write(KEY, Buffer.buffer("whole"), 100));
        assertSame(node, whole.store(), "the body names the node's store, not the late one");
        assertTrue(node.contains(KEY), "written there");
        assertEquals("whole", BlobStoreContract.await(late.read(KEY)).toString());
        assertEquals(Boolean.TRUE, BlobStoreContract.await(late.exists(KEY)));
        assertEquals(BlobStoreContract.awaitOutcome(node.persist(KEY)).succeeded(), BlobStoreContract.awaitOutcome(late.persist(KEY)).succeeded(),
                "persist answers as the node's store does");
        BlobKey streamed = BlobKey.body("m-late-streamed", 0);
        Body body = BlobStoreContract.await(late.write(streamed, new ChunkedReadStream(List.of("a", "b")), 100));
        assertSame(node, body.store());
        assertEquals("ab", BlobStoreContract.await(node.read(streamed)).toString(), "streamed into the node's store");
        assertEquals("ab", BlobStoreContract.await(BlobStoreContract.collect(late.open(streamed))).toString(), "and opened from there");
        assertEquals(4096, late.treeLimit(), "the limit stays the node's configured one");
    }

    @Test
    void anAdapterGivenTheLateStoreHandsOnByReferenceABodyItWroteThroughIt() {
        InMemoryBlobStore node = new InMemoryBlobStore(Hasher.sha256(), 1 << 20);
        LateBlobStore late = new LateBlobStore(4096);
        List<Envelope> got = new CopyOnWriteArrayList<>();
        Vertx vertx = Vertx.vertx();
        try {
            late.bind(node);   // as the node binds it before it builds a flow
            EndpointScope endpoint = endpoint(vertx, late, got);
            Body body = BlobStoreContract.await(late.write(KEY, Buffer.buffer("held"), 100));

            Ack ack = endpoint.arrive(NOTHING).await().deliver(Headers.empty(), Props.empty(), Keys.empty(), body).await();

            assertEquals(new Ack.Accepted(got.getFirst().id()), ack, "a body of the node's store is taken");
        } finally {
            vertx.close().await();
        }
    }

    @Test
    void aStreamedBodyTheStoreCannotTakeYetFailsTheDeliveryAsNotTaken() {
        LateBlobStore late = new LateBlobStore(4096);
        List<Envelope> got = new CopyOnWriteArrayList<>();
        Vertx vertx = Vertx.vertx();
        try {
            EndpointScope endpoint = endpoint(vertx, late, got);

            Future<Ack> delivered = endpoint.arrive(NOTHING).await().deliver(Headers.empty(), Props.empty(), new ChunkedReadStream(List.of("x")));
            delivered.otherwiseEmpty().await();

            assertInstanceOf(IllegalStateException.class, assertInstanceOf(BodyNotTaken.class, delivered.cause()).getCause(),
                    "the store's throw is the delivery's failure");
            assertTrue(got.isEmpty());
        } finally {
            vertx.close().await();
        }
    }

    private static final Presented NOTHING = new Presented.Nothing(Presented.Via.of("127.0.0.1", false));

    /** The started endpoint of an adapter whose context holds {@code blobs}, its flow adding each message to {@code got}. */
    private static EndpointScope endpoint(Vertx vertx, LateBlobStore blobs, List<Envelope> got) {
        AtomicReference<EndpointScope> scope = new AtomicReference<>();
        Description description = Description.of("held", Adapter.API)
                .forms(new Forms(Settings.NONE, Settings.NONE, Map.of(Direction.IN, Forms.Reach.NO_CONNECTION)))
                .receive(ReceiveSide.of(Mode.LISTENS, Exchange.ONE_WAY)).build();
        Receives adapter = new Receives() {
            @Override public Description describe() { return description; }
            @Override public Receive receive(EndpointScope endpoint) {
                scope.set(endpoint);
                return (Receive.Listener) Future::succeededFuture;
            }
        };
        FakeRuntime rt = FakeRuntime.create();
        AdapterComponent component = new AdapterComponent(adapter, description,
                new ComponentContext(vertx, blobs, rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
        component.consumer(new Inbound("pkg/in", Optional.empty(), Map.of(), 1024), e -> {
            got.add(e);
            return Future.succeededFuture(new Ack.Accepted(e.id()));
        }).start().await();
        return scope.get();
    }
}
