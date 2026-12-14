package dev.rail8.xslt;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** A fixed set of files by spelling, which only compiling reads. */
public interface Files {

    /** The spellings of the files. */
    Set<String> names();

    /** A fresh stream over the file spelled {@code spelling}, or empty when there is none. */
    Optional<InputStream> open(String spelling);

    /** No files. */
    static Files none() { return of(Map.of()); }

    /** The files of {@code contents}, by spelling; the bytes are copied. */
    static Files of(Map<String, byte[]> contents) {
        Map<String, byte[]> copy = new HashMap<>();
        contents.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        Set<String> names = Set.copyOf(copy.keySet());
        return new Files() {
            @Override public Set<String> names() { return names; }

            @Override
            public Optional<InputStream> open(String spelling) {
                byte[] bytes = copy.get(spelling);
                return bytes == null ? Optional.empty() : Optional.of(new ByteArrayInputStream(bytes));
            }
        };
    }
}
