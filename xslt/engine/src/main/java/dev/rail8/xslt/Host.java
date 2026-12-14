package dev.rail8.xslt;

import java.time.InstantSource;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;

/** What the engine takes from its host: the clock, the implicit time zone, and where diagnostics go. */
public record Host(InstantSource clock, ZoneId implicitZone, Diagnostics diagnostics) {

    public Host {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(implicitZone, "implicitZone");
        Objects.requireNonNull(diagnostics, "diagnostics");
    }

    /** The system clock, UTC as the implicit zone, and diagnostics that are discarded. */
    public static Host sandboxed() { return new Host(InstantSource.system(), ZoneOffset.UTC, Diagnostics.discard()); }
}
