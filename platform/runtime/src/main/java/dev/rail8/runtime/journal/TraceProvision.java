package dev.rail8.runtime.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Offline provisioning of physically allocated trace slots on a dedicated Linux tmpfs journal mount. */
public final class TraceProvision {
    static final long LIMIT = 1L << 30;
    static final byte WITNESS = 0x5a;
    static final int TRAILER = 24;
    static final int MAX_SLOTS = 65_536;

    private TraceProvision() {}

    /** Arguments are the journal directory, its original maximum, the number of slots and the page-aligned slot size. */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("TraceProvision DIR JOURNAL_MAX_BYTES SLOTS BYTES_PER_SLOT");
        Path root = Path.of(args[0]).toRealPath();
        if (root.getParent() == null || TraceFiles.sameVolume(root, root.getParent()) || !wholeMount(root) || !basePageAccounting()) {
            throw new IOException("the journal must own a complete dedicated tmpfs mount using base pages");
        }
        long allocated = provision(root, Long.parseLong(args[1]), Integer.parseInt(args[2]), Long.parseLong(args[3]));
        System.out.println("Provisioned " + allocated + " physical bytes for trace slots.");
    }

    private static boolean wholeMount(Path directory) throws IOException {
        String path = directory.toString().replace("\\", "\\134").replace(" ", "\\040").replace("\t", "\\011").replace("\n", "\\012");
        String device = TraceBacking.deviceNumber(directory);
        try (var mounts = Files.lines(Path.of("/proc/self/mountinfo"))) {
            return mounts.anyMatch(line -> {
                String[] fields = line.split(" ", 6);
                return fields.length == 6 && fields[2].equals(device) && fields[3].equals("/") && fields[4].equals(path)
                        && (!fields[5].contains("huge=") || fields[5].matches(".*[, ]huge=never(,.*|$)"));
            });
        }
    }

    private static boolean basePageAccounting() throws IOException {
        Path linux = Path.of("/sys/kernel/mm");
        Path thp = linux.resolve("transparent_hugepage");
        if (Files.notExists(thp)) return Files.isDirectory(linux);
        String global = Files.readString(thp.resolve("shmem_enabled"));
        if (!(global.contains("[never]") || global.contains("[deny]"))) return false;
        try (var sizes = Files.newDirectoryStream(thp, "hugepages-*")) {
            for (Path size : sizes) {
                Path setting = size.resolve("shmem_enabled");
                if (Files.exists(setting)) {
                    String policy = Files.readString(setting);
                    if (!(policy.contains("[never]") || policy.contains("[inherit]"))) return false;
                }
            }
        }
        return true;
    }

    static long provision(Path dir, long maximum, int count, long slot) throws IOException {
        var files = JournalFiles.real();
        var store = files.fileStore(dir);
        if (!"tmpfs".equals(store.type())) throw new IOException("shared trace slots require a dedicated Linux tmpfs");
        long block = store.getBlockSize();
        if (maximum < 1 || count <= 0 || count > MAX_SLOTS || block < 512 || block > 65_536
                || slot < block || slot % block != 0 || slot > LIMIT / count) throw new IOException("invalid trace slot configuration");
        long total = slot * count;
        try (FileChannel lock = FileChannel.open(dir.resolve("LOCK"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var held = lock.tryLock()) {
            if (held == null) throw new IOException("stop the journal before provisioning its trace storage");
            Path trace = dir.resolve("trace");
            if (Files.notExists(trace, LinkOption.NOFOLLOW_LINKS)) JournalIo.createDirectoriesDurably(files, trace);
            if (!Files.isDirectory(trace, LinkOption.NOFOLLOW_LINKS) || !TraceFiles.sameVolume(dir, trace)) {
                throw new IOException("provision the slots on the journal's own tmpfs");
            }
            clearPending(trace);
            try (var entries = Files.list(trace)) {
                if (entries.limit(MAX_SLOTS + 1L).count() > MAX_SLOTS - count) throw new IOException("too many trace slots");
            }
            if (total > LIMIT - TraceFiles.diskUsage(trace, block)) throw new IOException("trace disk limit");
            requireRoom(dir, maximum, total);
            List<Path> created = new ArrayList<>();
            try {
                byte[] page = new byte[Math.toIntExact(block)];
                page[page.length - 1] = WITNESS;
                for (int i = 0; i < count; i++) {
                    Path pending = Files.createTempFile(trace, "provision-", ".pending");
                    created.add(pending);
                    try (var channel = files.open(pending, Set.of(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                        for (long offset = 0; offset < slot; offset += block) JournalIo.writeFully(channel, ByteBuffer.wrap(page));
                        channel.force(true);
                    }
                }
                requireRoom(dir, maximum, 0);
                for (int i = 0; i < created.size(); i++) {
                    Path pending = created.get(i);
                    Path ready = trace.resolve(pending.getFileName() + ".free");
                    Files.move(pending, ready, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    created.set(i, ready);
                }
                JournalIo.forceDir(files, trace);
                return total;
            } catch (IOException failure) {
                for (Path path : created) JournalIo.unlinkAfter(path, failure);
                throw failure;
            }
        } catch (OverlappingFileLockException busy) {
            throw new IOException("stop the journal before provisioning its trace storage", busy);
        }
    }

    /** Called under the journal lock; an unpublished provisioning file cannot belong to a live writer. */
    static void clearPending(Path directory) throws IOException {
        boolean removed = false;
        try (var pending = Files.newDirectoryStream(directory, "provision-*.pending")) {
            for (Path path : pending) {
                Files.delete(path);
                removed = true;
            }
        }
        if (removed) JournalIo.forceDir(JournalFiles.real(), directory);
    }

    private static void requireRoom(Path dir, long maximum, long requested) throws IOException {
        long surplus = room(dir) - maximum;
        if (surplus < maximum || surplus - maximum < requested) {
            throw new IOException("insufficient physical space for trace slots and the original delivery and spill reserves");
        }
    }

    /** The previous reader's startup credit excludes spills, outstanding writes and optional storage. */
    static long room(Path dir) throws IOException {
        long held = Replicas.found(dir.resolve("replicas"));
        Path segments = dir.resolve("segments");
        if (Files.isDirectory(segments)) {
            for (long n : Recovery.numbers(segments)) held = Math.addExact(held, Files.size(segments.resolve(n + ".seg")));
        }
        long free = Files.getFileStore(dir).getUsableSpace();
        return held > Long.MAX_VALUE - free ? Long.MAX_VALUE : held + free;
    }
}
