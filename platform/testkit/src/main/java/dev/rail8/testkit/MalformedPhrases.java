package dev.rail8.testkit;

import dev.rail8.api.text.Phrase;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.text.MessageFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Fails a case of a contract suite in which a malformed phrase was built: one whose template, code or arguments are not
 * well formed, which a screen could only show as its bare English. It listens to the warning {@link Phrase} logs for such a
 * phrase, from before the case until after it, so an author meets the error in the suite rather than on a screen.
 *
 * <p>What it does not see: a code Phrase warned before the case (it warns once per code in a JVM, and stops after 1024
 * codes); a warning that does not reach {@code java.util.logging}, under another {@code System.LoggerFinder} or a level above
 * WARNING for Phrase's logger; and a warning logged after the case ended. Cases run at once in one JVM each see the others'
 * warnings.
 */
final class MalformedPhrases implements BeforeEachCallback, AfterEachCallback {

    /** Phrase's logger, held so the handler stays on the same logger for the whole case. */
    private static final Logger PHRASES = Logger.getLogger(Phrase.class.getName());
    private static final ExtensionContext.Namespace HERE = ExtensionContext.Namespace.create(MalformedPhrases.class);

    @Override
    public void beforeEach(ExtensionContext context) {
        Warnings warnings = new Warnings();
        PHRASES.addHandler(warnings);
        context.getStore(HERE).put(Warnings.class, warnings);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        Warnings warnings = context.getStore(HERE).remove(Warnings.class, Warnings.class);
        if (warnings == null) return;
        PHRASES.removeHandler(warnings);
        assertEquals(List.of(), warnings.seen, "every phrase the component built is well formed");
    }

    /** The warnings of Phrase's logger while a case runs, each as its text. */
    private static final class Warnings extends Handler {
        final List<String> seen = new CopyOnWriteArrayList<>();

        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() < Level.WARNING.intValue()) return;
            Object[] parameters = record.getParameters();
            seen.add(parameters == null ? record.getMessage() : MessageFormat.format(record.getMessage(), parameters));
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
