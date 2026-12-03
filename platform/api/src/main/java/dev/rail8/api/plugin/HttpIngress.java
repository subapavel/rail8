package dev.rail8.api.plugin;

import dev.rail8.api.Component;
import dev.rail8.api.CredentialKind;
import dev.rail8.api.Inbound;
import dev.rail8.api.Presented;
import dev.rail8.api.Refused;
import dev.rail8.api.adapter.EndpointScope;
import dev.rail8.api.settings.Field;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServerRequest;

import java.net.URI;
import java.util.Set;

/**
 * The node's HTTP port, shared by every component that declares a prefix ({@link Component#httpPrefix()}): one port for all
 * inbound HTTP-based adapters, as in SAP Integration Suite, where the HTTPS adapter serves {@code /http/<address>} and the
 * SOAP adapter {@code /cxf/<address>} on one host. A request is routed by its path: the adapter's prefix, then the address its
 * in endpoint names ({@link #ADDRESS}). A component reaches the port through {@link ComponentContext#http()}; only the node
 * implements it.
 *
 * <p>A consumer mounts its endpoint when it starts and closes the mount when it stops. Between the two, every request at the
 * mount's path reaches the consumer's handler, whatever its method, and the consumer answers it by its own protocol: which
 * methods it takes, the body limit, streaming the body into the blob store, the message's own virtual thread and the status
 * from the flow's answer are the adapter's, as they would be on a port of its own. Before any of the body is read, the
 * consumer enters the message ({@link dev.rail8.api.Entry#enter}) with what {@link #presented} reads from the request, and
 * the request stays paused until the entry decides. The node answers only what no mount can:
 * 404 for a path that no flow serves; 503 with {@code Retry-After} for the path of a flow that is deployed but has no mount at
 * the moment (while a redeploy swaps it, while its consumer restarts, while it stops); 500 for a request whose handler threw
 * before it answered.
 *
 * @since 0.3
 */
public interface HttpIngress {

    /** A prefix's form: {@code /} and one segment, a lower-case letter, then at most 31 lower-case letters, digits or dashes. */
    String PREFIX_PATTERN = "^/[a-z][a-z0-9-]{0,31}$";

    /** The prefix kept for the platform itself; no component declares it. */
    String RESERVED_PREFIX = "/rail8";

    /**
     * An address's form: segments of {@code /} and at least one of {@code A-Z a-z 0-9 . _ ~ -}, none of them {@code .} or
     * {@code ..}, at most 256 characters in all.
     */
    String ADDRESS_PATTERN = "^(?=.{2,256}$)(/(?!\\.\\.?(/|$))[A-Za-z0-9._~-]+)+$";

    /**
     * The setting {@code address} of a sender: the path under the adapter's prefix that senders call, such as
     * {@code /orders}, matched exactly. A component with a prefix lists this field in its flow form.
     */
    Field<String> ADDRESS = Field.text("address", "Address", "The path under the adapter's prefix on the node's HTTP port that senders call, "
            + "such as /orders; matched exactly.").required().pattern(ADDRESS_PATTERN).in();

    /** The kinds the port reads for every adapter on it: what such an adapter answers from {@link Component#reads()}. */
    Set<CredentialKind> READS = Set.of(CredentialKind.BASIC, CredentialKind.API_KEY, CredentialKind.CERTIFICATE, CredentialKind.OAUTH2);

    /**
     * The headers by which a caller proves who it is, or chooses who it is, lower-case. The port removes every one of them,
     * in any case, from a request's head before a mount's handler gets the request, so no adapter on the port sees them or
     * builds a message with them; {@link #presented} still answers what they presented.
     *
     * @since 0.5
     */
    Set<String> PROOF_HEADERS = Set.of("authorization", "proxy-authorization", "x-api-key", "apikey", "rail8-sender",
            "rail8-proxy-secret", "x-forwarded-client-cert");

    /**
     * The names of the cookies of the node's own UI: its session and its device, each with and without {@code __Host-}. The UI
     * can share a host with the node's HTTP port, and a browser sends a host's cookies to every port of it. The port cuts each
     * cookie that {@link #platformCookie} finds from a request's {@code cookie} fields before a mount's handler gets the
     * request, and keeps the other cookies, joined into one {@code cookie} with {@code "; "}; a {@code cookie} left with none
     * is removed.
     *
     * @since 0.5
     */
    Set<String> PLATFORM_COOKIES = Set.of("rail8-session", "__Host-rail8-session", "rail8-device", "__Host-rail8-device");

    /**
     * Whether {@code cookie}, one pair of a {@code cookie} field or a whole {@code set-cookie} value, names one of the
     * {@link #PLATFORM_COOKIES}, read as the node's UI reads a cookie's name: what comes before the first {@code ;} and then
     * before the first {@code =}, with the white space that JavaScript's {@code String.prototype.trim} removes taken off
     * both ends, compared case-sensitively.
     *
     * @since 0.5
     */
    static boolean platformCookie(String cookie) {
        int semicolon = cookie.indexOf(';');
        String pair = semicolon < 0 ? cookie : cookie.substring(0, semicolon);
        int eq = pair.indexOf('=');
        int from = 0;
        int to = eq < 0 ? pair.length() : eq;
        while (from < to && trimmed(pair.charAt(from))) from++;
        while (to > from && trimmed(pair.charAt(to - 1))) to--;
        return PLATFORM_COOKIES.contains(pair.substring(from, to));
    }

