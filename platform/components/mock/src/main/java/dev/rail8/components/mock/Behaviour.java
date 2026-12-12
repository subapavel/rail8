package dev.rail8.components.mock;

import dev.rail8.api.NackException;
import dev.rail8.api.adapter.RetryCondition;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What a mocked endpoint does with a message — the {@code mocks} entry of a flow's {@code *.test.yaml} (schema v1
 * {@code behaviour}): answer with a fixture ({@code reply}), after a {@code delay}, or {@code fail} with an HTTP status, a
 * transport fault or a retry condition of the adapter ({@code {on, code}}), from the {@code after}-th send on or on {@code every} n-th send. On the consumer side, {@code files}
 * names the fixtures a polling consumer finds where it polls at its start; {@code messages} names them the same way, never
 * beside {@code files}.
 *
 * @param reply the fixture file the reply body comes from; empty = the request echoed
 * @param delay the wait before answering, through the injected timer
 * @param fail the failure, if any
 * @param after the first send (1-based) the failure applies to; 1 = from the start
 * @param every of the sends from {@code after} on, every n-th fails; 1 = every send
 * @param feed the fixtures a consumer is fed at its start: a glob over file names (its last segment) in a directory,
 *              resolved against {@code baseDir} (the package root: a path from it); empty = none
 * @since 0.1
 */
public record Behaviour(Optional<Path> reply, Duration delay, Optional<Failure> fail, Optional<Feed> feed, int after, int every) {

    /** A literal directory and the glob applied to its file names. */
    public record Feed(Path directory, String pattern) {
        static Feed from(Path base, String glob) {
            int name = glob.lastIndexOf('/') + 1;
            return new Feed(base.resolve(glob.substring(0, name)).normalize(), glob.substring(name));
        }

        /** The matching regular files, in name order. */
        public List<Path> fixtures() throws IOException {
            PathMatcher matcher = directory.getFileSystem().getPathMatcher("glob:" + pattern);
            try (Stream<Path> listed = Files.list(directory)) {
                return listed.filter(p -> Files.isRegularFile(p) && matcher.matches(p.getFileName())).sorted().toList();
            }
        }
    }

    /** A transport fault or an HTTP status to fail with. @since 0.1 */
    public sealed interface Failure permits Status, Fault, Condition {}

    /** An HTTP-style status; 5xx and 429 are retryable. @since 0.1 */
    public record Status(int code) implements Failure {
        public Status {
            if (code < 400 || code > 599) throw new IllegalArgumentException("fail must be a 4xx or 5xx status, was " + code);
        }
        public boolean retryable() { return code >= 500 || code == 429; }
    }

    /** A transport-level fault: {@code timeout} and {@code reset} are retryable, {@code malformed} is not. @since 0.1 */
    public enum Fault implements Failure {
        TIMEOUT, RESET, MALFORMED;

        public boolean retryable() { return this != MALFORMED; }
    }

    /**
     * A retry condition of the mocked adapter met, {@code on}, with its {@code code} when it takes codes: such as
     * {@code {on: status, code: 404}} for HTTP. The send fails with a retryable Nack that carries the condition as its cause, so
     * the send step's {@code retryOn} decides; a step without one retries it.
     *
     * @since 0.5
     */
    public record Condition(String on, OptionalLong code) implements Failure {
        public Condition {
            Objects.requireNonNull(on, "on");
            Objects.requireNonNull(code, "code");
            if (on.isEmpty()) throw new IllegalArgumentException("fail.on names a retry condition of the adapter");
        }

        /** The failure of a send that met this condition, its reason {@code reason}. */
        public NackException failure(String reason) {
            NackException nack = new NackException(reason, true);
            nack.initCause(new Met(on, code));
            return nack;
        }

        @Override
        public String toString() {
            return on + (code.isPresent() ? " " + code.getAsLong() : "");
        }
    }

    /** The retry condition a mocked send met, as the cause of the Nack it fails with. */
    static final class Met extends RuntimeException implements RetryCondition.Met {
        private static final long serialVersionUID = 1L;
        private final String condition;
        private final OptionalLong code;

        Met(String condition, OptionalLong code) {
            super("the retry condition '" + condition + "'" + (code.isPresent() ? " with code " + code.getAsLong() : "") + " was met");
            this.condition = condition;
            this.code = code;
        }

        @Override public String condition() { return condition; }

        @Override public OptionalLong code() { return code; }
    }

    /** Echo at once, never fail. */
    public static final Behaviour ECHO = new Behaviour(Optional.empty(), Duration.ZERO, Optional.empty(), 1, 1, Optional.empty());

