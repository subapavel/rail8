/**
 * The node's driver of the adapter contract: an adapter's description seen as one of the node's components
 * ({@link dev.rail8.runtime.adapter.AdapterComponent}), and its receive part run per endpoint, the node doing the per-message
 * work behind {@link dev.rail8.api.adapter.EndpointScope#arrive} and {@link dev.rail8.api.adapter.Arrival#deliver}.
 */
package dev.rail8.runtime.adapter;
