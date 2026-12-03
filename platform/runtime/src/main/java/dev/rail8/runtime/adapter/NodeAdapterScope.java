package dev.rail8.runtime.adapter;

import dev.rail8.api.IdGenerator;
import dev.rail8.api.Timer;
import dev.rail8.api.adapter.AdapterScope;
import dev.rail8.api.plugin.HttpIngress;
import io.vertx.core.Vertx;

import java.time.Clock;
import java.util.Objects;

/** The node's scope of one adapter: its clock, timer, ids, Vert.x and HTTP port. */
record NodeAdapterScope(Clock clock, Timer timer, IdGenerator ids, Vertx vertx, HttpIngress http) implements AdapterScope {
    NodeAdapterScope {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(timer, "timer");
        Objects.requireNonNull(ids, "ids");
        Objects.requireNonNull(vertx, "vertx");
        Objects.requireNonNull(http, "http");
    }
}
