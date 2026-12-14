package dev.rail8.xslt;

import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.StaticContext;
import dev.rail8.xslt.xpath.XPathParser;

import javax.xml.namespace.QName;
import java.util.List;
import java.util.Objects;

/** Compiles sources into programs. Thread-safe; one per node. */
public final class Engine {

    private final Host host;
    private final Limits limits;

    /** An engine for {@code host}, under {@code limits}. */
    public Engine(Host host, Limits limits) {
        this.host = Objects.requireNonNull(host, "host");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * The program of {@code source}. A static error in it, or a compile limit it reaches, is a {@link BuildError} that
     * says where. Listed documents are not read yet: a source that lists one is refused with an
     * {@link UnsupportedOperationException}.
     */
    public Program compile(Source source) {
        XPathSource xpath = switch (source) {
            case XPathSource s -> s;
        };
        if (!xpath.documents().names().isEmpty()) {
            throw new UnsupportedOperationException("listed documents are not read yet");
        }
        String text = xpath.text();
        long max = limits.lower(xpath.options().limits()).sourceBytes();
        if (utf8Length(text, max) > max) {
            throw new BuildError(new QName(XmlError.ENGINE_CODES, "LIMIT-SOURCE"), new Where(Where.EXPRESSION, 1, 1),
                    "the source is longer than " + max + " bytes", List.of());
        }
        StaticContext context = StaticContext.xpath(xpath.namespaces());
        try {
            return new Program(XPathParser.parse(text, context), context);
        } catch (XdmError e) {
            int[] at = XPathParser.lineAndColumn(text, Math.max(e.offset(), 0));
            dev.rail8.xslt.xdm.QName code = e.code();
            throw new BuildError(new QName(code.uri(), code.local()), new Where(Where.EXPRESSION, at[0], at[1]),
                    e.getMessage(), List.of());
        }
    }

    /** The host the engine was made for. */
    Host host() { return host; }

    /** The length of {@code text} in UTF-8, counted up to just past {@code max}. */
    private static long utf8Length(String text, long max) {
        if ((long) text.length() * 3 <= max) return text.length();
        long bytes = 0;
        for (int i = 0; i < text.length() && bytes <= max; i++) {
            char c = text.charAt(i);
            if (c < 0x80) bytes++;
            else if (c < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else bytes += 3;
        }
        return bytes;
    }
}
