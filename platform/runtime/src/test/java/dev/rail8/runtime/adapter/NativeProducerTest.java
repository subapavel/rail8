package dev.rail8.runtime.adapter;

import dev.rail8.api.Call;
import dev.rail8.api.Connection;
import dev.rail8.api.Envelope;
import dev.rail8.api.Fault;
import dev.rail8.api.Headers;
import dev.rail8.api.NackException;
import dev.rail8.api.Outbound;
import dev.rail8.api.adapter.ConnectionScope;
import dev.rail8.api.adapter.Description;
import dev.rail8.api.adapter.Dispatch;
import dev.rail8.api.adapter.Exchange;
import dev.rail8.api.adapter.Send;
import dev.rail8.api.adapter.SendSide;
import dev.rail8.api.adapter.Sends;
import dev.rail8.api.adapter.Use;
import dev.rail8.core.flow.StepUse;
import dev.rail8.core.flow.UseProducer;
import dev.rail8.api.plugin.ComponentContext;
import dev.rail8.api.plugin.HttpIngress;
import dev.rail8.api.settings.Direction;
import dev.rail8.api.settings.Field;
import dev.rail8.api.settings.Forms;
import dev.rail8.api.settings.Settings;
import dev.rail8.api.text.Phrase;
import dev.rail8.api.text.PhrasedException;
import dev.rail8.core.record.Stamps;
import dev.rail8.testkit.ChunkedReadStream;
import dev.rail8.testkit.FakeRuntime;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.rail8.runtime.adapter.NativeInputTest.inherited;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the node's send part does beyond the contract suite: the target it names for a connection, the typed values its use
 * reads, the deadline of a send without one or with no time left, the answers its exchange allows, a part that throws or answers no future, and
 * every scope method implemented by the node.
 */
@Timeout(30)
@SuppressWarnings("deprecation")   // the node runs a send part as the legacy producer of a connection
class NativeProducerTest {

    static final Field<String> URL = Field.text("url", "URL", "Where it sends.").required().out();
    static final Field<String> HOST = Field.text("host", "Host", "The partner's host.").required().out();
    static final Field<Long> PORT = Field.integer("port", "Port", "The partner's port.").byDefault(9000).out();
    static final Field<Long> TRIES = Field.integer("tries", "Tries", "How often.").byDefault(2).out();
    static final Field<String> TOPIC = Field.text("topic", "Topic", "What a receive side hears; no field of these adapters.").in();