    /** Whether JavaScript's {@code String.prototype.trim} removes {@code c}: its white space and line terminators. */
    private static boolean trimmed(char c) {
        return c >= '\t' && c <= '\r' || c == ' ' || c == '\u00A0' || c == '\u1680' || c >= '\u2000' && c <= '\u200A'
                || c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000' || c == '\uFEFF';
    }

    /** The port where none is open ({@code rail8 validate}, {@code rail8 test}): every mount fails. */
    HttpIngress NONE = (scheme, in, requests) -> Future.failedFuture(new IllegalStateException(
            "flow '" + in.flow() + "': no HTTP port is open here"));

    /**
     * Mounts the sender {@code in} on the port: the path is the prefix of the component of {@code scheme} followed by
     * {@code in}'s {@code address} setting, matched exactly against a request's path (the query aside, case-sensitive).
     *
     * <p>{@code requests} is called on the connection's event loop, once for every request at the path, before any of its body
     * is read, with the {@link #PROOF_HEADERS} and the {@link #PLATFORM_COOKIES} already gone from its head and from its
     * cookies. It must not block: every mount of every component shares the node's event loops, and a handler that blocks one
     * stalls every other request on it. A plugin runs inside the node as trusted code. It owns the request from then on and
     * ends its response.
     *
     * <p>The future fails, and nothing is mounted, with an {@link IllegalArgumentException} when the scheme's component declares
     * no prefix or the address is missing or not of {@link #ADDRESS_PATTERN}, and with an {@link IllegalStateException} when a
     * mount that is not closed holds the path or the port takes no mounts (none is open, or the node is closing). The consumer's
     * start fails with it, and the node does what it does with any failed start: it refuses a first deploy, rolls a redeploy
     * back, and starts the consumer again with back-off after a restore or a break. It may be called on any thread.
     *
     * @since 0.4
     * @deprecated an adapter mounts its endpoint with {@link #mount(EndpointScope, Handler)}; this stays for the components
     *             that have not moved onto the adapter contract
     */
    @Deprecated(since = "0.5")
    Future<Mount> mount(String scheme, Inbound in, Handler<HttpServerRequest> requests);

    /**
     * Mounts the endpoint {@code endpoint} of an adapter that receives on this port: the path is {@code "/"} and the adapter's
     * type followed by the endpoint's checked {@code address} setting, matched exactly against a request's path (the query
     * aside, case-sensitive). {@code requests} is called as for {@link #mount(String, Inbound, Handler)}, and the mount drains
     * as that one does: its {@link Mount#close()} completes once every request handed to {@code requests} has ended.
     *
     * <p>The future fails, and nothing is mounted, with an {@link IllegalStateException} when a mount that is not closed holds
     * the path or the port takes no mounts. The node's port overrides it; the default fails, as a port that is no node's
     * mounts nothing.
     *
     * @since 0.5
     */
    default Future<Mount> mount(EndpointScope endpoint, Handler<HttpServerRequest> requests) {
        return Future.failedFuture(new IllegalStateException("flow '" + endpoint.flow() + "': no HTTP port is open here"));
    }

    /**
     * What the caller of a request this port handed to a mount presented. The first proof present decides, in this order:
     * {@code Authorization} ({@code Basic}, or {@code Bearer}), then {@code X-API-Key}, then the client certificate. It reads
     * the head as it arrived, before the {@link #PROOF_HEADERS} were removed, and the TLS session, never the body. Call it
     * inside the mount's handler, while it handles the request: the port keeps what a caller presented only for that call, and
     * at any other time, or for a request it did not hand on, it presents nothing, which a check refuses. The node's port
     * overrides it; the default presents nothing.
     *
     * @since 0.4
     */
    default Presented presented(HttpServerRequest request) {
        return new Presented.Nothing(Presented.Via.of("", false));
    }

    /**
     * Ends a request this port handed to a mount with the whole HTTP answer to {@code refused}: its status (401 with
     * {@code WWW-Authenticate: Basic} for an unknown caller, 403, 400, 429 or 503), {@code Retry-After} in whole seconds when
     * it waits, and the body {@code {"code": …, "error": …}} with the fixed text of its code. A request with a body has its
     * connection closed, or its HTTP/2 stream reset, so the refused body is never read. A request whose answer was already
     * begun is left as it is. The node's port overrides it; the default throws an {@link IllegalStateException}, since a
     * port that is no node's hands no request to a mount.
     *
     * @since 0.4
     */
    default void refuse(HttpServerRequest request, Refused refused) {
        throw new IllegalStateException("this HTTP port answers no refusal: it hands no request to a mount");
    }

    /**
     * One endpoint mounted on the port.
     *
     * @since 0.3
     */
    interface Mount {

        /**
         * The URL of the mount on the node's own socket: the port's scheme, host and port as it listens, then the mount's path.
         * Behind a proxy or a published container port, senders call another host and port at the same path.
         */
        URI url();

        /**
         * Unmounts: from the call on no request reaches the handler, and the path is free for a new mount at once. Completes
         * once every request already handed to the handler has ended its response or lost its connection; the node resets those
         * still open at its stop deadline. Calling it again returns the same future. It never fails.
         */
        Future<Void> close();
    }
}