    private static final Pattern DURATION = Pattern.compile("(\\d+)(ms|s|m|h)");

    public Behaviour {
        Objects.requireNonNull(reply, "reply");
        Objects.requireNonNull(delay, "delay");
        Objects.requireNonNull(fail, "fail");
        Objects.requireNonNull(feed, "feed");
        if (delay.isNegative()) throw new IllegalArgumentException("delay must not be negative, was " + delay);
        if (after < 1) throw new IllegalArgumentException("after starts at 1, was " + after);
        if (every < 1) throw new IllegalArgumentException("every starts at 1, was " + every);
    }

    /** Accepts a feed already represented as a native path. */
    public Behaviour(Optional<Path> reply, Duration delay, Optional<Failure> fail, int after, int every, Optional<Path> files) {
        this(reply, delay, fail, files.map(path -> new Feed(path.resolveSibling(""), path.getFileName().toString())), after, every);
    }

    /** The feed as a path on file systems that allow glob characters in names. Use {@link #feed()} for portable access. */
    public Optional<Path> files() {
        return feed.map(f -> f.directory().resolve(f.pattern()));
    }

    /** A producer-side behaviour: no {@code files}. */
    public Behaviour(Optional<Path> reply, Duration delay, Optional<Failure> fail, int after, int every) {
        this(reply, delay, fail, after, every, Optional.empty());
    }

    /**
     * The schema's {@code behaviour} object; {@code reply} and {@code files} — or {@code messages}, read as {@code files} — resolve
     * against {@code baseDir} (the package root).
     *
     * @throws IllegalArgumentException a value the schema does not take, or {@code files} and {@code messages} both given
     */
    public static Behaviour from(Map<String, Object> node, Path baseDir) {
        Objects.requireNonNull(node, "behaviour");
        Objects.requireNonNull(baseDir, "baseDir");
        Optional<Path> reply = node.get("reply") instanceof String r && !r.isEmpty() ? Optional.of(baseDir.resolve(r).normalize()) : Optional.empty();
        Duration delay = node.get("delay") == null ? Duration.ZERO : parseDuration(String.valueOf(node.get("delay")));
        Optional<Failure> fail = Optional.ofNullable(node.get("fail")).map(Behaviour::failure);
        int after = node.get("after") instanceof Number n ? n.intValue() : 1;
        int every = node.get("every") instanceof Number n ? n.intValue() : 1;
        Object glob = node.get("files");
        if (glob != null && node.get("messages") != null) {
            throw new IllegalArgumentException("a behaviour feeds files or messages, not both: files '" + glob + "', messages '" + node.get("messages") + "'");
        }
        if (glob == null) glob = node.get("messages");   // fixture messages are fed as files are
        Optional<Feed> feed = glob instanceof String f && !f.isEmpty() ? Optional.of(Feed.from(baseDir, f)) : Optional.empty();
        return new Behaviour(reply, delay, fail, feed, after, every);
    }

    /** Whether the {@code n}-th send (1-based) fails: of the sends from {@code after} on, every {@code every}-th does. */
    public boolean failsOn(long n) {
        return fail.isPresent() && n >= after && (n - after + 1) % every == 0;
    }

    static Failure failure(Object node) {
        if (node instanceof Number n) return new Status(n.intValue());
        if (node instanceof Map<?, ?> m) {
            if (!(m.get("on") instanceof String on) || m.keySet().stream().anyMatch(k -> !"on".equals(k) && !"code".equals(k))
                    || m.get("code") != null && !(m.get("code") instanceof Number)) {
                throw new IllegalArgumentException("fail as a retry condition is {on, code}: on the condition's name, code a whole number, was " + node);
            }
            return new Condition(on, m.get("code") instanceof Number c ? OptionalLong.of(c.longValue()) : OptionalLong.empty());
        }
        return switch (String.valueOf(node)) {
            case "timeout" -> Fault.TIMEOUT;
            case "reset" -> Fault.RESET;
            case "malformed" -> Fault.MALFORMED;
            default -> throw new IllegalArgumentException("fail must be a status 400..599, timeout | reset | malformed or {on, code}, was '" + node + "'");
        };
    }

    static Duration parseDuration(String text) {
        Matcher m = DURATION.matcher(text);
        if (!m.matches()) throw new IllegalArgumentException("not a duration (<number>ms|s|m|h): '" + text + "'");
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "ms" -> Duration.ofMillis(n);
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            default -> Duration.ofHours(n);
        };
    }
}
