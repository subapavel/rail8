package dev.rail8.runtime.deploy;

import dev.rail8.core.node.InMemoryMembership;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The in-memory record of what runs passes the contract: its work is a set of flows the case fills, an admitted write stays
 * open until its admission ends, and its audit rows are refused by subject; its listings are checked against an in-memory
 * membership on the case's fake clock.
 */
class InMemoryFlowRecordStoreTest extends FlowRecordStoreContract {

    static final Duration LEASE = Duration.ofSeconds(30);

    final InMemoryMembership membership = new InMemoryMembership(clock);
    /** The flows with work left. */
    final Set<String> queued = ConcurrentHashMap.newKeySet();
    /** Each node joined, with its epoch: the ones {@link #release} renews. */
    final Map<String, Long> joined = new TreeMap<>();
    /** The subjects whose audit rows cannot be written. */
    final Set<String> refused = ConcurrentHashMap.newKeySet();

    @Override
    protected FlowRecordStore emptyStore(long ranMax) {
        return new InMemoryFlowRecordStore(clock, membership, queued::contains, row -> !refused.contains(row.subject()), ranMax);
    }

    InMemoryFlowRecordStore memory() {
        return (InMemoryFlowRecordStore) store;
    }

    @Override
    protected List<InMemoryFlowRecordStore.Audited> audited() {
        return memory().audited();
    }

    @Override
    protected AutoCloseable refuseAudit(String subject) {
        refused.add(subject);
        return () -> refused.remove(subject);
    }

    @Override
    protected void raiseGenerationOutsideTheLock() {
        memory().raiseGeneration();
    }

    @Override
    protected void admit(String... flows) {
        memory().admit(List.of(flows)).await().end();
    }

    @Override
    protected AutoCloseable admitOpen(String... flows) {
        InMemoryFlowRecordStore.Admitted admitted = memory().admit(List.of(flows)).await();
        return admitted::end;
    }

    @Override
    protected void work(String flow, boolean queue) {
        if (queue) queued.add(flow);
        else queued.remove(flow);
    }

    @Override
    protected long join(String node) {
        long epoch = membership.join(node, LEASE).await();
        joined.put(node, epoch);
        return epoch;
    }

    /** Lets {@code node}'s lease end while the others renew theirs, then releases it, as a peer releases an ended lease. */
    @Override
    protected void release(String node) {
        clock.advance(LEASE.plusSeconds(1));
        joined.forEach((other, epoch) -> {
            if (!other.equals(node)) membership.renew(other, epoch, LEASE).await();
        });
        membership.release(List.of(node)).await();
    }
}
