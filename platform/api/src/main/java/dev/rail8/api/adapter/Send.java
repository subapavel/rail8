package dev.rail8.api.adapter;

import dev.rail8.api.BodyTooLargeException;
import dev.rail8.api.Envelope;
import dev.rail8.api.NackException;
import io.vertx.core.Future;

/**
 * The send part of one connection, shared by every flow that sends through it, so its sends run at once.
 *
 * @since 0.5
 */
@FunctionalInterface
public interface Send {

    /**
     * One send, on the message's virtual thread. It does not wait for the partner: it returns the future of the outcome.
     * {@code out} carries the message id ({@link Envelope#H_MESSAGE_ID}) already; its body is streamed from a fresh
     * {@code open()}, never buffered.
     *
     * <p>The outcome is the envelope that {@code message.sent(...)} returns, or the one {@code message.reply(...)} completes
     * with. A refusal fails with {@link NackException}, retryable or final. Any other failure is retryable, except those the
     * dispatch classifies (a reply over the limit, {@link BodyTooLargeException}).
     *
     * <p>The part re-reads {@code message.deadline()} while the send is open and cuts its transport once no time is left,
     * also for a request it obtained after that moment: such a request is reset and never reaches the partner.
     */
    Future<Envelope> send(Envelope out, Use use, Dispatch message);

    /**
     * Optional. Run by the node in the background, on a virtual thread, after the part is built: log in, open a session. Its
     * outcome sets only the connection's status and log; it never blocks a deploy or a send.
     */
    default Future<Void> prepare() {
        return Future.succeededFuture();
    }

    /** Called once, after every send the part took and its {@link #prepare()} have settled. */
    default Future<Void> close() {
        return Future.succeededFuture();
    }
}
