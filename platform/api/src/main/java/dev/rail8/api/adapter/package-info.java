/**
 * The adapter contract: what an adapter is ({@link dev.rail8.api.adapter.Adapter} and its
 * {@link dev.rail8.api.adapter.Description}), its receive part ({@link dev.rail8.api.adapter.Receive}) and send part
 * ({@link dev.rail8.api.adapter.Send}), and the scopes through which it reaches the platform's services: the whole adapter
 * ({@link dev.rail8.api.adapter.AdapterScope}), one flow's entry point ({@link dev.rail8.api.adapter.EndpointScope}), one
 * connection ({@link dev.rail8.api.adapter.ConnectionScope}) and one message ({@link dev.rail8.api.adapter.Arrival},
 * {@link dev.rail8.api.adapter.Dispatch}).
 *
 * <p>The node finds an adapter with {@link java.util.ServiceLoader} as {@code dev.rail8.api.adapter.Adapter}. The scopes,
 * {@link dev.rail8.api.adapter.Use}, {@link dev.rail8.api.adapter.Arrival} and {@link dev.rail8.api.adapter.Dispatch} are
 * implemented only by the node and by the testkit, so they grow by methods; what an adapter implements grows by default
 * methods only.
 *
 * <p>Every value is present unless it is marked {@code @Nullable}.
 */
@NullMarked
package dev.rail8.api.adapter;

import org.jspecify.annotations.NullMarked;
