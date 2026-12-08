package dev.rail8.runtime.copies;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * The copies' pool as the answering node sees it.
 *
 * @param pool the installation's row; empty while nobody set one, and the copies are off
 * @param nodeBase the answering node's {@code RAIL8_GIT_BASE}, as the row must name it
 * @param nodeFolder the answering node's {@code RAIL8_GIT_PATH}, as the row must name it
 * @param caps the bounds
 * @since 0.1
 */
public record PoolState(Optional<Pool> pool, String nodeBase, String nodeFolder, CopiesLimits caps) {

    public PoolState {
        Objects.requireNonNull(pool, "pool");
        Objects.requireNonNull(nodeBase, "nodeBase");
        Objects.requireNonNull(nodeFolder, "nodeFolder");
        Objects.requireNonNull(caps, "caps");
    }

    /**
     * What an administrator sets of the pool.
     *
     * @param state open or closed
     * @param base the git base the copies read: the answering node's {@code RAIL8_GIT_BASE}
     * @param folder the package's folder: the answering node's {@code RAIL8_GIT_PATH}
     * @param branch the branch copies are opened on, {@code refs/heads/…}
     */
    public record Setting(State state, String base, String folder, String branch) {
        public Setting {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(folder, "folder");
            Objects.requireNonNull(branch, "branch");
        }
    }

    /** Whether copies are opened and saved into, or only read, discarded and removed. */
    public enum State {
        OPEN("open"), CLOSED("closed");

        private final String id;

        State(String id) {
            this.id = id;
        }

        /** As the API and the table name it. */
        public String id() {
            return id;
        }

        /** The state named {@code id}; empty for none. */
        public static Optional<State> byId(String id) {
            for (State state : values()) {
                if (state.id.equals(id)) return Optional.of(state);
            }
            return Optional.empty();
        }
    }

    /**
     * The installation's row of the copies.
     *
     * @param state open or closed
     * @param base the git base the copies read, as a node writes {@code RAIL8_GIT_BASE}
     * @param folder the package's folder in each repository, {@code RAIL8_GIT_PATH}
     * @param branch the one branch copies are opened on, {@code refs/heads/…}
     * @param setBy who set it last, by name
     * @param setAt when
     * @param copies the copies of the installation
     * @param bytes the bytes of every copy, exact
     * @param minuteFrom when the minute of {@code minuteBytes} began
     * @param minuteBytes the bytes saved in that minute
     * @param hourFrom when the hour of {@code hourBytes} began
     * @param hourBytes the bytes saved in that hour
     */
    public record Pool(State state, String base, String folder, String branch, String setBy, Instant setAt, int copies, long bytes,
                       Instant minuteFrom, long minuteBytes, Instant hourFrom, long hourBytes) {
        public Pool {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(folder, "folder");
            Objects.requireNonNull(branch, "branch");
            Objects.requireNonNull(setBy, "setBy");
            Objects.requireNonNull(setAt, "setAt");
            Objects.requireNonNull(minuteFrom, "minuteFrom");
            Objects.requireNonNull(hourFrom, "hourFrom");
        }
    }
}
