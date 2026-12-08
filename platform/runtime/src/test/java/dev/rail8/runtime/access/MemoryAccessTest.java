package dev.rail8.runtime.access;

import io.vertx.core.json.JsonObject;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** {@link AccessContract} for {@link MemoryAccess}: the nodes share one {@link MemoryAccess.Store}. */
class MemoryAccessTest extends AccessContract {

    final MemoryAccess.Store store = new MemoryAccess.Store();

    @Override
    Access node(Clock clock, PasswordHash hash, HashPlaces places, Optional<String> adminToken) {
        return new MemoryAccess(store, clock, hash, places, new SecureRandom(), adminToken);
    }

    @Override
    void closeBridge() {
        store.closeBridge();
    }

    @Override
    List<JsonObject> audit() {
        return store.audit();
    }

    @Override
    void limitNames(int count) {
        ((Accounts) a).transaction(tx -> {
            for (int i = 0; i < count; i++) tx.claim("limited-" + i, NAME_ROW, T0);
            return null;
        });
    }

    @Override
    Seed seed() {
        return new Seed() {
            @Override public void format(int format) {
                store.format(format);
            }

            @Override public void directoryAge(Duration maxAge) {
                store.directoryAge(maxAge);
            }

            @Override public void ownRole(String id, List<String> actions) {
                store.ownRole(id, actions);
            }

            @Override public void team(String name) {
                store.team(name);
            }

            @Override public void administers(String team, String user) {
                store.administers(team, user);
            }

            @Override public void group(String name, Optional<String> team) {
                store.group(name, team);
            }

            @Override public void member(String group, String user, Membership membership) {
                store.member(group, user, membership);
            }

            @Override public long assign(Optional<String> user, Optional<String> group, String role, Optional<String> team,
                                         Optional<String> kind, String pattern, Optional<String> managedBy, Optional<Instant> notAfter) {
                return store.assign(user, group, role, team, kind, pattern, managedBy, notAfter);
            }

            @Override public void unassign(long id) {
                store.unassign(id);
            }

            @Override public void protect(String kind, String name) {
                store.protect(kind, name);
            }

            @Override public void owns(String team, String kind, String pattern) {
                store.owns(team, kind, pattern);
            }
        };
    }
}
