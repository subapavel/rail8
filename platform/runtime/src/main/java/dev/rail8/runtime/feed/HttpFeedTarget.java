package dev.rail8.runtime.feed;

import io.vertx.core.Future;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * The feed's ClickHouse over its HTTP interface, with Vert.x's own non-blocking client: one POST a request. An insert pins every
 * setting that decides whether it is synchronous and how it is cut into blocks, so a server profile cannot change them and a
 * repeated request carries the same tokens block by block. Success is status 200 without an {@code X-ClickHouse-Exception-Code}
 * header, after the whole body was sent; every other answer, a refused or broken connection and a time-out fail with
 * {@link TargetFailure}.
 */
public final class HttpFeedTarget implements FeedTarget, AutoCloseable {

    /** How much of ClickHouse's answer a failure's message keeps. */
    static final int MESSAGE_MAX = 2_000;

    private final HttpClientAgent client;
    private final FeedConfig config;
    private final String base;

    /** A client of {@code config}'s ClickHouse with at most {@code connections} connections. */
    public HttpFeedTarget(Vertx vertx, FeedConfig config, int connections) {
        this.config = config;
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
        Future<Buffer> chain = Future.succeededFuture();
        for (String statement : statements) {
            chain = chain.compose(done -> post(Map.of("wait_end_of_query", "1"), Buffer.buffer(statement)));
        }
        return chain.mapEmpty();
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
