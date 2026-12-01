package dev.rail8.steps.xslt;

import dev.rail8.api.Hash;
import dev.rail8.api.StepResources;
import io.vertx.core.buffer.Buffer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What one compilation read: its principal module by spelling and bytes, and each module it includes or imports and
 * each entity they name, as the module or entity that asked (by spelling), the reference as written, and the file it
 * resolved to (by spelling) with its bytes' hash. The compile cache serves the compiled stylesheet only to a build whose
 * principal module has the same spelling and bytes and in which every one of these reads resolves again to a file of the
 * same spelling and the same bytes.
 */
final class CompiledFiles {

    /** One read: from the module or entity {@code asking}, {@code reference} as written, resolved to {@code spelling} holding {@code hash}. */
    record Read(String asking, String reference, String spelling, Hash hash) { }

    private final List<Read> reads;

    private CompiledFiles(List<Read> reads) {
        this.reads = reads;
    }

    /**
     * Whether a build in {@code resources} whose principal module is the file {@code principal}, spelled
     * {@code spelling}, would read the same: every read resolves again, from the file the asking spelling names there,
     * through {@link StepResources#resolve}, to a file of the same spelling and the same bytes. When it does, every file
     * resolved is reported to {@code resources}' reads sink, as the compilation there would report it; when it does not,
     * none is.
     */
    boolean sameIn(String spelling, Path principal, StepResources resources) {
        StepResources unreported = new StepResources(resources.clock(), resources.timer(), resources.ids(), resources.blobs(),
                resources.hasher(), resources.maxBodyBytes(), resources.baseDir(), path -> { }, resources.dependencies());
        Map<String, Path> files = new HashMap<>();
        files.put(spelling, principal);
        List<Path> located = new ArrayList<>(reads.size());
        for (Read read : reads) {
            Path base = files.get(read.asking());
            if (base == null) return false;
            Path file;
            try {
                file = unreported.resolve(base.toUri().toString(), read.reference());
                if (!BuildScope.spelling(file, resources).equals(read.spelling())) return false;
                if (!resources.hasher().hashOf(Buffer.buffer(Files.readAllBytes(file))).equals(read.hash())) return false;
            } catch (IllegalArgumentException | IOException differs) {
                return false;
            }
            files.put(read.spelling(), file);
            located.add(file);
        }
        located.forEach(resources.reads());
        return true;
    }

    /** The key of the compile cache: the principal module's spelling and its bytes' hash. */
    record Key(String spelling, Hash hash) { }

    /** Records one compilation's reads, on the thread that compiles. */
    static final class Recorder {
        private final Key key;
        private final List<Read> reads = new ArrayList<>();

        Recorder(String spelling, Hash hash) {
            this.key = new Key(spelling, hash);
        }

        Key key() { return key; }

        void read(String asking, String reference, String spelling, Hash hash) {
            reads.add(new Read(asking, reference, spelling, hash));
        }

        CompiledFiles files() { return new CompiledFiles(List.copyOf(reads)); }
    }
}
