/**
 * The {@code http} adapter: {@link dev.rail8.components.http.HttpAdapter}. Its inputs are served on the node's HTTP port
 * under {@code /http} (sync reply, 202, 413, 503 + Retry-After); its connections send with the Vert.x client (the body
 * streamed and re-opened per send, the response as the reply). Depends on rail8-api only.
 *
 * @since 0.1
 */
package dev.rail8.components.http;
