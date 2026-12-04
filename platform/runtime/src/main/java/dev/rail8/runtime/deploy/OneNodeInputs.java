package dev.rail8.runtime.deploy;

import dev.rail8.api.adapter.Mode;
import dev.rail8.core.node.Inputs;
import io.vertx.core.Future;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The {@link Inputs} of deployments that run alone, with no pool to share inputs with (dev, tests and tools): a place held by one
 * lasting connection is granted to a claim while no holding of it is left, with no wait, and the start barrier never bars. It
 * keeps no schedule: a place in rounds is never granted.
 *
 * @since 0.1
 */
public final class OneNodeInputs implements Inputs {

    /** Each place held, by its token. */
    private final Map<String, Long> held = new HashMap<>();
    private long tokens;

    @Override
    public synchronized Future<Tick> tick(String node, long epoch, long attempt, Duration fence, List<Claim> claims, Set<Long> adopted) {
        List<Holding> released = new ArrayList<>();
        held.entrySet().removeIf(e -> {
            if (adopted.contains(e.getValue())) return false;
            released.add(new Holding(e.getKey(), e.getValue()));
            return true;
        });
        List<Grant> granted = new ArrayList<>();
        for (Claim c : claims) {
            if (c.mode() != Mode.CONNECTION || held.containsKey(c.place())) continue;
            long token = ++tokens;
            held.put(c.place(), token);
            granted.add(new Grant(new Holding(c.place(), token), Duration.ZERO));
        }
        return Future.succeededFuture(new Tick(released, granted));
    }

    @Override
    public synchronized Future<Boolean> release(String node, long epoch, Holding holding) {
        return Future.succeededFuture(held.remove(holding.place(), holding.token()));
    }

    @Override
    public Future<Optional<Due>> release(String node, long epoch, Holding holding, Round round, Result result) {
        return Future.succeededFuture(Optional.empty());   // never granted
    }

    @Override
    public Future<Optional<Duration>> barrier(String flow, String revision, @Nullable String place) {
        return Future.succeededFuture(Optional.of(Duration.ZERO));
    }
}
