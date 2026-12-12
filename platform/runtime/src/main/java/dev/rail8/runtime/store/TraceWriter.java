package dev.rail8.runtime.store;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** A bounded, single-flight queue. Offers never wait for the sink or for room. */
final class TraceWriter implements AutoCloseable {
    private record Entry(String execution, long weight, Runnable write) {}
    private static final class Budget {
        int count;
        long bytes;
    }
    private final Map<String, Budget> executions = new HashMap<>();
    private final ArrayDeque<Entry> pending = new ArrayDeque<>();
    private final int slots;
    private final long capacity;
    private final LongAdder omitted = new LongAdder();
    private long bytes;
    private int count;
    private boolean running;
    private boolean closed;

    TraceWriter(int slots, long capacity) {
        this.slots = slots;
        this.capacity = capacity;
    }

    boolean offer(long weight, Runnable write) { return offer(null, weight, write); }

    synchronized boolean offer(String execution, long weight, Runnable write) {
        if (closed || weight < 0 || count == slots || weight > capacity - bytes) {
            omitted.increment();
            return false;
        }
        if (execution != null) {
            Budget budget = executions.get(execution);
            if (weight > (4L << 20) || (budget != null && (budget.count >= 256 || weight > (4L << 20) - budget.bytes))) {
                omitted.increment();
                return false;
            }
            if (budget == null) {
                budget = new Budget();
                executions.put(execution, budget);
            }
            budget.count++;
            budget.bytes += weight;
        }
        pending.addLast(new Entry(execution, weight, write));
        bytes += weight;
        count++;
        if (!running) {
            running = true;
            Thread.ofVirtual().name("rail8-visit-writer").start(this::drain);
        }
        return true;
    }

    private void drain() {
        for (;;) {
            Entry next;
            synchronized (this) {
                next = pending.pollFirst();
                if (next == null) {
                    running = false;
                    notifyAll();
                    return;
                }
            }
            try {
                next.write.run();
            } catch (Exception failed) {
                omitted.increment();
            } finally {
                synchronized (this) {
                    count--;
                    bytes -= next.weight;
                    if (next.execution != null) {
                        Budget budget = executions.get(next.execution);
                        budget.bytes -= next.weight;
                        if (--budget.count == 0) executions.remove(next.execution);
                    }
                }
            }
        }
    }

    long omitted() { return omitted.sum(); }
    synchronized int count() { return count; }
    synchronized long weight() { return bytes; }

    @Override public synchronized void close() {
        closed = true;
        boolean interrupted = false;
        while (running) {
            try {
                wait();
            } catch (InterruptedException stopped) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