    static Vertx vertx;
    final FakeRuntime rt = FakeRuntime.create();

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().await();
    }

    static Description byUrl() {
        return Description.of("post", "0.5").forms(new Forms(Settings.of(URL), Settings.of(TRIES),
                Map.of(Direction.OUT, Forms.Reach.CONNECTION))).send(SendSide.of(Exchange.ONE_WAY).target(URL)).build();
    }

    static Description byHost() {
        return Description.of("queue", "0.5").forms(new Forms(Settings.of(HOST, PORT), Settings.NONE,
                Map.of(Direction.OUT, Forms.Reach.CONNECTION))).send(SendSide.of(Exchange.ONE_WAY).target("AMQP", HOST, PORT)).build();
    }

    AdapterComponent component(Description description, Send part) {
        Sends adapter = new Sends() {
            @Override public Description describe() { return description; }
            @Override public Send send(ConnectionScope connection) { return part; }
        };
        return new AdapterComponent(adapter, description, new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
    }

    static Outbound connection(Map<String, Object> values) {
        return new Outbound(Optional.of(new Connection("shop/partner", values, Map.of())));
    }

    static final Send SENT = (out, use, message) -> Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));

    @Test
    void theTargetIsTheConnectionsSchemeHostAndPortLowerCasedWithTheSchemesDefaultPort() {
        AdapterComponent post = component(byUrl(), SENT);
        assertEquals(Optional.of("https://erp.example:443"), post.target(connection(Map.of("url", "HTTPS://ERP.Example/orders?x=1"))));
        assertEquals(Optional.of("http://erp.example:8080"), post.target(connection(Map.of("url", "http://erp.example:8080"))));
        assertEquals(Optional.of("sftp://files.example:22"), post.target(connection(Map.of("url", "sftp://files.example/in"))));
        assertEquals(Optional.of("custom://box.example"), post.target(connection(Map.of("url", "custom://box.example/q"))), "no default port to fill in");
        assertEquals(Optional.empty(), post.target(new Outbound(Optional.empty())), "an unset target names none");
        assertThrows(IllegalArgumentException.class, () -> post.target(connection(Map.of("url", "erp.example/orders"))));
        assertThrows(IllegalArgumentException.class, () -> post.target(connection(Map.of("url", "http://bad host/"))));
        assertEquals(Optional.of("http://my_erp.example:8080"), post.target(connection(Map.of("url", "http://My_ERP.example:8080/orders"))),
                "a host name with _");
        assertEquals(Optional.of("https://my_erp.example:443"), post.target(connection(Map.of("url", "https://user:pw@my_erp.example/orders"))),
                "a host name with _ after user information, the scheme's default port filled in");
        for (String port : List.of("80x", "-5", "+80", "65536")) {
            assertThrows(IllegalArgumentException.class, () -> post.target(connection(Map.of("url", "http://my_erp.example:" + port + "/"))), port);
        }

        AdapterComponent queue = component(byHost(), SENT);
        assertEquals(Optional.of("amqp://broker.example:9000"), queue.target(connection(Map.of("host", "Broker.Example"))), "the port's default filled in");
        assertEquals(Optional.of("amqp://broker.example:5672"), queue.target(connection(Map.of("host", "broker.example", "port", 5672))));
    }

    @Test
    void theUseReadsTheFlowsStepAndItsSettingsServingOutWholeNumbersAsLong() {
        AtomicReference<Use> seen = new AtomicReference<>();
        List<Object> read = new CopyOnWriteArrayList<>();
        Send part = (out, use, message) -> {
            seen.set(use);
            read.add(use.get(TRIES));
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Optional<URI> address = Optional.of(URI.create("http://erp.example/orders"));

        producer.send(e, new Call("shop/out", "post", Map.of("tries", 5), 2048, address)).await();

        Use use = seen.get();
        assertEquals(List.of(5L), read, "a whole number reads as a Long");
        assertEquals("shop/out", use.flow());
        assertEquals("post", use.step());
        assertEquals(2048, use.maxReplyBytes());
        assertEquals(address, use.address());
        assertThrows(IllegalStateException.class, () -> use.find(TOPIC), "a field that does not serve out");
        assertThrows(IllegalStateException.class, () -> use.get(URL), "not a field of the flow's send");
        producer.close().await();
    }

    @Test
    void aSendStepsUseReachesThePartAsItIsAndSentWithTheOutEnvelopesOwnPartsGivesThatEnvelope() {
        List<Use> uses = new CopyOnWriteArrayList<>();
        List<Envelope> outs = new CopyOnWriteArrayList<>();
        Send part = (out, use, message) -> {
            uses.add(use);
            outs.add(out);
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        UseProducer producer = (UseProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Use use = new StepUse(new Call("shop/out", "post", Map.of(), 1024, Optional.empty()));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));

        Envelope bound = producer.send(e, use, () -> Duration.ofSeconds(5)).await();
        Envelope unbound = producer.send(e, use).await();

        assertSame(use, uses.get(0), "the step's use, built once at the flow's build");
        assertSame(use, uses.get(1));
        assertSame(outs.get(0), bound, "sent with the out envelope's own headers, props and keys is that envelope");
        assertSame(outs.get(1), unbound);
        ((NativeProducer) producer).close().await();
    }

    @Test
    void aSendWithoutADeadlineGetsTheFlowsDefaultTimeoutFromTheSend() {
        AtomicReference<Dispatch> seen = new AtomicReference<>();
        Send part = (out, use, message) -> {
            seen.set(message);
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));

        producer.send(e, new Call("shop/out", "post", Map.of(), 1024, Optional.empty())).await();
        rt.clock().advance(Duration.ofSeconds(10));

        assertEquals(Duration.ofSeconds(20), seen.get().deadline().remaining());
        producer.close().await();
    }

    @Test
    void aSendAfterTheCloseWasAskedFailsRetryablyAndNeverReachesThePart() {
        List<Envelope> called = new CopyOnWriteArrayList<>();
        Send part = (out, use, message) -> {
            called.add(out);
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Call call = new Call("shop/out", "post", Map.of(), 1024, Optional.empty());
        producer.close().await();

        Future<Envelope> plain = producer.send(e, call);
        Future<Envelope> bounded = producer.send(e, call, () -> Duration.ofSeconds(5));

        assertTrue(assertInstanceOf(NackException.class, plain.cause()).retryable());
        assertTrue(assertInstanceOf(NackException.class, bounded.cause()).retryable());
        assertEquals(List.of(), called, "a closed generation's part never sees a send");
    }

    @Test
    void aComponentPhraseOutOfABuildOrASendIsStampedWithTheAdaptersSchemeAndAPlatformPhraseIsNot() {
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Call call = new Call("shop/out", "post", Map.of(), 1024, Optional.empty());
        NackException answered = new NackException(Phrase.of("refused", "the partner refused it"), true);
        NativeProducer producer = (NativeProducer) component(byUrl(), (out, use, message) -> Future.failedFuture(answered)).producer(connection(Map.of("url", "http://erp.example")));
        assertSame(answered, producer.send(e, call).cause());
        assertEquals("post", Stamps.scheme(answered));

        NackException thrown = new NackException(Phrase.of("refused", "the partner refused it"), true);
        producer = (NativeProducer) component(byUrl(), (out, use, message) -> { throw thrown; }).producer(connection(Map.of("url", "http://erp.example")));
        assertSame(thrown, producer.send(e, call).cause());
        assertEquals("post", Stamps.scheme(thrown));

        PhrasedException unbuilt = new PhrasedException(Phrase.of("unbuilt", "no part"), Fault.Kind.INVALID);
        Sends adapter = new Sends() {
            @Override public Description describe() { return byUrl(); }
            @Override public Send send(ConnectionScope connection) { throw unbuilt; }
        };
        AdapterComponent failing = new AdapterComponent(adapter, byUrl(), new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE));
        assertSame(unbuilt, assertThrows(PhrasedException.class, () -> failing.producer(connection(Map.of("url", "http://erp.example")))));
        assertEquals("post", Stamps.scheme(unbuilt));

        NackException platform = new NackException(Phrase.platform("closed", "closed"), true);
        producer = (NativeProducer) component(byUrl(), (out, use, message) -> Future.failedFuture(platform)).producer(connection(Map.of("url", "http://erp.example")));
        assertSame(platform, producer.send(e, call).cause());
        assertNull(Stamps.scheme(platform));
    }

    @Test
    void anEnvelopeTheDispatchDidNotProduceFailsTheSendAsAnInternalFault() {
        Send part = (out, use, message) -> Future.succeededFuture(out);   // not what sent gives
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));

        Throwable failure = producer.send(e, new Call("shop/out", "post", Map.of(), 1024, Optional.empty())).cause();

        assertInstanceOf(IllegalStateException.class, failure);
        assertEquals(Fault.Kind.INTERNAL, assertInstanceOf(Fault.class, failure).kind());
        producer.close().await();
    }

    @Test
    void aBuildThatOnlyChecksDoesNotPrepareThePart() {
        List<String> prepared = new CopyOnWriteArrayList<>();
        Send part = new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) { throw new AssertionError("never sent"); }
            @Override public Future<Void> prepare() {
                prepared.add("prepared");
                return Future.succeededFuture();
            }
        };
        Sends adapter = new Sends() {
            @Override public Description describe() { return byUrl(); }
            @Override public Send send(ConnectionScope connection) { return part; }
        };
        ComponentContext context = new ComponentContext(vertx, rt.blobs(), rt.ids(), rt.timer(), rt.clock(), HttpIngress.NONE);

        new AdapterComponent(adapter, byUrl(), context, false).producer(connection(Map.of("url", "http://erp.example"))).close().await();
        assertEquals(List.of(), prepared, "a check contacts no partner");
        new AdapterComponent(adapter, byUrl(), context, true).producer(connection(Map.of("url", "http://erp.example"))).close().await();
        assertEquals(List.of("prepared"), prepared, "witness: the node's build prepares");
    }

    @Test
    void aPartThatThrowsOrAnswersNoFutureFailsTheSendAndStillClosesAfterIt() {
        List<String> closed = new CopyOnWriteArrayList<>();
        Send throwing = new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) { throw new IllegalArgumentException("bad"); }
            @Override public Future<Void> close() {
                closed.add("throwing");
                return Future.succeededFuture();
            }
        };
        Send silent = new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) { return null; }
            @Override public Future<Void> close() {
                closed.add("silent");
                return Future.succeededFuture();
            }
        };
        Send failing = new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) { throw new NoClassDefFoundError("gone"); }
            @Override public Future<Void> close() {
                closed.add("failing");
                return Future.succeededFuture();
            }
        };
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Call call = new Call("shop/out", "post", Map.of(), 1024, Optional.empty());

        NativeProducer first = (NativeProducer) component(byUrl(), throwing).producer(connection(Map.of("url", "http://erp.example")));
        Future<Envelope> threw = first.send(e, call);
        NativeProducer second = (NativeProducer) component(byUrl(), silent).producer(connection(Map.of("url", "http://erp.example")));
        Future<Envelope> none = second.send(e, call);
        NativeProducer third = (NativeProducer) component(byUrl(), failing).producer(connection(Map.of("url", "http://erp.example")));
        Future<Envelope> error = third.send(e, call);
        first.close().await();
        second.close().await();
        third.close().await();

        assertInstanceOf(IllegalArgumentException.class, threw.cause());
        assertInstanceOf(IllegalStateException.class, none.cause());
        assertInstanceOf(NoClassDefFoundError.class, error.cause(), "an Error of the adapter's code fails the send too");
        assertEquals(List.of("throwing", "silent", "failing"), closed, "no send is left open");
    }

    @Test
    void withNoTimeLeftThePartIsNotCalledAndTheSendFailsRetryably() {
        List<Envelope> called = new CopyOnWriteArrayList<>();
        Send part = (out, use, message) -> {
            called.add(out);
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));

        Future<Envelope> late = producer.send(e, new Call("shop/out", "post", Map.of(), 1024, Optional.empty()), () -> Duration.ZERO);

        assertTrue(assertInstanceOf(NackException.class, late.cause()).retryable());
        assertEquals(List.of(), called, "the part never saw the send");
        producer.close().await();
    }

    @Test
    void theSidesExchangeDecidesHowASendMayEnd() {
        List<Throwable> refused = new CopyOnWriteArrayList<>();
        Send replying = (out, use, message) -> {
            refused.add(message.reply(Headers.empty(), out.props(), out.keys(), new ChunkedReadStream(List.of(Buffer.buffer("no")))).cause());
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        Send sending = (out, use, message) -> {
            try {
                message.sent(out.headers(), out.props(), out.keys());
            } catch (IllegalStateException wrong) {
                refused.add(wrong);
            }
            return message.reply(Headers.empty(), out.props(), out.keys(), new ChunkedReadStream(List.of(Buffer.buffer("yes"))));
        };
        Description asking = Description.of("ask", "0.5").forms(new Forms(Settings.of(URL), Settings.NONE,
                Map.of(Direction.OUT, Forms.Reach.CONNECTION))).send(SendSide.of(Exchange.REQUEST_REPLY).target(URL)).build();
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Call call = new Call("shop/out", "post", Map.of(), 1024, Optional.empty());

        NativeProducer oneWay = (NativeProducer) component(byUrl(), replying).producer(connection(Map.of("url", "http://erp.example")));
        Envelope sent = oneWay.send(e, call).await();
        NativeProducer requestReply = (NativeProducer) component(asking, sending).producer(connection(Map.of("url", "http://erp.example")));
        Envelope reply = requestReply.send(e, call).await();

        assertEquals(e.step(), sent.step(), "one way: sent");
        assertEquals(e.step() + 1, reply.step(), "request-reply: the reply");
        assertEquals(2, refused.size());
        refused.forEach(t -> assertInstanceOf(IllegalStateException.class, t, "an answer the side does not allow fails"));
        oneWay.close().await();
        requestReply.close().await();
    }

    @Test
    void aSendWhoseFutureCallsItsHandlerTwiceCountsOnceAndThePartClosesAfterIt() throws Exception {
        AtomicReference<Dispatch> seen = new AtomicReference<>();
        List<String> closed = new CopyOnWriteArrayList<>();
        Send part = new Send() {
            @Override public Future<Envelope> send(Envelope out, Use use, Dispatch message) {
                seen.set(message);
                return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
            }
            @Override public Future<Void> close() {
                closed.add("closed");
                return Future.succeededFuture();
            }
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        Envelope e = rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x"));
        Envelope sent = producer.send(e, new Call("shop/out", "post", Map.of(), 1024, Optional.empty())).await();

        ((NativeDispatch) seen.get()).complete(sent, null);   // the adapter's future calls the handler again

        producer.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);   // counted twice, it would never close
        assertEquals(List.of("closed"), closed);
    }

    @Test
    void theNodeImplementsEveryMethodOfEachScope() {
        AtomicReference<Dispatch> seen = new AtomicReference<>();
        Send part = (out, use, message) -> {
            seen.set(message);
            return Future.succeededFuture(message.sent(out.headers(), out.props(), out.keys()));
        };
        NativeProducer producer = (NativeProducer) component(byUrl(), part).producer(connection(Map.of("url", "http://erp.example")));
        producer.send(rt.ingress("shop/out", Headers.empty(), Buffer.buffer("x")), new Call("shop/out", "post", Map.of(), 1024, Optional.empty())).await();

        assertEquals(List.of(), inherited(producer.connection().getClass(), ConnectionScope.class));
        assertEquals(List.of(), inherited(seen.get().getClass(), Dispatch.class));
        assertEquals(List.of(), inherited(StepUse.class, Use.class));
        producer.close().await();
    }
}
