package dev.rail8.runtime.feed;

import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * Where the feed finds ClickHouse, and how it paces itself.
 *
 * @param url         {@code RAIL8_CLICKHOUSE_URL}: {@code http://host:8123/database} or {@code https://…}; the path names the database
 * @param user        {@code RAIL8_CLICKHOUSE_USER} ({@code default})
 * @param password    {@code RAIL8_CLICKHOUSE_PASSWORD} (empty), never shown by {@link #toString()}
 * @param sslRootCert {@code RAIL8_CLICKHOUSE_SSL_ROOT_CERT}: the PEM CA that signs the server's certificate of an {@code https} URL
 * @param options     the {@code RAIL8_FEED_*} keys
 */
public record FeedConfig(URI url, String user, String password, Optional<Path> sslRootCert, FeedOptions options) {

    public FeedConfig {
        Objects.requireNonNull(url, "url");
        String scheme = url.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("RAIL8_CLICKHOUSE_URL must be an http:// or https:// URL (the value is not shown)");
        }
        if (url.getHost() == null || url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null) {
            throw new IllegalArgumentException("RAIL8_CLICKHOUSE_URL must be a scheme, a host, an optional port and the database as its path,"
                    + " with no user, query or fragment (the value is not shown)");
        }
        if (!database(url).matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("RAIL8_CLICKHOUSE_URL must name the database as its path, letters, digits and _ (the value is not shown)");
        }
        Objects.requireNonNull(user, "user");
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(sslRootCert, "sslRootCert");
        Objects.requireNonNull(options, "options");
    }

    /** The database the URL's path names. */
    public String database() {
        return database(url);
    }

    private static String database(URI url) {
        String path = url.getPath() == null ? "" : url.getPath();
        return path.startsWith("/") ? path.substring(1) : path;
    }

    @Override public String toString() {
        return "FeedConfig[url=" + url + ", user=" + user + ", password=(not shown), sslRootCert=" + sslRootCert + ", options=" + options + "]";
    }
}
