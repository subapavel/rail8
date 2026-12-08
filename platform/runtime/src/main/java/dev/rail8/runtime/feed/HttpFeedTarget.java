package dev.rail8.runtime.feed;

import dev.rail8.api.Timer;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.PemTrustOptions;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The feed's ClickHouse over its HTTP interface, with Vert.x's own non-blocking client: one POST a request. An insert pins every
 * setting that decides whether it is synchronous and how it is cut into blocks, so a server profile cannot change them and a
 * repeated request carries the same tokens block by block. Success is status 200 without an {@code X-ClickHouse-Exception-Code}
 * header, after the whole body was sent; every other answer, a refused or broken connection and a time-out fail with
 * {@link TargetFailure}. A mutation of {@link #apply} is submitted while rows match it and then polled in {@code system.mutations}.
 */
public final class HttpFeedTarget implements FeedTarget, AutoCloseable {

    /** How much of ClickHouse's answer a failure's message keeps. */
    static final int MESSAGE_MAX = 2_000;
    /** How often a running mutation is asked whether it is done. */
    static final Duration POLL = Duration.ofMillis(200);
    /** {@code alter table <t> delete where <c>} or {@code alter table <t> update <assignments> where <c>}: the table and the condition. */
    private static final Pattern MUTATION = Pattern.compile("(?is)alter\\s+table\\s+([a-z_][a-z0-9_]*)\\s+(?:delete|update\\s.+?)\\s+where\\s+(.+)");

    private final HttpClientAgent client;
    private final FeedConfig config;
    private final Timer timer;
    private final String base;

    /** A client of {@code config}'s ClickHouse with at most {@code connections} connections; {@code timer} paces the polls of a mutation. */
    public HttpFeedTarget(Vertx vertx, FeedConfig config, int connections, Timer timer) {
        this.config = config;
        this.timer = timer;
        HttpClientOptions options = new HttpClientOptions().setKeepAlive(true);
        if ("https".equals(config.url().getScheme())) {
            options.setSsl(true).setVerifyHost(true);
            config.sslRootCert().ifPresent(ca -> options.setTrustOptions(new PemTrustOptions().addCertPath(ca.toString())));
        }
        this.client = vertx.createHttpClient(options, new PoolOptions().setHttp1MaxSize(connections));
        int port = config.url().getPort();
        this.base = config.url().getScheme() + "://" + config.url().getHost() + (port < 0 ? "" : ":" + port) + "/";
    }

    @Override public Future<Void> insert(String table, String token, Buffer rows) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("query", "INSERT INTO " + table + " FORMAT JSONEachRow");
        query.put("insert_deduplication_token", token);
        query.put("insert_deduplicate", "1");
        query.put("deduplicate_blocks_in_dependent_materialized_views", "1");
        query.put("async_insert", "0");
        query.put("wait_end_of_query", "1");
        query.put("input_format_parallel_parsing", "0");
        query.put("max_insert_block_size", "1048576");
        query.put("min_insert_block_size_rows", "1048576");
        query.put("min_insert_block_size_bytes", "268435456");
        query.put("date_time_input_format", "best_effort");
        query.put("max_execution_time", Long.toString(Math.max(1, config.options().timeout().toSeconds())));
        return post(query, rows).mapEmpty();
    }

    @Override public Future<Void> apply(List<String> statements) {
        Future<Void> chain = Future.succeededFuture();
        for (String statement : statements) {
            Matcher m = MUTATION.matcher(statement.strip());
            long polls = Math.max(1, config.options().timeout().toMillis() / POLL.toMillis());
            chain = chain.compose(done -> m.matches() ? mutate(statement, m.group(1), m.group(2), polls, false)
                    : post(Map.of("wait_end_of_query", "1"), Buffer.buffer(statement)).mapEmpty());
        }
        return chain;
    }

    /**
     * Drives one mutation of {@code table} to its end: done when none of the table's mutations runs and no row matches
     * {@code where}; submitted once while none runs and rows match; polled every {@link #POLL} while one runs, at most
     * {@code polls} times more.
     */
    private Future<Void> mutate(String statement, String table, String where, long polls, boolean submitted) {
        String check = "select (select count() from system.mutations where database = currentDatabase() and table = '" + table + "' and not is_done),"
                + " (select count() from (select 1 from " + table + " where " + where + " limit 1)) format TabSeparated";
        return post(Map.of(), Buffer.buffer(check)).compose(answer -> {
            String[] counts = answer.toString(StandardCharsets.UTF_8).trim().split("\t");
            boolean running = Long.parseLong(counts[0]) > 0;
            boolean matching = Long.parseLong(counts[1]) > 0;
            if (!running && !matching) return Future.succeededFuture();
            if (!running && !submitted) {
                return post(Map.of("mutations_sync", "0"), Buffer.buffer(statement)).compose(sent -> mutate(statement, table, where, polls, true));
            }
            if (!running) return Future.failedFuture(new TargetFailure("rows of " + table + " still match after its mutation ended: " + statement, 0));
            if (polls <= 0) {
                return Future.failedFuture(new TargetFailure("a mutation of " + table + " still runs after " + config.options().timeout(), 0));
            }
            Promise<Void> later = Promise.promise();
            timer.schedule(POLL, later::complete);
            return later.future().compose(waited -> mutate(statement, table, where, polls - 1, submitted));
        });
    }

    @Override public Future<Long> maxTx(String table) {
        return post(Map.of(), Buffer.buffer("select max(tx) from " + table + " format TabSeparated"))
                .map(answer -> Long.parseUnsignedLong(answer.toString(StandardCharsets.UTF_8).trim()));
    }

    @Override public Future<Integer> schemaVersion() {
        return apply(List.of("create table if not exists schema_version (version UInt32, applied_at DateTime) engine = MergeTree order by version"))
                .compose(created -> post(Map.of(), Buffer.buffer("select max(version) from schema_version FORMAT TabSeparated")))
                .map(answer -> Integer.parseInt(answer.toString(StandardCharsets.UTF_8).trim()));
    }

    /** POSTs {@code body} to the database with {@code query} as the URL's parameters; the answer's body on success. */
    private Future<Buffer> post(Map<String, String> query, Buffer body) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("database", config.database());
        all.putAll(query);
        String uri = base + "?" + all.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
        RequestOptions request = new RequestOptions().setMethod(HttpMethod.POST).setAbsoluteURI(uri)
                .setTimeout(config.options().timeout().toMillis())
                .putHeader("X-ClickHouse-User", config.user()).putHeader("X-ClickHouse-Key", config.password());
        return client.request(request)
                .compose(req -> req.send(body))
                .compose(res -> res.body().compose(answer -> answered(res, answer)))
                .recover(failed -> Future.failedFuture(failed instanceof TargetFailure t ? t
                        : new TargetFailure("ClickHouse did not answer: " + failed, 0)));
    }

    private static Future<Buffer> answered(HttpClientResponse res, Buffer answer) {
        String code = res.getHeader("X-ClickHouse-Exception-Code");
        if (res.statusCode() == 200 && code == null) return Future.succeededFuture(answer);
        String text = answer.toString(StandardCharsets.UTF_8);
        if (text.length() > MESSAGE_MAX) text = text.substring(0, MESSAGE_MAX);
        int exception;
        try {
            exception = code == null ? 0 : Integer.parseInt(code.trim());
        } catch (NumberFormatException notANumber) {
            exception = 0;
        }
        return Future.failedFuture(new TargetFailure("ClickHouse answered " + res.statusCode()
                + (code == null ? "" : " with exception code " + code) + ": " + text.strip(), exception));
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override public void close() {
        client.close();
    }
}
