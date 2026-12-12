package dev.rail8.runtime.journal;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Generation-addressed ciphertext on an independent mount or already allocated pages of a shared tmpfs. */
final class TraceFiles {
    private static final long MAX_RECORD = (8L << 20) + RecordFormat.MAX_HEADER + 8L * ChunkedAead.TAG_BYTES;
    private static final long MAX_STAGING = 64L << 20;
    private final Path directory;
    private final JournalFiles files;
    private final JournalConfig config;
    private final Map<Long, Long> writing = new HashMap<>();
    private final Map<Long, Integer> readers = new HashMap<>();
    private boolean reconciled;

    TraceFiles(JournalConfig config, JournalFiles files) {
        this.config = config;
        this.directory = config.dir().resolve("trace");
        this.files = files;
    }

    private record Claim(Path stage, long block, long size, boolean slot) {}

    JournalRef copy(long generation, long length, InputStream encrypted) throws IOException {
        if (generation <= 0 || length < RecordFormat.MIN_LENGTH || length > MAX_RECORD) throw new IOException("invalid trace record");
        Claim claim = claim(generation, length);
        try {
            try (FileChannel out = files.open(claim.stage(), Set.of(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                byte[] chunk = new byte[64 << 10];
                for (long left = length; left > 0;) {
                    int count = (int) Math.min(left, chunk.length);
                    if (claim.slot()) count = withinPage(out, count, claim.block());
                    int got = encrypted.readNBytes(chunk, 0, count);
                    if (got != count) throw new EOFException("incomplete encrypted record");
                    JournalIo.writeFully(out, ByteBuffer.wrap(chunk, 0, got));
                    left -= got;
                }
                if (claim.slot()) {
                    out.position(claim.size() - TraceProvision.TRAILER);
                    JournalIo.writeFully(out, ByteBuffer.allocate(16).putLong(generation).putLong(length).flip());
                }
                out.force(true);
            }
            synchronized (this) {
                Files.move(claim.stage(), record(generation), StandardCopyOption.ATOMIC_MOVE);
                JournalIo.forceDir(files, directory);
                writing.remove(generation);
            }
            return new JournalRef(generation, 0, length);
        } finally {
            synchronized (this) { writing.remove(generation); }
        }
    }

    private synchronized Claim claim(long generation, long length) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("trace storage is not provisioned");
        reconcileProvisioning();
        if (writing.size() >= 8) throw new IOException("trace writes are busy");
        Path stage = directory.resolve(generation + ".stage");
        if (Files.exists(record(generation), LinkOption.NOFOLLOW_LINKS) || Files.exists(stage, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("trace generation already exists");
        }
        var storage = files.fileStore(directory);
        long block = storage.getBlockSize();
        if (block < 512 || block > 65_536) throw new IOException("unknown trace allocation size");
        boolean shared = sameVolume(directory, config.dir());
        if (shared) {
            if (!"tmpfs".equals(storage.type()) || TraceProvision.room(config.dir()) <= config.maxBytes()) {
                throw new IOException("no confirmed shared trace capacity");
            }
            Usage used = usage(directory, block, writing);
            if (used.charged > TraceProvision.LIMIT) throw new IOException("trace disk limit");
            Path free = null;
            long size = Long.MAX_VALUE;
            try (var entries = Files.newDirectoryStream(directory, "*.free")) {
                for (Path candidate : entries) {
                    long bytes = Files.size(candidate);
                    if (bytes < size && bytes >= block && bytes % block == 0
                            && bytes - TraceProvision.TRAILER - bytes / block + 1 >= length) {
                        free = candidate;
                        size = bytes;
                    }
                }
            }
            if (free == null) throw new IOException("no provisioned trace slot fits the record");
            used.requireStaging(size);
            verifyPages(free, size, block);
            Files.move(free, stage, StandardCopyOption.ATOMIC_MOVE);
            writing.put(generation, size);
            return new Claim(stage, block, size, true);
        }
        TraceBacking.requireIndependent(config.dir(), directory, storage);
        long cost = rounded(length, block);
        Usage used = usage(directory, block, writing);
        used.requireStaging(cost);
        if (used.charged > TraceProvision.LIMIT - cost || storage.getUsableSpace() < cost + used.outstanding) {
            throw new IOException("insufficient trace capacity");
        }
        Files.createFile(stage);
        writing.put(generation, cost);
        return new Claim(stage, block, length, false);
    }

    static boolean sameVolume(Path a, Path b) throws IOException {
        if (a.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            return Files.getAttribute(a, "unix:dev").equals(Files.getAttribute(b, "unix:dev"));
        }
        var first = Files.getFileStore(a);
        var second = Files.getFileStore(b);
        if (first.equals(second)) return true;
        try {
            return first.getAttribute("volume:vsn").equals(second.getAttribute("volume:vsn"));
        } catch (UnsupportedOperationException unknown) {
            throw new IOException("file system identity unavailable", unknown);
        }
    }

    private static void verifyPages(Path path, long size, long block) throws IOException {
        if (!Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS))) throw new IOException("aliased slot");
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] marker = new byte[1];
            for (long pos = block - 1; pos < size; pos += block) {
                JournalIo.read(ch, pos, marker, 1);
                if (marker[0] != TraceProvision.WITNESS) throw new IOException("unproven trace page allocation");
            }
        }
    }

    static long diskUsage(Path directory, long block) throws IOException {
        return usage(directory, block, Map.of()).charged;
    }

    private record Usage(long charged, long outstanding, long staged) {
        void requireStaging(long cost) throws IOException {
            if (cost > MAX_STAGING - staged) throw new IOException("trace staging limit");
        }
    }

    private static Usage usage(Path directory, long block, Map<Long, Long> writes) throws IOException {
        long used = 0;
        long remaining = 0;
        long staged = 0;
        int entries = 0;
        try (var paths = Files.newDirectoryStream(directory)) {
            for (Path path : paths) {
                if (++entries > TraceProvision.MAX_SLOTS || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("unknown or excessive trace allocations");
                }
                long actual = rounded(Files.size(path), block);
                long reserved = 0;
                String name = path.getFileName().toString();
                if (name.endsWith(".stage")) {
                    try {
                        reserved = writes.getOrDefault(Long.parseLong(name, 0, name.length() - 6, 10), 0L);
                    } catch (NumberFormatException foreign) {
                        // Unclaimed staging debris is charged for its existing allocation.
                    }
                    staged += Math.max(actual, reserved);
                }
                used += Math.max(actual, reserved);
                remaining += Math.max(0, reserved - actual);
                if (used > TraceProvision.LIMIT) break;
            }
        }
        return new Usage(used, remaining, staged);
    }

    /** A provisioning process runs under the journal's exclusive lock. Its unpublished allocations have no owner. */
    private void reconcileProvisioning() throws IOException {
        if (reconciled) return;
        TraceProvision.clearPending(directory);
        reconciled = true;
    }

    private static long rounded(long length, long block) throws IOException {
        if (length < 0 || length > TraceProvision.LIMIT) throw new IOException("unknown trace allocation size");
        return Math.ceilDiv(length, block) * block;
    }

    private Path record(long generation) { return directory.resolve(generation + ".rec"); }

    /** Leaves each nonzero page witness untouched, including on an interrupted write. */
    private static int withinPage(FileChannel ch, int count, long block) throws IOException {
        long available = block - 1 - ch.position() % block;
        if (available == 0) {
            ch.position(ch.position() + 1);
            available = block - 1;
        }
        return (int) Math.min(available, count);
    }

    synchronized InputStream raw(JournalRef ref) throws IOException {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || ref.segment() <= 0 || ref.position() != 0
                || ref.length() < RecordFormat.MIN_LENGTH || ref.length() > MAX_RECORD) {
            throw new IOException("invalid trace location");
        }
        Path path = record(ref.segment());
        boolean shared = sameVolume(directory, config.dir());
        long block = shared ? files.fileStore(directory).getBlockSize() : 0;
        FileChannel input = files.open(path, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
        try {
            if (shared) {
                long size = input.size();
                if (block < 512 || size < block || size % block != 0 || ref.length() > size - TraceProvision.TRAILER - size / block + 1) {
                    throw new IOException("invalid trace slot size");
                }
                byte[] bytes = new byte[16];
                JournalIo.read(input, size - TraceProvision.TRAILER, bytes, 16);
                ByteBuffer trailer = ByteBuffer.wrap(bytes);
                if (trailer.getLong() != ref.segment() || trailer.getLong() != ref.length()) throw new IOException("unavailable trace generation");
            } else if (input.size() != ref.length()) {
                throw new IOException("unavailable trace record");
            }
            readers.merge(ref.segment(), 1, Integer::sum);
            return new InputStream() {
                long left = ref.length();
                boolean closed;

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    java.util.Objects.checkFromIndexSize(off, len, b.length);
                    if (len == 0) return 0;
                    if (left == 0) return -1;
                    int count = (int) Math.min(left, len);
                    if (shared) count = withinPage(input, count, block);
                    int got = input.read(ByteBuffer.wrap(b, off, count));
                    if (got < 0) throw new EOFException("incomplete trace record");
                    left -= got;
                    return got;
                }

                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                }

                @Override public synchronized void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    try {
                        input.close();
                    } finally {
                        synchronized (TraceFiles.this) {
                            readers.compute(ref.segment(), (g, n) -> n == 1 ? null : n - 1);
                        }
                    }
                }
            };
        } catch (Throwable failure) {
            input.close();
            throw failure;
        }
    }

    synchronized List<Long> generations(long after, int limit) throws IOException {
        return generations(after, limit, true);
    }

    synchronized List<Long> generations(long after, int limit, boolean holdsJournalLock) throws IOException {
        if (after < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException("invalid trace generation page");
        if (!directoryExists()) return List.of();
        if (holdsJournalLock) reconcileProvisioning();
        var found = new TreeSet<Long>();
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (!(name.endsWith(".rec") || name.endsWith(".stage"))) continue;
                try {
                    long value = Long.parseLong(name, 0, name.lastIndexOf('.'), 10);
                    if (value > after) found.add(value);
                    if (found.size() > limit) found.pollLast();
                } catch (NumberFormatException unknown) {
                    // Foreign files count against quota but have no catalog generation to expire.
                }
            }
        }
        return List.copyOf(found);
    }

    synchronized void delete(long generation) throws IOException {
        delete(generation, true);
    }

    synchronized void delete(long generation, boolean reusePhysicalPages) throws IOException {
        if (generation <= 0) throw new IllegalArgumentException("invalid trace generation");
        if (readers.containsKey(generation) || writing.containsKey(generation)) throw new IOException("trace generation is busy");
        if (!directoryExists()) return;
        for (var path : List.of(record(generation), directory.resolve(generation + ".stage"))) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            if (reusePhysicalPages && sameVolume(directory, config.dir())) {
                Files.move(path, directory.resolve(generation + ".free"), StandardCopyOption.ATOMIC_MOVE);
            } else {
                Files.deleteIfExists(path);
            }
            JournalIo.forceDir(files, directory);
        }
    }

    private boolean directoryExists() throws IOException {
        if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return true;
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        throw new IOException("unrecognized trace storage directory");
    }
}
