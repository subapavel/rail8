package dev.rail8.runtime.copies;

import dev.rail8.api.Timer;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * At most {@code permits} holders at once; a caller waits at most {@code wait} on the node's timer for a permit, in the order
 * callers came, and past it is refused 503 {@code busy}. At most {@code queue} callers wait: the next is refused at once.
 */
final class Gate {

    private final int permits;
    private final int queue;
    private final Duration wait;
    private final Timer timer;
    private final String what;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<CompletableFuture<Void>> waiting = new ArrayDeque<>();
    private int free;

    /**
     * @param what what the holders do, as a refusal names it: {@code computing}, {@code calling the git host}
     */
    Gate(int permits, int queue, Duration wait, Timer timer, String what) {
        if (permits < 1) throw new IllegalArgumentException("permits must be at least 1, was " + permits);
        if (queue < 1) throw new IllegalArgumentException("queue must be at least 1, was " + queue);
        this.permits = permits;
        this.queue = queue;
        this.wait = Objects.requireNonNull(wait, "wait");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.what = Objects.requireNonNull(what, "what");
        this.free = permits;
    }

    /** A permit, held until the answer is closed; 503 {@code busy} when none came within the wait. */
    Permit enter() throws CopyRefused {
        CompletableFuture<Void> mine;
        lock.lock();
        try {
            if (free > 0) {
                free--;
                return new Permit();
            }
            if (waiting.size() >= queue) throw CopyRefused.busy(what);
            mine = new CompletableFuture<>();
            waiting.add(mine);
        } finally {
            lock.unlock();
        }
        Timer.Cancellable deadline = timer.schedule(wait, () -> {
            lock.lock();
            try {
                if (waiting.remove(mine)) mine.completeExceptionally(CopyRefused.busy(what));
            } finally {
                lock.unlock();
            }
        });
        try {
            mine.join();
            return new Permit();
        } catch (CompletionException refused) {
            throw (CopyRefused) refused.getCause();
        } finally {
            deadline.cancel();
        }
    }

    /** The permits held now. */
    int held() {
        lock.lock();
        try {
            return permits - free;
        } finally {
            lock.unlock();
        }
    }

    /** One permit: closing it hands it to the first caller waiting, or frees it. */
    final class Permit implements AutoCloseable {

        private boolean closed;

        @Override
        public void close() {
            lock.lock();
            try {
                if (closed) return;
                closed = true;
                CompletableFuture<Void> next = waiting.poll();
                if (next != null) next.complete(null);
                else free++;
            } finally {
                lock.unlock();
            }
        }
    }
}
