package dev.rail8.components.direct;

import dev.rail8.api.Ack;
import dev.rail8.api.BlobKey;
import dev.rail8.api.Envelope;
import dev.rail8.api.Headers;
import dev.rail8.api.Keys;
import dev.rail8.api.Presented;
import dev.rail8.api.Props;
import dev.rail8.api.adapter.InputScope;
import dev.rail8.api.adapter.Receives;
import dev.rail8.api.adapter.Sends;
import dev.rail8.testkit.AdapterContract;
import dev.rail8.testkit.ReceiveRun;
import dev.rail8.testkit.SendPartner;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.streams.ReadStream;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The direct adapter passes the adapter contract suite. On the receive side the partner is a calling flow: its body is
 * already in the node's blob store, and it hands it by reference to the input that serves {@code /contract}, as a send
 * through the adapter does. On the send side the partner is a flow serving {@code /partner} through the same adapter, started
 * with it: it records each message, answers it accepted or with a reply of the body it was given, and holds its answers when
 * told to.
 */
class DirectAdapterContractTest extends AdapterContract {

    private static final String ADDRESS = "/contract";
    private static final String PARTNER = "/partner";

    /** The flow serving {@link #PARTNER} in the case's adapter, started with it. */
    private @Nullable Callee callee;

    /** A fresh adapter, with the flow its sends call already serving {@link #PARTNER}. */
    @Override
    protected DirectAdapter adapter() {
        DirectAdapter adapter = new DirectAdapter();
        Callee serving = new Callee();
        scopes.receive(adapter, DirectAdapter.DESCRIPTION, "contract/partner", Map.of(DirectAdapter.ADDRESS.name(), PARTNER), MAX_BYTES, serving::answer)
                .start().await();
        callee = serving;
        return adapter;
    }

    @Override protected Map<String, Object> values() { return Map.of(DirectAdapter.ADDRESS.name(), ADDRESS); }

    @Override protected Map<String, Object> connectionValues() { return Map.of(); }

    @Override protected Map<String, Object> sendSettings() { return Map.of(DirectAdapter.ADDRESS.name(), PARTNER); }

    /** A calling flow's message: its body stored first, then handed by reference to the input serving the address. */
    @Override
    protected Future<Ack> send(Receives adapter, ReceiveRun started, Presented presented, ReadStream<Buffer> body) {
        InputScope input = ((DirectAdapter) adapter).serving(ADDRESS);
        if (input == null) return Future.failedFuture(new IllegalStateException("no flow serves " + ADDRESS));
        return rt.blobs().write(BlobKey.body(rt.ids().next(), 0), body, 4 * MAX_BYTES)
                .compose(stored -> input.arrive(presented).compose(arrival -> arrival.deliver(Headers.empty(), Props.empty(), Keys.empty(), stored)));
    }

    @Override
    protected SendPartner partner(Sends adapter) {
        return Objects.requireNonNull(callee, "the case built its adapter");
    }

    /** The flow serving {@link #PARTNER}. */
    private final class Callee implements SendPartner {
        private final List<Received> received = new CopyOnWriteArrayList<>();
        private final List<Runnable> held = new ArrayList<>();
        private @Nullable Buffer reply;
        private boolean holding;

        /** Runs on the message's virtual thread: records it, then answers or holds the answer. */
        Future<Ack> answer(Envelope in) {
            received.add(new Received(in.headers(), rt.blobs().read(in.body().key()).await()));
            Promise<Ack> answer = Promise.promise();
            synchronized (this) {
                if (holding) {
                    held.add(() -> answer.complete(new Ack.Accepted(in.id())));
                    return answer.future();
                }
            }
            answer.complete(now(in));
            return answer.future();
        }

        private Ack now(Envelope in) {
            Buffer body;
            synchronized (this) {
                body = reply;
            }
            if (body == null) return new Ack.Accepted(in.id());
            return new Ack.Reply(Envelope.ingress(in.id(), in.flow(), Headers.empty(), rt.blobs().write(BlobKey.body(in.id(), 1), body, MAX_BYTES).await()));
        }

        @Override public List<Received> received() { return received; }

        @Override public synchronized void replyWith(Buffer body) { reply = body; }

        @Override public synchronized void hold() { holding = true; }

        @Override
        public void release() {
            List<Runnable> answers;
            synchronized (this) {
                holding = false;
                answers = List.copyOf(held);
                held.clear();
            }
            for (Runnable answer : answers) answer.run();
        }
    }
}
