package dev.rail8.runtime.journal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Generation maintenance on a specific holder, independent of delivery or its decryption keys. */
public interface TraceArchive {
    String node();
    UUID traceId();
    List<Long> traceGenerations(long after, int limit) throws IOException;
    void deleteTrace(long generation) throws IOException;

    static UUID namespace(UUID delivery) {
        return UUID.nameUUIDFromBytes(("rail8.trace/" + delivery).getBytes(StandardCharsets.UTF_8));
    }

    /** Opens the trace namespace of the registered holder without starting or locking its delivery journal. */
    static TraceArchive expiryOnly(JournalConfig config, UUID registered) throws IOException {
        Path identity = config.dir().resolve("NODE");
        byte[] expected = new SegmentFormat(registered, config.node()).identity();
        var files = new TraceFiles(config, JournalFiles.real());
        class Archive implements TraceArchive {
            void verify() throws IOException {
                if (!Files.isRegularFile(identity, LinkOption.NOFOLLOW_LINKS) || Files.size(identity) != expected.length
                        || !Arrays.equals(expected, Files.readAllBytes(identity))) throw new IOException("unexpected journal identity");
            }
            @Override public String node() { return config.node(); }
            @Override public UUID traceId() { return namespace(registered); }
            @Override public List<Long> traceGenerations(long after, int limit) throws IOException {
                verify();
                return files.generations(after, limit, false);
            }
            @Override public void deleteTrace(long generation) throws IOException {
                verify();
                files.delete(generation, false);
            }
        }
        var archive = new Archive();
        archive.verify();
        return archive;
    }
}
