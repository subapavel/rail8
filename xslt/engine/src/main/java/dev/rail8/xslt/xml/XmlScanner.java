package dev.rail8.xslt.xml;

import dev.rail8.xslt.tree.Budget;
import dev.rail8.xslt.tree.ByteKeys;
import dev.rail8.xslt.tree.DocNames;
import dev.rail8.xslt.tree.Hashing;
import dev.rail8.xslt.tree.Names;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A pull cursor over XML: each {@link #next()} reads one token and leaves it in the public fields until the next call. It
 * reads UTF-8 from a window that a {@link Feed} fills, normalizes values in place in the bytes it reads, expands internal
 * entities by copying their replacement text onto entity frames, applies the internal subset's defaults and resolves names
 * through the document's own name table. It checks well-formedness and namespace well-formedness to the end of the input.
 *
 * <p>Every reader uses this one class: the tree builder, the streaming evaluator, the validator. A reader keeps nothing of
 * the scanner's: what it needs after the next call, it copies and charges itself.
 */
public final class XmlScanner implements AutoCloseable {

    /** Token kinds. {@code EOF} repeats. */
    public static final int EOF = 0, START = 1, END = 2, TEXT = 3, COMMENT = 4, PI = 5;
    /** Flags: only XML white space, all ASCII, more of the same text node follows, {@code xml:space="preserve"} in effect. */
    public static final int F_WS = 1, F_ASCII = 2, F_MORE = 4, F_PRESERVE = 8;
    /** Attribute flags. */
    public static final int A_ASCII = 1, A_ID = 2, A_IDREFS = 4, A_DEFAULTED = 8;

    // ------------------------------------------------------------------ the token

    /** START, END: the name word and the full prefix slot; PI: the target's name word. */
    public int name;
    public int prefix;
    /** TEXT, COMMENT, PI: the normalized UTF-8 value. */
    public byte[] value;
    public int valueStart;
    public int valueLength;
    public int flags;
    /** START: the attributes, written first, then defaulted; namespace declarations are apart. */
    public int attrCount;
    public int[] attrName = new int[16];
    public int[] attrPrefix = new int[16];
    public int[] attrStart = new int[16];
    public int[] attrLength = new int[16];
    public byte[] attrFlags = new byte[16];
    /** START: this element's namespace declarations, written first: the prefix slot and the namespace code. */
    public int nsCount;
    public int[] nsPrefix = new int[8];
    public int[] nsUri = new int[8];

    // ------------------------------------------------------------------ the parse

    private XmlRuntime rt;
    private InputLimits limits;
    private Meter meter;
    private Checkpoint checkpoint;
    private Shape shape;
    private ByteSource source;
    private byte[] textSrc;
    private int textOff;
    private Feed feed;
    private long tokenMax;
    private boolean chargeWindow;
    private boolean closed;
    /** Bytes charged through this scanner during the parse; growth of a pooled set's arrays is charged here. */
    long charged;
    private XmlRuntime.Bounds bounds;

    /** Charges the meter for this scanner's tables. */
    final Budget budget = new Budget() {
        @Override
        public void charge(long bytes) {
            meter.charge(bytes);
            charged += bytes;
        }

        @Override
        public RuntimeException full() {
            return fail(ParseError.Reason.NAMES, Rule.NONE, tokStart);
        }
    };

    // ------------------------------------------------------------------ input

    private byte[] win;
    private int wlim;
    private long base;
    private boolean feedEnd;
    /** The array being read (the window or the entity buffer), the read position and the end of what may be read. */
    private byte[] b;
    private int pos;
    private int lim;
    /** The start of the token being read, kept by a refill; the write position of a value normalized in place. */
    private int tokStart;
    private int wr;
    private int m1;
    private int m2;
    private int vStart;

    private int fd;
    private int[] fEnt = new int[4];
    private int[] fStart = new int[4];
    private int[] fRetPos = new int[4];
    private int[] fRetLim = new int[4];
    private int[] fDepth = new int[4];
    private byte[][] fRetArr = new byte[4][];
    private byte[] ebuf = new byte[0];
    private int etop;
    private long entityUsed;
    private long outer;
    private int[] xEnt = new int[4];
    private int[] xPos = new int[4];
    private int[] xEnd = new int[4];

    private byte[] side = new byte[256];
    private int sideLen;
    private byte[] hold = new byte[0];
    private int holdLen;
    private byte[] src;
    private int srcLen;

    // ------------------------------------------------------------------ state

    private static final int S_START = 0, S_PROLOG = 1, S_CONTENT = 2, S_EPILOG = 3, S_DONE = 4;
    private int state;
    private int depth;
    private boolean pendingEnd;
    private boolean inText;
    private boolean inCdata;
    private boolean held;
    private boolean xml11;
    private boolean sawDoctype;
    private long defaults;

    private int[] stEntry = new int[32];
    private int[] stWord = new int[32];
    private int[] stMark = new int[32];

    // ------------------------------------------------------------------ names

    private DocNames doc;
    private ByteKeys qn;
    private int[] qColon = new int[16];
    private int[] qNs = new int[16];
    private int[] qSpecial = new int[16];
    private int[] qPrefix = new int[16];
    private int[] qLocal = new int[16];
    private int[] qWord = new int[16];
    private int[] qUri = new int[16];
    private int[] qAttrWord = new int[16];
    private int[] qAttrUri = new int[16];
    private int[] qStamp = new int[16];
    private int[] qElem = new int[16];
    private int[] qAtt = new int[16];
    /** Per entry, the entry of the name that came next the last time: tried first, before the name is hashed. */
    private int[] qNext = new int[16];
    /**
     * Per entry {@code e}, at {@code 2e} and {@code 2e + 1}: its start tag without attributes ({@code <name>}) and its end
     * tag ({@code </name>}) as the little-endian values of their first and next eight bytes, each with the mask of its
     * length (0 for the second when the tag has at most eight bytes): a tag of at most sixteen bytes is then recognized in
     * one or two reads. A longer tag gets the pattern 0 under the mask 0xFF, which only a first byte of 0 would match:
     * a tag starts with {@code <}, so nothing is ever read for it.
     */
    private long[] qStartTag = new long[32];
    private long[] qStartMask = new long[32];
    private long[] qEndTag = new long[32];
    private long[] qEndMask = new long[32];
    /** The entry of the last name looked up, or −1. */
    private int lastName;
    private int stamp;
    private int xmlSlot;
    private int[] bound = new int[16];
    private int[] undoSlot = new int[16];
    private int[] undoOld = new int[16];
    private int undoN;

    private int[] attrEntry = new int[16];
    private byte[] attrArr = new byte[16];
    private int[] attrPos = new int[16];
    private byte[] tagArr;
    private int nsTmp;
    private int[] nsEntry = new int[8];
    private int[] nsVStart = new int[8];
    private int[] nsVLen = new int[8];
    private byte[] nsVArr = new byte[8];
    private int[] dup = new int[16];

    private Dtd dtd;
    private boolean vSide;
    private boolean vAscii;

    XmlScanner() { }

    // ================================================================== set-up

    /**
     * Starts a parse over {@code src} (or over {@code text}), resetting what the last parse left. Charges nothing for the
     * arrays the scanner already holds.
     */
    void start(XmlRuntime runtime, Shape sh, InputLimits lims, Meter m, Checkpoint cp, ByteSource s, InputStream in,
               byte[] text, int off, int len, boolean tree, boolean windowCharged, Names.Snapshot at) {
        rt = runtime;
        bounds = runtime.bounds;
        shape = sh;
        limits = lims;
        meter = m;
        checkpoint = cp;
        source = s;
        textSrc = text;
        textOff = off;
        chargeWindow = windowCharged;
        tokenMax = Math.min(tree ? lims.treeBytes() : lims.tokenBytes(), InputLimits.MAX_TOKEN);
        tokenMax = Math.max(tokenMax, 16);
        closed = false;
        charged = 0;
        if (win == null) win = new byte[(int) Math.min(Math.min(rt.bounds.window(), tokenMax), firstWindow)];
        wlim = 0;
        base = 0;
        feedEnd = false;
        b = win;
        pos = 0;
        lim = 0;
        tokStart = 0;
        wr = 0;
        fd = 0;
        etop = 0;
        entityUsed = 0;
        sideLen = 0;
        holdLen = 0;
        state = S_START;
        depth = 0;
        pendingEnd = false;
        inText = false;
        inCdata = false;
        held = false;
        xml11 = false;
        sawDoctype = false;
        defaults = 0;
        attrCount = 0;
        nsCount = 0;
        undoN = 0;
        stamp = 0;
        if (keptDtd != null) keptDtd.reset();
        dtd = null;
        dtdMode = false;
        inDecl = true;
        feed = null;
        stream = in;
        if (qn == null) {
            qn = new ByteKeys(rt.k0, rt.k1, 16, 256, bounds.docNames(), budget);
            doc = new DocNames(rt.names(), at, rt.k0, rt.k1, 16, bounds.docNames(), bounds.prefixes(), budget);
        } else {
            qn.reset();
            doc.reset(at);
        }
        Arrays.fill(bound, -1);
        lastName = -1;
        xmlSlot = doc.prefix(new byte[] {'x', 'm', 'l'}, 0, 3);
        room(xmlSlot);
        bound[xmlSlot] = Names.XML;
        src = sh == Shape.MODULE ? new byte[0] : null;
        srcLen = 0;
        if (text != null) {
            feed = new Feed.Text(this, text, off, len, lims.maxBytes(), lims.treeBytes(), tree);
        } else {
            try {
                feed = Feed.open(this, in, lims.maxBytes(), lims.treeBytes(), tree, (int) tokenMax);
            } catch (IOException e) {
                throw Feed.sneaky(e);
            }
        }
    }

    /** The bytes a new scanner's tables hold before its window, charged before it is made: a bound tests check. */
    static final long BASE_BYTES = 32 << 10;
    /** The most bytes this scanner's window starts with, when it has none yet: a temporary set's is its body's size. */
    int firstWindow = Integer.MAX_VALUE;

    private Dtd keptDtd;
    /** The stream being read, closed at the end of the parse. */
    private InputStream stream;
    /** On the tree path: the writer of the set this scanner belongs to, the set, and the parse's guard. */
    TreeWriter writer;
    ScratchPool.Set set;
    Xml.Guard guard;

    /** Closes the stream being read; a failure to close is not the parse's. */
    void closeStream() {
        InputStream in = stream;
        stream = null;
        if (in != null) {
            try {
                in.close();
            } catch (IOException | RuntimeException e) {
                // the parse has its result; closing is the stream's own affair
            }
        }
    }

    String systemId() { return source == null ? null : source.systemId(); }

    /** The base URI the tree is given when it differs from its system identifier, or null. */
    String baseUri;

    /** Forgets the parse: tables cleared in proportion to their use, references to the input dropped. */
    void release() {
        if (qn != null) {
            qn.reset();
            doc.reset(doc.snapshot());
        }
        if (keptDtd != null) keptDtd.reset();
        dtd = null;
        feed = null;
        source = null;
        baseUri = null;
        textSrc = null;
        meter = null;
        checkpoint = null;
        writer = null;
        set = null;
        guard = null;
        src = null;
        b = win;
        value = null;
    }

    /** The bytes the scanner's own arrays hold, as allocated. */
    long bytes() {
        long n = (win == null ? 0 : win.length) + ebuf.length + side.length + hold.length
                + 4L * (fEnt.length * 5 + xEnt.length * 3 + stEntry.length * 3 + qColon.length * 29 + bound.length
                + undoSlot.length * 2 + attrEntry.length * 6 + nsEntry.length * 5 + dup.length) + attrArr.length + nsVArr.length
                + attrFlags.length;
        if (qn != null) n += qn.bytes() + doc.bytes();
        if (keptDtd != null) n += keptDtd.bytes();
        return n;
    }

    DocNames docNames() { return doc; }

    // ================================================================== reading the window

    /** Charges {@code n} bytes to the parse's meter, released when the scanner ends. */
    void charge(long n) {
        if (n <= 0) return;
        meter.charge(n);
        charged += n;
    }

    /** The most bytes one refill reads, so the checkpoint runs at least once per 64 KiB. */
    private static final int REFILL = 64 << 10;

    /** Refills the window, keeping its bytes from {@link #tokStart}: shifts them to the front, or grows a full window. */
    private void fillWindow() {
        checkpoint.check();
        int keep = tokStart;
        if (keep > 0) {
            shift(keep);
        } else if (wlim == win.length) {
            growWindow();
        }
        int n;
        try {
            do {
                n = feed.fill(win, wlim, Math.min(REFILL, win.length - wlim));
            } while (n == 0);
        } catch (IOException e) {
            throw Feed.sneaky(e);
        }
        if (n < 0) {
            feedEnd = true;
        } else {
            if (src != null) keepSource(n);
            wlim += n;
        }
        b = win;
        lim = wlim;
    }

    private void keepSource(int n) {
        if (srcLen + (long) n > src.length) {
            long want = Math.max(srcLen + (long) n, src.length * 2L);
            if (want > InputLimits.MAX_TOKEN) throw fail(ParseError.Reason.TREE, Rule.NONE, tokStart);
            charge(want - src.length);
            src = Arrays.copyOf(src, (int) want);
        }
        System.arraycopy(win, wlim, src, srcLen, n);
        srcLen += n;
    }

    private void shift(int k) {
        System.arraycopy(win, k, win, 0, wlim - k);
        wlim -= k;
        base += k;
        pos -= k;
        lim = wlim;
        tokStart -= k;
        wr -= k;
        m1 -= k;
        m2 -= k;
        if (!vSide) vStart -= k;
        for (int i = 0; i < attrCount; i++) if (attrArr[i] == 0) attrStart[i] -= k;
        for (int i = 0; i < nsTmp; i++) if (nsVArr[i] == 0) nsVStart[i] -= k;
    }

    private void growWindow() {
        if (win.length >= tokenMax) throw fail(ParseError.Reason.TOKEN, Rule.NONE, tokStart);
        long want = Math.min(win.length * 2L, tokenMax);
        if (chargeWindow) charge(want - win.length);
        win = Arrays.copyOf(win, (int) want);
        b = win;
    }

    /** At least {@code n} bytes at {@link #pos}, refilling as needed; false when the current input ends first. */
    private boolean need(int n) {
        while (lim - pos < n) {
            if (fd > 0 || feedEnd) return false;
            fillWindow();
        }
        return true;
    }

    /** The byte at {@link #pos}, or −1 at the end of the current input. */
    private int peek() {
        if (pos >= lim && !need(1)) return -1;
        return b[pos] & 0xFF;
    }

    // ================================================================== errors

    ParseError fail(ParseError.Reason r, Rule rule, int at) {
        long off = fd > 0 ? outer : base + Math.max(0, at);
        String detail = null;
        if (b != null && at >= 0 && at < lim) {
            int n = Math.min(64, lim - at);
            detail = new String(b, at, n, StandardCharsets.UTF_8);
        }
        return new ParseError(r, rule, off, -1, -1, detail);
    }

    private ParseError wf(Rule rule, int at) { return fail(ParseError.Reason.NOT_WELL_FORMED, rule, at); }

    private ParseError wf(Rule rule) { return wf(rule, pos); }

    ParseError limit(ParseError.Reason r, long utf8Offset) {
        return new ParseError(r, Rule.NONE, utf8Offset, -1, -1, null);
    }

    ParseError encoding(long utf8Offset, String detail) {
        return new ParseError(ParseError.Reason.ENCODING, Rule.NONE, utf8Offset, -1, -1, detail);
    }

    XmlRuntime runtime() { return rt; }

    /** The error with its line and column, counted now; −1 for both when they cannot be counted. */
    ParseError located(ParseError e) {
        if (e.line() != -1 || e.placed) return e;
        long off = e.offset();
        int[] lc = null;
        try {
            if (src != null) {
                lc = count(src, 0, (int) Math.min(srcLen, off), null);
            } else if (textSrc != null && feed != null && feed.decision != null) {
                int from = textOff + feed.decision.skip();
                lc = count(textSrc, from, (int) Math.min(textSrc.length - (long) from, off), null);
            } else if (source != null && feed != null && feed.decision != null) {
                lc = recount(off);
            }
        } catch (RuntimeException | IOException x) {
            lc = null;
        }
        return lc == null ? e.at(-1, -1) : e.at(lc[0], lc[1]);
    }

    private int[] recount(long off) throws IOException {
        try (InputStream in = source.open().get()) {
            Feed f = Feed.reopen(this, in, feed.decision);
            byte[] buf = new byte[8192];
            int[] lc = {1, 1, 0};
            long done = 0;
            while (done < off) {
                checkpoint.check();
                int n = f.fill(buf, 0, (int) Math.min(buf.length, off - done));
                if (n < 0) break;
                count(buf, 0, n, lc);
                done += n;
            }
            return lc;
        }
    }

    /** Counts lines and columns over {@code n} bytes; {@code lc} carries line, column and a pending CR across calls. */
    private static int[] count(byte[] a, int from, int n, int[] lc) {
        if (lc == null) lc = new int[] {1, 1, 0};
        for (int i = from; i < from + n; i++) {
            int c = a[i] & 0xFF;
            if (c == '\n') {
                if (lc[2] == 0) lc[0]++;
                lc[1] = 1;
                lc[2] = 0;
            } else if (c == '\r') {
                lc[0]++;
                lc[1] = 1;
                lc[2] = 1;
            } else {
                lc[2] = 0;
                if ((c & 0xC0) != 0x80) lc[1]++;
            }
        }
        return lc;
    }

    // ================================================================== tokens

    /** Reads the next token and returns its kind; {@link #EOF} repeats. */
    public int next() {
        try {
            return next0();
        } catch (ParseError e) {
            throw located(e);
        }
    }

    /**
     * The tree path's loop: reads the input to its end and writes every token into this scanner's writer, each one only
     * after the token code has returned it, so after every check and limit applied to it. {@link TreeBuilder#build} is its
     * only caller in production. An error, the scanner's or the writer's, leaves it with its line and column; after it
     * returns, {@link #next} returns {@link #EOF}.
     */
    void drain() {
        TreeWriter w = writer;
        try {
            for (;;) {
                int k = next0();
                if (k == TEXT) {
                    w.text(value, valueStart, valueLength, flags, (flags & F_MORE) != 0);
                } else if (k == START) {
                    w.startFrom(this);
                } else if (k == END) {
                    w.endElement();
                } else if (k == COMMENT) {
                    w.comment(value, valueStart, valueLength, flags);
                } else if (k == PI) {
                    w.pi(name, value, valueStart, valueLength);
                } else {
                    return;
                }
            }
        } catch (ParseError e) {
            throw located(e);
        }
    }

    private int next0() {
        if (pendingEnd) {
            pendingEnd = false;
            return endOf();
        }
        if (inText) {
            int k = text(true);
            if (k >= 0) return k;
        }
        for (;;) {
            tokStart = pos;
            if (pos >= lim) {
                if (fd > 0) {
                    popFrame();
                    continue;
                }
                if (!feedEnd) {
                    fillWindow();
                    continue;
                }
                return atEnd();
            }
            switch (state) {
                case S_CONTENT -> {
                    if (b[pos] == '<') {
                        int k = markup();
                        if (k >= 0) return k;
                    } else {
                        int k = shortText();
                        if (k < 0) k = text(false);
                        if (k >= 0) return k;
                    }
                }
                case S_START -> {
                    declaration();
                    state = shape == Shape.FRAGMENT ? S_CONTENT : S_PROLOG;
                }
                case S_PROLOG, S_EPILOG -> {
                    int k = prolog();
                    if (k >= 0) return k;
                }
                default -> {
                    return EOF;
                }
            }
        }
    }

    private int atEnd() {
        if (state == S_DONE) return EOF;
        if (state == S_START) {
            if (shape != Shape.FRAGMENT) throw wf(Rule.DOCUMENT);
            state = S_DONE;
            return EOF;
        }
        if (depth > 0) throw wf(Rule.ELEMENT, lim);
        if (state == S_PROLOG) throw wf(Rule.DOCUMENT, lim);
        state = S_DONE;
        return EOF;
    }

    /** The prolog or the epilog: white space, comments, PIs, the DOCTYPE and the root's start tag. */
    private int prolog() {
        skipS();
        if (pos >= lim) return -1;
        tokStart = pos;
        if (b[pos] != '<') throw wf(Rule.DOCUMENT);
        if (!need(2)) throw wf(Rule.DOCUMENT);
        int c = b[pos + 1] & 0xFF;
        if (c == '?') return pi();
        if (c == '!') {
            if (need(4) && b[pos + 2] == '-' && b[pos + 3] == '-') return comment();
            if (state == S_PROLOG && !sawDoctype && shape != Shape.FRAGMENT && need(9) && matches("<!DOCTYPE")) {
                doctype();
                return -1;
            }
            throw wf(sawDoctype || state == S_EPILOG ? Rule.DOCUMENT : Rule.DOCTYPE);
        }
        if (state == S_EPILOG) throw wf(Rule.DOCUMENT);
        return startTag();
    }

    /** Whether the bytes at {@link #pos} are {@code s}; the caller made them available. */
    private boolean matches(String s) {
        if (lim - pos < s.length()) return false;
        for (int i = 0; i < s.length(); i++) if (b[pos + i] != s.charAt(i)) return false;
        return true;
    }

    /** Skips XML white space between tokens; in XML 1.1 NEL and LS too, outside entities. */
    private void skipS() {
        for (;;) {
            tokStart = pos;
            if (pos >= lim && !need(1)) return;
            int c = b[pos] & 0xFF;
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else if (xml11 && fd == 0 && (c == 0xC2 || c == 0xE2)) {
                if (c == 0xC2 && need(2) && (b[pos + 1] & 0xFF) == 0x85) pos += 2;
                else if (c == 0xE2 && need(3) && (b[pos + 1] & 0xFF) == 0x80 && (b[pos + 2] & 0xFF) == 0xA8) pos += 3;
                else return;
            } else {
                return;
            }
        }
    }

    /** Skips white space inside a token; whether there was any. A {@code %} there is a parameter-entity reference. */
    private boolean s() {
        boolean any = false;
        for (;;) {
            if (pos >= lim && !need(1)) return any;
            int c = b[pos] & 0xFF;
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
                any = true;
            } else if (xml11 && fd == 0 && c == 0xC2 && need(2) && (b[pos + 1] & 0xFF) == 0x85 && inDecl) {
                pos += 2;
                any = true;
            } else if (xml11 && fd == 0 && c == 0xE2 && need(3) && (b[pos + 1] & 0xFF) == 0x80 && (b[pos + 2] & 0xFF) == 0xA8
                    && inDecl) {
                pos += 3;
                any = true;
            } else {
                return any;
            }
        }
    }

    private boolean inDecl = true;

    private void requireS(Rule rule) {
        if (!s()) {
            if (peek() == '%') throw wf(Rule.PE_IN_INTERNAL_SUBSET);
            throw wf(rule == null ? Rule.S : rule);
        }
    }

    private void expect(int c, Rule rule) {
        int x = peek();
        if (x != c) {
            if (x == '%' && dtdMode) throw wf(Rule.PE_IN_INTERNAL_SUBSET);
            throw wf(rule);
        }
        pos++;
    }

    private boolean dtdMode;

    // ================================================================== markup in content

    private int markup() {
        int p = pos;
        if (lim - p >= 8) {
            // a whole tag of at most sixteen bytes in one or two reads: the open element's end tag, or the start tag of
            // the name that came next last time, without attributes; read only when that tag fits
            if (b[p + 1] == '/') {
                int d = depth;
                if (d > 0 && fd == 0) {
                    int e = stEntry[d - 1];
                    int at = e << 1;
                    long mh;
                    if ((((long) LONG.get(b, p) ^ qEndTag[at]) & qEndMask[at]) == 0 && ((mh = qEndMask[at + 1]) == 0
                            || lim - p >= 16 && (((long) LONG.get(b, p + 8) ^ qEndTag[at + 1]) & mh) == 0)) {
                        pos = p + qn.len(e) + 3;
                        return endOf();
                    }
                }
            } else {
                int last = lastName;
                int e = last < 0 ? -1 : qNext[last];
                int at = e << 1;
                long mh;
                if (e >= 0 && (((long) LONG.get(b, p) ^ qStartTag[at]) & qStartMask[at]) == 0
                        && ((mh = qStartMask[at + 1]) == 0
                        || lim - p >= 16 && (((long) LONG.get(b, p + 8) ^ qStartTag[at + 1]) & mh) == 0)) {
                    // a guess is an entry that name() read and checked as a QName
                    m1 = p + 1;
                    pos = p + qn.len(e) + 2;
                    lastName = e;
                    if (qAtt[e] < 0) return plainStart(e);
                    newTag();
                    return started(e, false);
                }
            }
        }
        if (!need(2)) throw wf(Rule.CONTENT);
        int c = b[pos + 1] & 0xFF;
        if (c == '/') return endTag();
        if (c == '?') return pi();
        if (c == '!') {
            if (need(4) && b[pos + 2] == '-' && b[pos + 3] == '-') return comment();
            if (need(9) && matches("<![CDATA[")) return text(false);
            throw wf(Rule.CONTENT);
        }
        return startTag();
    }

    // ================================================================== start tags

    private int startTag() {
        newTag();
        pos++;
        int e = name(Rule.START_TAG, true);
        boolean empty = false;
        for (;;) {
            int c = peek();
            if (c == '>') {
                pos++;
                break;
            }
            if (c == '/') {
                if (!need(2) || b[pos + 1] != '>') throw wf(Rule.START_TAG);
                pos += 2;
                empty = true;
                break;
            }
            if (!s()) throw wf(c < 0 ? Rule.ELEMENT : Rule.START_TAG);
            c = peek();
            if (c == '>' || c == '/') continue;
            attribute();
        }
        tagArr = b;
        return started(e, empty);
    }

    /** Starts a start tag at {@link #pos}: no attributes or declarations yet, a new stamp for its attributes' names. */
    private void newTag() {
        tokStart = pos;
        tagArr = b;
        if (++stamp == 0) {
            Arrays.fill(qStamp, 0, qn.count(), 0);
            stamp = 1;
        }
        attrCount = 0;
        nsTmp = 0;
        sideLen = 0;
    }

    /** One attribute of a start tag: its name, its value normalized, recorded as an attribute or a declaration. */
    private void attribute() {
        // relative to the tag's start, which a refill moves with the window
        int atRel = pos - tokStart;
        int ae = name(Rule.ATTRIBUTE, true);
        s();
        expect('=', Rule.ATTRIBUTE);
        s();
        int q = peek();
        if (q != '"' && q != '\'') throw wf(Rule.ATT_VALUE);
        attrValue(q, false);
        if (qStamp[ae] == stamp) throw wf(Rule.UNIQUE_ATT_SPEC, tokStart + atRel);
        qStamp[ae] = stamp;
        if (attrCount + nsTmp + 1 > limits.attributes()) throw fail(ParseError.Reason.ATTRIBUTES, Rule.NONE, tokStart + atRel);
        int len = vSide ? sideLen - vStart : wr - vStart;
        if (qNs[ae] != 0) {
            growNs(nsTmp);
            nsEntry[nsTmp] = ae;
            nsVArr[nsTmp] = (byte) (vSide ? 1 : 0);
            nsVStart[nsTmp] = vStart;
            nsVLen[nsTmp] = len;
            nsTmp++;
        } else {
            growAttrs(attrCount);
            int i = attrCount++;
            attrEntry[i] = ae;
            attrArr[i] = (byte) (vSide ? 1 : 0);
            attrStart[i] = vStart;
            attrLength[i] = len;
            attrFlags[i] = (byte) (vAscii ? A_ASCII : 0);
            attrPos[i] = (int) Math.min(Integer.MAX_VALUE, fd > 0 ? outer : base + tokStart + atRel);
        }
    }

    private void growAttrs(int i) {
        if (i < attrEntry.length) return;
        int cap = (int) Math.min((long) limits.attributes() + 1, attrEntry.length * 2L);
        charge(22L * (cap - attrEntry.length));
        attrEntry = Arrays.copyOf(attrEntry, cap);
        attrArr = Arrays.copyOf(attrArr, cap);
        attrPos = Arrays.copyOf(attrPos, cap);
        attrName = Arrays.copyOf(attrName, cap);
        attrPrefix = Arrays.copyOf(attrPrefix, cap);
        attrStart = Arrays.copyOf(attrStart, cap);
        attrLength = Arrays.copyOf(attrLength, cap);
        attrFlags = Arrays.copyOf(attrFlags, cap);
    }

    private void growNs(int i) {
        if (i < nsEntry.length) return;
        int cap = (int) Math.min((long) limits.attributes() + 1, nsEntry.length * 2L);
        charge(21L * (cap - nsEntry.length));
        nsEntry = Arrays.copyOf(nsEntry, cap);
        nsVStart = Arrays.copyOf(nsVStart, cap);
        nsVLen = Arrays.copyOf(nsVLen, cap);
        nsVArr = Arrays.copyOf(nsVArr, cap);
        nsPrefix = Arrays.copyOf(nsPrefix, cap);
        nsUri = Arrays.copyOf(nsUri, cap);
    }

    private byte[] arr(int which) {
        return which == 0 ? tagArr : which == 1 ? side : dtd.store;
    }

    /** The array {@code attrStart[i]} indexes. */
    public byte[] attrArray(int i) { return arr(attrArr[i]); }

    /** After the whole start tag: defaults, types, namespaces, names, duplicates, the element pushed. */
    private int started(int e, boolean empty) {
        boolean preserve = depth > 0 && stMark[depth - 1] < 0;
        int written = attrCount;
        int al = qAtt[e];
        if (al >= 0) {
            for (int i = 0; i < written; i++) {
                int d = dtd.declared(e, attrEntry[i]);
                if (d >= 0) typed(i, dtd.dType[d]);
            }
            for (int i = 0; i < nsTmp; i++) {
                int d = dtd.declared(e, nsEntry[i]);
                if (d >= 0 && dtd.dType[d] != Dtd.T_CDATA) {
                    nsVLen[i] = collapse(arr(nsVArr[i]), nsVStart[i], nsVLen[i]);
                }
            }
            long at = fd > 0 ? outer : base + pos;
            for (int d = dtd.alFirst[al]; d >= 0; d = dtd.dNext[d]) {
                int ae = dtd.dAttr[d];
                if (qStamp[ae] == stamp) continue;
                qStamp[ae] = stamp;
                if (++defaults > bounds.defaultsBase() + bounds.defaultsPerByte() * at) {
                    throw fail(ParseError.Reason.DEFAULTS, Rule.NONE, tokStart);
                }
                if (attrCount + nsTmp + 1 > limits.attributes()) throw fail(ParseError.Reason.ATTRIBUTES, Rule.NONE, tokStart);
                if (qNs[ae] != 0) {
                    growNs(nsTmp);
                    nsEntry[nsTmp] = ae;
                    nsVArr[nsTmp] = 2;
                    nsVStart[nsTmp] = dtd.dDefOff[d];
                    nsVLen[nsTmp] = dtd.dDefLen[d];
                    nsTmp++;
                } else {
                    growAttrs(attrCount);
                    int i = attrCount++;
                    attrEntry[i] = ae;
                    attrArr[i] = 2;
                    attrStart[i] = dtd.dDefOff[d];
                    attrLength[i] = dtd.dDefLen[d];
                    attrFlags[i] = (byte) (A_DEFAULTED | (dtd.dAscii[d] != 0 ? A_ASCII : 0) | typeFlags(dtd.dType[d]));
                    attrPos[i] = (int) Math.min(Integer.MAX_VALUE, fd > 0 ? outer : base + tokStart);
                }
            }
        }
        // namespace declarations
        int mark = undoN;
        int n = 0;
        for (int i = 0; i < nsTmp; i++) {
            int de = nsEntry[i];
            if (qColon[de] < 0) throw wf(Rule.QNAME, tokStart);
            int slot;
            if (qNs[de] == 1) {
                slot = 0;
            } else {
                slot = declaredSlot(de);
            }
            byte[] va = arr(nsVArr[i]);
            int vs = nsVStart[i];
            int vl = nsVLen[i];
            int u;
            if (vl == 0) {
                if (slot != 0 && !xml11) throw wf(Rule.NO_PREFIX_UNDECLARING, tokStart);
                u = -1;
            } else {
                u = doc.uri(va, vs, vl);
            }
            if (slot == xmlSlot) {
                if (u != Names.XML) throw wf(Rule.RESERVED_PREFIX, tokStart);
                continue;
            }
            if (u == Names.XML || u == Names.XMLNS) throw wf(Rule.RESERVED_PREFIX, tokStart);
            if (undoN == undoSlot.length) {
                int cap = undoSlot.length * 2;
                charge(8L * undoSlot.length);
                undoSlot = Arrays.copyOf(undoSlot, cap);
                undoOld = Arrays.copyOf(undoOld, cap);
            }
            room(slot);
            undoSlot[undoN] = slot;
            undoOld[undoN++] = bound[slot];
            bound[slot] = u;
            nsPrefix[n] = slot;
            nsUri[n++] = u < 0 ? 0 : u;
        }
        nsCount = n;
        // the element's name
        int word = element(e);
        // attributes' names, xml:space, xml:id, duplicates by expanded name
        int prefixed = 0;
        for (int i = 0; i < attrCount; i++) {
            int ae = attrEntry[i];
            if (qColon[ae] < 0) throw wf(Rule.QNAME, tokStart);
            int w;
            int pf;
            if (qColon[ae] == 0) {
                pf = 0;
                w = qAttrWord[ae];
                if (w < 0 || qAttrUri[ae] != 0) {
                    w = doc.name(0, local(ae));
                    qAttrWord[ae] = w;
                    qAttrUri[ae] = 0;
                }
            } else {
                pf = prefixOf(ae);
                int u = bound[pf];
                if (u < 0) throw wf(Rule.PREFIX_DECLARED, tokStart);
                if (qAttrUri[ae] == u) {
                    w = qAttrWord[ae];
                } else {
                    w = doc.name(u, local(ae)) | Math.min(pf, 255) << 24;
                    qAttrWord[ae] = w;
                    qAttrUri[ae] = u;
                }
                prefixed++;
            }
            attrName[i] = w;
            attrPrefix[i] = pf;
            int sp = qSpecial[ae];
            if (sp == 1) {
                byte[] va = attrArray(i);
                if (same(va, attrStart[i], attrLength[i], "preserve")) preserve = true;
                else if (same(va, attrStart[i], attrLength[i], "default")) preserve = false;
            } else if (sp == 2) {
                if ((attrFlags[i] & A_DEFAULTED) == 0) attrLength[i] = collapse(attrArray(i), attrStart[i], attrLength[i]);
                attrFlags[i] |= A_ID;
            }
        }
        if (prefixed > 1) duplicates(prefixed);
        // push
        if (depth >= limits.depth()) throw fail(ParseError.Reason.DEPTH, Rule.NONE, tokStart);
        if (depth == stEntry.length) growStack();
        stEntry[depth] = e;
        stWord[depth] = word;
        stMark[depth] = mark | (preserve ? Integer.MIN_VALUE : 0);
        depth++;
        if (state == S_PROLOG) state = S_CONTENT;
        name = word;
        prefix = prefixOf(e);
        flags = preserve ? F_PRESERVE : 0;
        pendingEnd = empty;
        return START;
    }

    private void growStack() {
        int cap = (int) Math.min((long) limits.depth(), stEntry.length * 2L);
        charge(12L * (cap - stEntry.length));
        stEntry = Arrays.copyOf(stEntry, cap);
        stWord = Arrays.copyOf(stWord, cap);
        stMark = Arrays.copyOf(stMark, cap);
    }

    /**
     * What {@link #started} does for a start tag without attributes whose element has no attribute list in the DTD: no
     * defaults, declarations or attribute names to handle, and {@code xml:space} as the parent has it.
     */
    private int plainStart(int e) {
        int d = depth;
        attrCount = 0;
        nsCount = 0;
        int word = element(e);
        if (d >= limits.depth()) throw fail(ParseError.Reason.DEPTH, Rule.NONE, tokStart);
        if (d == stEntry.length) growStack();
        boolean preserve = d > 0 && stMark[d - 1] < 0;
        stEntry[d] = e;
        stWord[d] = word;
        stMark[d] = undoN | (preserve ? Integer.MIN_VALUE : 0);
        depth = d + 1;
        name = word;
        prefix = prefixOf(e);
        flags = preserve ? F_PRESERVE : 0;
        return START;
    }

    private static boolean same(byte[] a, int off, int len, String s) {
        if (len != s.length()) return false;
        for (int i = 0; i < len; i++) if (a[off + i] != s.charAt(i)) return false;
        return true;
    }

    private static int typeFlags(int type) {
        return type == Dtd.T_ID ? A_ID : type == Dtd.T_IDREF || type == Dtd.T_IDREFS ? A_IDREFS : 0;
    }

    /** Applies a declared type to written attribute {@code i}: its value trimmed and collapsed unless CDATA, its flags. */
    private void typed(int i, int type) {
        if (type == Dtd.T_CDATA) return;
        attrLength[i] = collapse(attrArray(i), attrStart[i], attrLength[i]);
        attrFlags[i] |= (byte) typeFlags(type);
    }

    /** Trims spaces and collapses inner runs of spaces to one, in place; the new length. */
    private static int collapse(byte[] a, int off, int len) {
        int w = off;
        int end = off + len;
        int i = off;
        while (i < end && a[i] == ' ') i++;
        boolean space = false;
        for (; i < end; i++) {
            byte c = a[i];
            if (c == ' ') {
                space = true;
            } else {
                if (space && w > off) a[w++] = ' ';
                space = false;
                a[w++] = c;
            }
        }
        return w - off;
    }

    /** Fails on two prefixed attributes with the same expanded name: a keyed set of name codes, sorted under attack. */
    private void duplicates(int prefixed) {
        int slots = Integer.highestOneBit(prefixed * 4 - 1) << 1;
        if (dup.length < slots) {
            charge(4L * (slots - dup.length));
            dup = new int[slots];
        }
        int mask = slots - 1;
        long probes = 0;
        int ops = 0;
        boolean attacked = false;
        for (int i = 0; i < attrCount && !attacked; i++) {
            if (attrPrefix[i] == 0) continue;
            int code = attrName[i] & 0xFFFFFF;
            int s = (int) Hashing.fast(code, rt.k0, rt.k1) & mask;
            ops++;
            for (int v; (v = dup[s]) != 0; s = (s + 1) & mask) {
                probes++;
                if (v - 1 == code) {
                    clearDup(slots);
                    throw wf(Rule.ATTRIBUTES_UNIQUE, tokStart);
                }
            }
            probes++;
            dup[s] = code + 1;
            if (probes > 8L * ops + 64) attacked = true;
        }
        clearDup(slots);
        if (attacked) {
            charge(4L * prefixed);
            int[] codes = new int[prefixed];
            int n = 0;
            for (int i = 0; i < attrCount; i++) if (attrPrefix[i] != 0) codes[n++] = attrName[i] & 0xFFFFFF;
            Arrays.sort(codes);
            for (int i = 1; i < n; i++) if (codes[i] == codes[i - 1]) throw wf(Rule.ATTRIBUTES_UNIQUE, tokStart);
        }
    }

    private void clearDup(int slots) {
        Arrays.fill(dup, 0, slots, 0);
    }

    // ================================================================== names

    private static final byte[] NAMEC = new byte[256];
    private static final int N_START = 1, N_CHAR = 2;

    static {
        for (int c = 'A'; c <= 'Z'; c++) NAMEC[c] = N_START | N_CHAR;
        for (int c = 'a'; c <= 'z'; c++) NAMEC[c] = N_START | N_CHAR;
        NAMEC['_'] = N_START | N_CHAR;
        NAMEC[':'] = N_START | N_CHAR;
        for (int c = '0'; c <= '9'; c++) NAMEC[c] = N_CHAR;
        NAMEC['-'] = N_CHAR;
        NAMEC['.'] = N_CHAR;
    }

    static boolean nameStart(int c) {
        if (c < 0x80) return (NAMEC[c] & N_START) != 0;
        return c >= 0xC0 && c <= 0xD6 || c >= 0xD8 && c <= 0xF6 || c >= 0xF8 && c <= 0x2FF || c >= 0x370 && c <= 0x37D
                || c >= 0x37F && c <= 0x1FFF || c >= 0x200C && c <= 0x200D || c >= 0x2070 && c <= 0x218F
                || c >= 0x2C00 && c <= 0x2FEF || c >= 0x3001 && c <= 0xD7FF || c >= 0xF900 && c <= 0xFDCF
                || c >= 0xFDF0 && c <= 0xFFFD || c >= 0x10000 && c <= 0xEFFFF;
    }

    static boolean nameChar(int c) {
        if (c < 0x80) return (NAMEC[c] & N_CHAR) != 0;
        return nameStart(c) || c == 0xB7 || c >= 0x300 && c <= 0x36F || c >= 0x203F && c <= 0x2040;
    }

    /** The length of the last decoded UTF-8 sequence. */
    private int ulen;

    /**
     * Decodes the UTF-8 sequence at {@code p} of {@link #b}, whose first byte is 0x80 or more; the caller made 4 bytes
     * available or the input ends sooner. Malformed UTF-8 is an encoding error.
     */
    private int decode(int p) {
        int c0 = b[p] & 0xFF;
        int n;
        int cp;
        int min;
        if (c0 >= 0xC2 && c0 <= 0xDF) {
            n = 2;
            cp = c0 & 0x1F;
            min = 0x80;
        } else if (c0 >= 0xE0 && c0 <= 0xEF) {
            n = 3;
            cp = c0 & 0x0F;
            min = 0x800;
        } else if (c0 >= 0xF0 && c0 <= 0xF4) {
            n = 4;
            cp = c0 & 0x07;
            min = 0x10000;
        } else {
            throw fail(ParseError.Reason.ENCODING, Rule.NONE, p);
        }
        if (lim - p < n) throw fail(ParseError.Reason.ENCODING, Rule.NONE, p);
        for (int i = 1; i < n; i++) {
            int x = b[p + i] & 0xFF;
            if ((x & 0xC0) != 0x80) throw fail(ParseError.Reason.ENCODING, Rule.NONE, p);
            cp = cp << 6 | x & 0x3F;
        }
        if (cp < min || cp > 0x10FFFF || cp >= 0xD800 && cp <= 0xDFFF) throw fail(ParseError.Reason.ENCODING, Rule.NONE, p);
        ulen = n;
        return cp;
    }

    /** Whether code point {@code c}, written as itself, is a character of the version. */
    private boolean literalChar(int c) {
        if (c < 0x20) return c == 9 || c == 10 || c == 13;
        if (c < 0x7F) return true;
        if (xml11 && c <= 0x9F) return c == 0x85;
        return c <= 0xD7FF || c >= 0xE000 && c <= 0xFFFD || c >= 0x10000 && c <= 0x10FFFF;
    }

    /** Whether code point {@code c}, written as a character reference, names a character the version allows. */
    private boolean referencedChar(int c) {
        if (xml11) return c >= 1 && c <= 0xD7FF || c >= 0xE000 && c <= 0xFFFD || c >= 0x10000 && c <= 0x10FFFF;
        if (c < 0x20) return c == 9 || c == 10 || c == 13;
        return c <= 0xD7FF || c >= 0xE000 && c <= 0xFFFD || c >= 0x10000 && c <= 0x10FFFF;
    }

    /**
     * Scans a name at {@link #pos} into [{@link #m1}, {@link #pos}), within {@code nameBytes}; {@code rule} when there is
     * none.
     */
    private void scanName(Rule rule) {
        m1 = pos;
        if (pos >= lim && !need(1)) throw wf(rule);
        int c = b[pos] & 0xFF;
        if (c < 0x80) {
            if ((NAMEC[c] & N_START) == 0) throw wf(c == '%' && dtdMode ? Rule.PE_IN_INTERNAL_SUBSET : rule);
            pos++;
        } else {
            need(4);
            int cp = decode(pos);
            if (!nameStart(cp)) throw wf(rule);
            pos += ulen;
        }
        long max = limits.nameBytes();
        for (;;) {
            int p = pos;
            byte[] bb = b;
            int l = lim;
            while (p < l && (NAMEC[bb[p] & 0xFF] & N_CHAR) != 0) p++;
            pos = p;
            if (p - m1 > max) throw fail(ParseError.Reason.NAME, Rule.NONE, m1);
            if (p >= l) {
                if (!need(1)) return;
                continue;
            }
            int x = bb[p] & 0xFF;
            if (x < 0x80) return;
            need(4);
            int cp = decode(pos);
            if (!nameChar(cp)) return;
            pos += ulen;
            if (pos - m1 > max) throw fail(ParseError.Reason.NAME, Rule.NONE, m1);
        }
    }

    /** A name at {@link #pos}: its entry in the name cache. A document's element or attribute name must be a QName. */
    private int name(Rule rule, boolean qname) {
        int last = lastName;
        int e = last < 0 ? -1 : qNext[last];
        int p = pos;
        int len = e < 0 ? 0 : qn.len(e);
        int c;
        if (e >= 0 && lim - p > len && Hashing.same(b, p, qn.store(), qn.off(e), len)
                && (c = b[p + len] & 0xFF) < 0x80 && (NAMEC[c] & N_CHAR) == 0) {
            // the name that came next last time, whole: no scan, no hash
            m1 = p;
            pos = p + len;
        } else {
            scanName(rule);
            len = pos - m1;
            if (e < 0 || !qn.same(e, b, m1, len)) {
                e = entry(b, m1, len);
                if (last >= 0) qNext[last] = e;
            }
        }
        lastName = e;
        if (qname && qColon[e] < 0) throw wf(Rule.QNAME, m1);
        return e;
    }

    /** The cache entry of a name's bytes, added when absent. */
    private int entry(byte[] a, int s, int len) {
        int e = qn.find(a, s, len);
        if (e >= 0) return e;
        e = qn.add(a, s, len);
        if (e == qColon.length) growQ();
        int colon = 0;
        int n = 0;
        for (int i = 0; i < len; i++) {
            if (a[s + i] == ':' && n++ == 0) colon = i;
        }
        boolean ok = n == 0 || n == 1 && colon > 0 && colon < len - 1 && startsName(a, s + colon + 1, s + len);
        qColon[e] = ok ? colon : -1;
        qNs[e] = len == 5 && same(a, s, 5, "xmlns") ? 1 : ok && colon == 5 && same(a, s, 5, "xmlns") ? 2 : 0;
        qSpecial[e] = ok && colon == 3 && same(a, s, 3, "xml")
                ? len == 9 && same(a, s + 4, 5, "space") ? 1 : len == 6 && same(a, s + 4, 2, "id") ? 2 : 0 : 0;
        qPrefix[e] = -2;
        qLocal[e] = -1;
        qWord[e] = -1;
        qUri[e] = -3;
        qAttrWord[e] = -1;
        qAttrUri[e] = -3;
        qStamp[e] = 0;
        qElem[e] = 0;
        qAtt[e] = -1;
        qNext[e] = -1;
        tags(e, a, s, len);
        return e;
    }

    /** Sets entry {@code e}'s start and end tag patterns from its name's bytes. */
    private void tags(int e, byte[] a, int s, int len) {
        pattern(qStartTag, qStartMask, 2 * e, a, s, len, 1);
        pattern(qEndTag, qEndMask, 2 * e, a, s, len, 2);
    }

    /**
     * The pattern at {@code at} and {@code at + 1} of a tag of {@code lead} bytes ({@code <} or {@code </}), the name and
     * {@code >}; a tag of more than sixteen bytes gets the pattern 0 under the mask 0xFF, which no tag matches.
     */
    private static void pattern(long[] tag, long[] mask, int at, byte[] a, int s, int len, int lead) {
        int n = lead + len + 1;
        if (n > 16) {
            tag[at] = 0;
            mask[at] = 0xFF;
            tag[at + 1] = 0;
            mask[at + 1] = 0;
            return;
        }
        long lo = 0;
        long hi = 0;
        for (int i = 0; i < n; i++) {
            int c = i == 0 ? '<' : i < lead ? '/' : i < lead + len ? a[s + i - lead] & 0xFF : '>';
            if (i < 8) lo |= (long) c << (8 * i);
            else hi |= (long) c << (8 * (i - 8));
        }
        tag[at] = lo;
        mask[at] = n >= 8 ? -1L : (1L << (8 * n)) - 1;
        tag[at + 1] = hi;
        mask[at + 1] = n <= 8 ? 0 : n == 16 ? -1L : (1L << (8 * (n - 8))) - 1;
    }

    private static boolean startsName(byte[] a, int p, int end) {
        int c = a[p] & 0xFF;
        if (c < 0x80) return (NAMEC[c] & N_START) != 0 && c != ':';
        int n = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
        if (p + n > end) return false;
        int cp = c & (n == 4 ? 0x07 : n == 3 ? 0x0F : 0x1F);
        for (int i = 1; i < n; i++) cp = cp << 6 | a[p + i] & 0x3F;
        return nameStart(cp);
    }

    private void growQ() {
        int cap = qColon.length * 2;
        charge(116L * (cap - qColon.length));
        qColon = Arrays.copyOf(qColon, cap);
        qNs = Arrays.copyOf(qNs, cap);
        qSpecial = Arrays.copyOf(qSpecial, cap);
        qPrefix = Arrays.copyOf(qPrefix, cap);
        qLocal = Arrays.copyOf(qLocal, cap);
        qWord = Arrays.copyOf(qWord, cap);
        qUri = Arrays.copyOf(qUri, cap);
        qAttrWord = Arrays.copyOf(qAttrWord, cap);
        qAttrUri = Arrays.copyOf(qAttrUri, cap);
        qStamp = Arrays.copyOf(qStamp, cap);
        qElem = Arrays.copyOf(qElem, cap);
        qAtt = Arrays.copyOf(qAtt, cap);
        qNext = Arrays.copyOf(qNext, cap);
        qStartTag = Arrays.copyOf(qStartTag, 2 * cap);
        qStartMask = Arrays.copyOf(qStartMask, 2 * cap);
        qEndTag = Arrays.copyOf(qEndTag, 2 * cap);
        qEndMask = Arrays.copyOf(qEndMask, 2 * cap);
    }

    /** Makes room in {@link #bound} for {@code slot}. */
    private void room(int slot) {
        if (slot < bound.length) return;
        int cap = Math.max(slot + 1, bound.length * 2);
        charge(4L * (cap - bound.length));
        int old = bound.length;
        bound = Arrays.copyOf(bound, cap);
        Arrays.fill(bound, old, cap, -1);
    }

    /** The prefix slot of a QName entry, 0 when it has no prefix; {@code xmlns} as a prefix of a name is an error. */
    private int prefixOf(int e) {
        int p = qPrefix[e];
        if (p != -2) return p;
        int colon = qColon[e];
        if (colon == 0) {
            p = 0;
        } else {
            byte[] st = qn.store();
            int off = qn.off(e);
            if (colon == 5 && same(st, off, 5, "xmlns")) throw wf(Rule.RESERVED_PREFIX, tokStart);
            p = doc.prefix(st, off, colon);
            room(p);
        }
        qPrefix[e] = p;
        return p;
    }

    /** The slot of the prefix an {@code xmlns:p} entry declares. */
    private int declaredSlot(int e) {
        int p = qPrefix[e];
        if (p != -2) return p;
        byte[] st = qn.store();
        int off = qn.off(e) + 6;
        int len = qn.len(e) - 6;
        if (len == 5 && same(st, off, 5, "xmlns")) throw wf(Rule.RESERVED_PREFIX, tokStart);
        p = doc.prefix(st, off, len);
        room(p);
        qPrefix[e] = p;
        return p;
    }

    private int local(int e) {
        int l = qLocal[e];
        if (l >= 0) return l;
        int colon = qColon[e];
        int skip = colon == 0 ? 0 : colon + 1;
        l = doc.local(qn.store(), qn.off(e) + skip, qn.len(e) - skip);
        qLocal[e] = l;
        return l;
    }

    /** The name word of element entry {@code e} under the bindings now. */
    private int element(int e) {
        int pf = prefixOf(e);
        int u = pf == 0 ? Math.max(0, bound[0]) : bound[pf];
        if (u < 0) throw wf(Rule.PREFIX_DECLARED, tokStart);
        if (qUri[e] == u) return qWord[e];
        int w = doc.name(u, local(e)) | Math.min(pf, 255) << 24;
        qUri[e] = u;
        qWord[e] = w;
        return w;
    }

    // ================================================================== end tags

    private int endTag() {
        tokStart = pos;
        if (depth == 0) throw wf(Rule.CONTENT);
        if (fd > 0 && depth <= fDepth[fd - 1]) throw wf(Rule.PARSED_ENTITY_CONTENT);
        int e = stEntry[depth - 1];
        int len = qn.len(e);
        pos += 2;
        if (!need(len + 1)) throw wf(Rule.ELEMENT_TYPE_MATCH, tokStart);
        if (!Hashing.same(b, pos, qn.store(), qn.off(e), len)) throw wf(Rule.ELEMENT_TYPE_MATCH, tokStart);
        int c = b[pos + len] & 0xFF;
        if (c < 0x80 ? (NAMEC[c] & N_CHAR) != 0 : continuesName(pos + len)) throw wf(Rule.ELEMENT_TYPE_MATCH, tokStart);
        pos += len;
        if (b[pos] == '>') {
            pos++;
            return endOf();
        }
        s();
        int x = peek();
        if (x != '>') throw wf(Rule.END_TAG);
        pos++;
        return endOf();
    }

    private boolean continuesName(int p) {
        // pos is restored by its distance from p: need may move both with the window
        int back = p - pos;
        pos = p;
        need(4);
        p = pos;
        pos = p - back;
        int cp = decode(p);
        return nameChar(cp);
    }

    private int endOf() {
        int d = depth - 1;
        name = stWord[d];
        prefix = qPrefix[stEntry[d]];
        flags = stMark[d] < 0 ? F_PRESERVE : 0;
        int mark = stMark[d] & Integer.MAX_VALUE;
        while (undoN > mark) {
            undoN--;
            bound[undoSlot[undoN]] = undoOld[undoN];
        }
        depth = d;
        if (d == 0 && shape != Shape.FRAGMENT) state = S_EPILOG;
        return END;
    }

    // ================================================================== text

    private static final byte[] TXT10 = new byte[256];
    private static final byte[] TXT11 = new byte[256];
    private static final byte[] CDT10 = new byte[256];
    private static final byte[] CDT11 = new byte[256];
    private static final byte[] ATT10 = new byte[256];
    private static final byte[] ATT11 = new byte[256];

    static {
        for (int c = 0; c < 256; c++) {
            byte t;
            if (c >= 0x80) t = 6;
            else if (c == ' ' || c == '\t' || c == '\n') t = 1;
            else if (c == '\r') t = 2;
            else if (c < 0x20) t = 7;
            else if (c == '<') t = 3;
            else if (c == '&') t = 4;
            else if (c == ']') t = 5;
            else t = 0;
            TXT10[c] = t;
            TXT11[c] = c == 0x7F ? 7 : t;
            byte d = t == 3 || t == 4 ? 0 : t;
            CDT10[c] = d;
            CDT11[c] = c == 0x7F ? 7 : d;
            byte a;
            if (c >= 0x80) a = 6;
            else if (c == '\t' || c == '\n') a = 1;
            else if (c == '\r') a = 2;
            else if (c < 0x20) a = 7;
            else if (c == '"' || c == '\'') a = 3;
            else if (c == '&') a = 4;
            else if (c == '<') a = 5;
            else a = 0;
            ATT10[c] = a;
            ATT11[c] = c == 0x7F ? 7 : a;
        }
    }

    /** Bytes in a run of text or of an attribute value read one at a time before the run is read eight at a time. */
    static final int RUN = 64;
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long ONES = 0x0101010101010101L;
    private static final long HIGH = 0x8080808080808080L;
    private static final long B_LT = '<' * ONES, B_AMP = '&' * ONES, B_BRACKET = ']' * ONES, B_QUOT = '"' * ONES,
            B_APOS = '\'' * ONES, B_SPACE = 0x20 * ONES;

    /**
     * The end of the run from {@code p}, before {@code l}, of bytes whose class in {@code t} is at most {@code max}. Read
     * through the table one byte at a time; after {@link #RUN} such bytes, sixteen at a time as two {@code long}s, stopping
     * at any sixteen that hold a byte below 0x20, 0x7F or above, or one of {@code c1} to {@code c4} (each a byte repeated
     * eight times), and there one byte at a time again, for at most sixteen. So a long run costs a few operations per eight bytes, and the bytes that
     * stop it are still judged by the table.
     */
    private static int run(byte[] bb, int p, int l, byte[] t, int max, long c1, long c2, long c3, long c4) {
        int stop = l - p > RUN ? p + RUN : l;
        while (p < stop && t[bb[p] & 0xFF] <= max) p++;
        // the last start of a sixteen-byte read, held in a local: the loop's one test is against it
        int last = l - 16;
        while (p == stop && p < l) {
            while (p <= last) {
                long x = (long) LONG.get(bb, p);
                long y = (long) LONG.get(bb, p + 8);
                if (((stops(x, c1, c2, c3, c4) | stops(y, c1, c2, c3, c4)) & HIGH) != 0) break;
                p += 16;
            }
            stop = l - p > 16 ? p + 16 : l;
            while (p < stop && t[bb[p] & 0xFF] <= max) p++;
        }
        return p;
    }

    /**
     * The high bit set in the first byte of {@code x} that is below 0x20, 0x7F or above, or equal to a byte of c1 to c4,
     * each an ASCII byte repeated, and possibly in bytes above it; in no byte when there is none. Below that first byte
     * every byte is printable ASCII and differs from c1 to c4, so no carry or borrow crosses into it: its sum and
     * differences are exact, and each of them sets its high bit for its kind of byte. Adding 1 sets it for 0x7F to
     * 0xFE; taking 0x20 away, for a byte below 0x20 and for 0xA0 to 0xFF. A byte equal to c is 0 after the xor, and
     * 0 − 1 is 0xFF.
     */
    private static long stops(long x, long c1, long c2, long c3, long c4) {
        return (x + ONES) | (x - B_SPACE) | ((x ^ c1) - ONES) | ((x ^ c2) - ONES) | ((x ^ c3) - ONES) | ((x ^ c4) - ONES);
    }

    private static final int CUT = -1, SHORT = 0, OK = 1;
    private boolean pieceWs;

    /** Makes {@code k} bytes available inside text without growing the window over a piece: OK, SHORT at the end, or CUT. */
    private int textNeed(int k) {
        while (lim - pos < k) {
            if (fd > 0 || feedEnd) return SHORT;
            if (wr > tokStart) {
                if (held && pieceWs) {
                    holdAppend(b, tokStart, wr - tokStart);
                } else {
                    return CUT;
                }
            }
            tokStart = wr = pos;
            fillWindow();
        }
        return OK;
    }

    private int piece(byte[] arr, int start, int len, boolean ws, boolean ascii, boolean more) {
        value = arr;
        valueStart = start;
        valueLength = len;
        flags = (ws ? F_WS : 0) | (ascii ? F_ASCII : 0) | (more ? F_MORE : 0);
        inText = more;
        return TEXT;
    }

    private void holdAppend(byte[] a, int off, int len) {
        if (holdLen + (long) len > hold.length) {
            long want = Math.max(holdLen + (long) len, Math.max(256, hold.length * 2L));
            if (holdLen + (long) len > tokenMax) throw fail(ParseError.Reason.TOKEN, Rule.NONE, tokStart);
            want = Math.min(want, tokenMax);
            charge(want - hold.length);
            hold = Arrays.copyOf(hold, (int) want);
        }
        System.arraycopy(a, off, hold, holdLen, len);
        holdLen += len;
    }

    /** Leaves the hold of white space; true when the held text must be handed out first as a piece. */
    private boolean unhold() {
        held = false;
        if (holdLen == 0) return false;
        holdAppend(b, tokStart, wr - tokStart);
        tokStart = wr;
        piece(hold, 0, holdLen, true, true, true);
        holdLen = 0;
        return true;
    }

    /**
     * Text from {@link #pos} that starts with a byte other than white space and ends at a tag within {@link #RUN} bytes,
     * with nothing but printable ASCII and white space: returns TEXT with the whole node as one piece, as {@link #text}
     * would. Returns −1 and moves nothing for any other text, which {@link #text} then reads.
     */
    private int shortText() {
        byte[] bb = b;
        byte[] t = xml11 ? TXT11 : TXT10;
        int p = pos;
        if (t[bb[p] & 0xFF] != 0) return -1;
        // the tag's second byte must be in the window too: only "<!" can start a CDATA section
        int stop = Math.min(lim - 1, p + RUN);
        int q = p + 1;
        while (q < stop && t[bb[q] & 0xFF] <= 1) q++;
        if (q >= stop || bb[q] != '<' || bb[q + 1] == '!') return -1;
        inText = false;
        tokStart = p;
        wr = q;
        pos = q;
        return piece(bb, p, q - p, false, true, false);
    }

    /**
     * Scans text from {@link #pos}: a new text node, or the rest of one ({@code cont}). Returns TEXT with a piece, or −1 when
     * the text produced no token (white space dropped in element content, or nothing at all).
     */
    private int text(boolean cont) {
        if (!cont) {
            held = depth > 0 && qElem[stEntry[depth - 1]] == 2;
            holdLen = 0;
        }
        inText = false;
        tokStart = wr = pos;
        boolean ws = true;
        boolean ascii = true;
        for (;;) {
            byte[] bb = b;
            int p = pos;
            int l = lim;
            int cls;
            if (inCdata) {
                byte[] t = xml11 ? CDT11 : CDT10;
                if (held && p < l && bb[p] != ']' && unhold()) return TEXT;
                if (ws) {
                    while (p < l && t[bb[p] & 0xFF] == 1) p++;
                    if (p < l && t[bb[p] & 0xFF] == 0) ws = false;
                }
                if (!ws) p = run(bb, p, l, t, 1, B_BRACKET, B_BRACKET, B_BRACKET, B_BRACKET);
                cls = p < l ? t[bb[p] & 0xFF] : -1;
            } else {
                byte[] t = xml11 ? TXT11 : TXT10;
                if (ws) {
                    while (p < l && t[bb[p] & 0xFF] == 1) p++;
                    if (p < l && t[bb[p] & 0xFF] == 0) {
                        if (held) {
                            moveRun(p);
                            if (unhold()) return TEXT;
                        }
                        ws = false;
                    }
                }
                if (!ws) p = run(bb, p, l, t, 1, B_LT, B_AMP, B_BRACKET, B_BRACKET);
                cls = p < l ? t[bb[p] & 0xFF] : -1;
            }
            moveRun(p);
            pieceWs = ws;
            if (cls < 0) {
                if (fd > 0) {
                    if (inCdata) throw wf(Rule.CDATA);
                    byte[] arr = b;
                    int start = tokStart;
                    int len = wr - tokStart;
                    popFrame();
                    if (len > 0) {
                        if (held && ws) holdAppend(arr, start, len);
                        else return piece(arr, start, len, ws, ascii, true);
                    }
                    tokStart = wr = pos;
                    continue;
                }
                if (feedEnd) {
                    if (inCdata) throw wf(Rule.CDATA, lim);
                    return endText(ws, ascii, cont);
                }
                if (wr > tokStart) {
                    if (held && ws) holdAppend(b, tokStart, wr - tokStart);
                    else return piece(b, tokStart, wr - tokStart, ws, ascii, true);
                }
                tokStart = wr = pos;
                fillWindow();
                continue;
            }
            switch (cls) {
                case 2 -> {
                    if (fd > 0) {
                        b[wr++] = '\r';
                        pos++;
                        continue;
                    }
                    int r = textNeed(xml11 ? 3 : 2);
                    if (r == CUT) return piece(b, tokStart, wr - tokStart, ws, ascii, true);
                    int n = 1;
                    if (lim - pos > 1 && b[pos + 1] == '\n') n = 2;
                    else if (xml11 && lim - pos > 2 && (b[pos + 1] & 0xFF) == 0xC2 && (b[pos + 2] & 0xFF) == 0x85) n = 3;
                    b[wr++] = '\n';
                    pos += n;
                }
                case 3 -> {
                    // most text ends at a tag: only "<!" can start a CDATA section
                    if (lim - pos > 1 && b[pos + 1] != '!') return endText(ws, ascii, cont);
                    int r = textNeed(9);
                    if (r == CUT) return piece(b, tokStart, wr - tokStart, ws, ascii, true);
                    if (r == OK && matches("<![CDATA[")) {
                        inCdata = true;
                        pos += 9;
                        continue;
                    }
                    return endText(ws, ascii, cont);
                }
                case 4 -> {
                    int k = reference(ws, ascii);
                    if (k == TEXT) return TEXT;
                    if (k == 1) ws = false;
                    else if (k == 2) {
                        ws = false;
                        ascii = false;
                    } else if (k == PUSHED) {
                        ws = true;
                        ascii = true;
                    }
                }
                case 5 -> {
                    int r = textNeed(3);
                    if (r == CUT) return piece(b, tokStart, wr - tokStart, ws, ascii, true);
                    if (inCdata) {
                        if (r == OK && b[pos + 1] == ']' && b[pos + 2] == '>') {
                            pos += 3;
                            inCdata = false;
                            continue;
                        }
                    } else if (r == OK && b[pos + 1] == ']' && b[pos + 2] == '>') {
                        throw wf(Rule.CHAR_DATA);
                    }
                    if (held && unhold()) return TEXT;
                    ws = false;
                    b[wr++] = ']';
                    pos++;
                }
                case 6 -> {
                    int r = textNeed(4);
                    if (r == CUT) return piece(b, tokStart, wr - tokStart, ws, ascii, true);
                    int cp = decode(pos);
                    int n = ulen;
                    if (xml11 && fd == 0 && (cp == 0x85 || cp == 0x2028)) {
                        b[wr++] = '\n';
                        pos += n;
                        continue;
                    }
                    if (fd == 0 && !literalChar(cp)) throw wf(Rule.CHAR);
                    if (held && unhold()) return TEXT;
                    ws = false;
                    ascii = false;
                    if (wr != pos) System.arraycopy(b, pos, b, wr, n);
                    wr += n;
                    pos += n;
                }
                default -> {
                    // a control character in an entity's text came from a character reference in its declaration
                    if (fd == 0) throw wf(Rule.CHAR);
                    if (held && unhold()) return TEXT;
                    ws = false;
                    b[wr++] = b[pos++];
                }
            }
        }
    }

    /** Moves the run read up to {@code p} to the write position. */
    private void moveRun(int p) {
        int n = p - pos;
        if (n > 0) {
            if (wr != pos) System.arraycopy(b, pos, b, wr, n);
            wr += n;
            pos = p;
        }
    }

    private int endText(boolean ws, boolean ascii, boolean cont) {
        int len = wr - tokStart;
        if (held && ws) {
            holdLen = 0;
            held = false;
            return -1;
        }
        held = false;
        if (len == 0 && !cont) return -1;
        return piece(b, tokStart, len, ws, ascii, false);
    }

    /**
     * A reference in text at {@link #pos}. Returns TEXT when a piece must be handed out first, 1 when it wrote a character
     * that is not white space, 2 one that is not ASCII either, {@link #PUSHED} when it pushed an entity frame (a new piece
     * starts), 0 when it wrote white space.
     */
    private int reference(boolean ws, boolean ascii) {
        int semi = -1;
        // the bytes after pos already searched, kept as a distance: a refill moves the window, and each byte is read once
        int searched = 1;
        for (;;) {
            int q = pos + searched;
            for (; q < lim; q++) {
                if (b[q] == ';') {
                    semi = q;
                    break;
                }
                if (q - pos > limits.nameBytes() + 16 && b[pos + 1] != '#') break;
            }
            if (semi >= 0) break;
            searched = q - pos;
            if (lim - pos > limits.nameBytes() + 16 && b[pos + 1] != '#') break;
            if (lim - pos >= tokenMax) throw fail(ParseError.Reason.TOKEN, Rule.NONE, pos);
            int r = textNeed(lim - pos + 1);
            if (r == CUT) return piece(b, tokStart, wr - tokStart, ws, ascii, true);
            if (r == SHORT) break;
        }
        if (semi < 0) {
            if (lim - pos > 1 && b[pos + 1] != '#') {
                m1 = pos + 1;
                pos++;
                scanName(Rule.REFERENCE);
                pos = m1 - 1;
            }
            throw wf(Rule.REFERENCE);
        }
        int at = pos;
        if (b[pos + 1] == '#') {
            int cp = charRef(pos + 2, semi);
            boolean white = cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r';
            if (!white && held && unhold()) return TEXT;
            pos = semi + 1;
            wr += Feed.Transcoding.put(b, wr, cp);
            return white ? 0 : cp < 0x80 ? 1 : 2;
        }
        int p = predefined(b, pos + 1, semi);
        if (p > 0) {
            if (held && unhold()) return TEXT;
            pos = semi + 1;
            b[wr++] = (byte) p;
            return 1;
        }
        // a declared entity
        pos++;
        scanName(Rule.REFERENCE);
        if (pos != semi) throw wf(Rule.REFERENCE, pos);
        int nameStart = at + 1;
        int len = semi - nameStart;
        int ent = dtd == null ? -1 : dtd.general.find(b, nameStart, len);
        if (ent < 0) throw wf(Rule.ENTITY_DECLARED, at);
        int kind = dtd.gKind[ent];
        if (kind == Dtd.EXTERNAL) throw fail(ParseError.Reason.EXTERNAL_ENTITY, Rule.NONE, at);
        if (kind == Dtd.UNPARSED) throw wf(Rule.PARSED_ENTITY, at);
        pos = semi + 1;
        byte[] arr = b;
        int start = tokStart;
        int plen = wr - tokStart;
        boolean holding = held && ws;
        pushFrame(ent, false, at);
        if (plen > 0) {
            if (holding) {
                holdAppend(arr, start, plen);
            } else {
                tokStart = wr = pos;
                return piece(arr, start, plen, ws, ascii, true);
            }
        }
        tokStart = wr = pos;
        return PUSHED;
    }

    /** What {@link #reference} returns when it pushed an entity frame. */
    private static final int PUSHED = 4;

    /** The predefined entity named by [from, to), as its byte, or 0. */
    private static int predefined(byte[] a, int from, int to) {
        int n = to - from;
        if (n == 2 && a[from + 1] == 't') {
            if (a[from] == 'l') return '<';
            if (a[from] == 'g') return '>';
        } else if (n == 3 && a[from] == 'a' && a[from + 1] == 'm' && a[from + 2] == 'p') {
            return '&';
        } else if (n == 4) {
            if (a[from] == 'a' && a[from + 1] == 'p' && a[from + 2] == 'o' && a[from + 3] == 's') return '\'';
            if (a[from] == 'q' && a[from + 1] == 'u' && a[from + 2] == 'o' && a[from + 3] == 't') return '"';
        }
        return 0;
    }

    /** Whether {@code c} can stand in a character reference between {@code &#} and {@code ;}: a hex digit or {@code x}. */
    private static boolean refDigit(byte c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F' || c == 'x';
    }

    /** The character a reference's digits [from, to) of {@link #b} name; checked against the version. */
    private int charRef(int from, int to) {
        return charRef(b, from, to, from - 2);
    }

    private int charRef(byte[] a, int from, int to, int at) {
        boolean hex = from < to && a[from] == 'x';
        int i = hex ? from + 1 : from;
        if (i >= to) throw wf(Rule.CHAR_REF, at);
        long v = 0;
        for (; i < to; i++) {
            int c = a[i];
            int d;
            if (c >= '0' && c <= '9') d = c - '0';
            else if (hex && c >= 'a' && c <= 'f') d = c - 'a' + 10;
            else if (hex && c >= 'A' && c <= 'F') d = c - 'A' + 10;
            else throw wf(Rule.CHAR_REF, at);
            v = v * (hex ? 16 : 10) + d;
            if (v > 0x10FFFF) throw wf(Rule.LEGAL_CHARACTER, at);
        }
        if (!referencedChar((int) v)) throw wf(Rule.LEGAL_CHARACTER, at);
        return (int) v;
    }

    // ================================================================== entity frames

    /** Pushes a frame that reads a copy of entity {@code ent}'s replacement text; {@code at} is the reference's start. */
    private void pushFrame(int ent, boolean param, int at) {
        int key = param ? ent | Integer.MIN_VALUE : ent;
        if (fd + 1 > limits.entityDepth()) throw fail(ParseError.Reason.ENTITY, Rule.NONE, at);
        for (int i = 0; i < fd; i++) if (fEnt[i] == key) throw wf(Rule.NO_RECURSION, at);
        int off = param ? dtd.pOff[ent] : dtd.gOff[ent];
        int len = param ? dtd.pLen[ent] : dtd.gLen[ent];
        entityUsed += len;
        if (entityUsed > limits.entityBytes()) throw fail(ParseError.Reason.ENTITY, Rule.NONE, at);
        if (etop + (long) len > ebuf.length) {
            long want = Math.max(etop + (long) len, Math.max(256, ebuf.length * 2L));
            want = Math.min(want, Math.max(etop + (long) len, limits.entityBytes()));
            charge(want - ebuf.length);
            byte[] old = ebuf;
            ebuf = Arrays.copyOf(ebuf, (int) want);
            for (int i = 0; i < fd; i++) if (fRetArr[i] == old) fRetArr[i] = ebuf;
            if (b == old) b = ebuf;
            if (tagArr == old) tagArr = ebuf;
        }
        System.arraycopy(dtd.store, off, ebuf, etop, len);
        if (fd == fEnt.length) {
            int cap = fEnt.length * 2;
            fEnt = Arrays.copyOf(fEnt, cap);
            fStart = Arrays.copyOf(fStart, cap);
            fRetPos = Arrays.copyOf(fRetPos, cap);
            fRetLim = Arrays.copyOf(fRetLim, cap);
            fDepth = Arrays.copyOf(fDepth, cap);
            fRetArr = Arrays.copyOf(fRetArr, cap);
        }
        if (fd == 0) outer = base + at;
        fEnt[fd] = key;
        fStart[fd] = etop;
        fRetPos[fd] = pos;
        fRetLim[fd] = lim;
        fRetArr[fd] = b;
        fDepth[fd] = depth;
        fd++;
        b = ebuf;
        pos = etop;
        lim = etop + len;
        etop = lim;
    }

    private void popFrame() {
        int f = fd - 1;
        if (depth != fDepth[f]) throw wf(Rule.PARSED_ENTITY_CONTENT, lim);
        fd = f;
        etop = fStart[f];
        b = fRetArr[f];
        pos = fRetPos[f];
        lim = fRetLim[f];
        tokStart = pos;
    }

    // ================================================================== attribute values

    /**
     * Reads a quoted value at {@link #pos} and normalizes it: in place in the array being read, or in the side buffer once
     * it holds a declared entity's replacement text. Sets {@link #vSide}, {@link #vStart}, {@link #vAscii}; the value ends
     * at {@link #wr}, or at {@link #sideLen} when in the side buffer. {@code literal} marks a default in the DTD, which
     * always goes to the side buffer.
     */
    private void attrValue(int quote, boolean literal) {
        pos++;
        vAscii = true;
        if (literal) {
            vSide = true;
            vStart = sideLen;
        } else {
            vSide = false;
            vStart = wr = pos;
        }
        byte[] t = xml11 ? ATT11 : ATT10;
        for (;;) {
            byte[] bb = b;
            int p = pos;
            int l = lim;
            p = run(bb, p, l, t, 0, B_QUOT, B_APOS, B_AMP, B_LT);
            int n = p - pos;
            if (n > 0) {
                if (vSide) sideAppend(bb, pos, n);
                else {
                    if (wr != pos) System.arraycopy(bb, pos, bb, wr, n);
                    wr += n;
                }
                pos = p;
            }
            if (p >= l) {
                if (!need(1)) throw wf(Rule.ATT_VALUE);
                continue;
            }
            int c = bb[p] & 0xFF;
            switch (t[c]) {
                case 1 -> {
                    put(' ');
                    pos++;
                }
                case 2 -> {
                    int k = 1;
                    if (fd == 0) {
                        need(xml11 ? 3 : 2);
                        if (lim - pos > 1 && b[pos + 1] == '\n') k = 2;
                        else if (xml11 && lim - pos > 2 && (b[pos + 1] & 0xFF) == 0xC2 && (b[pos + 2] & 0xFF) == 0x85) k = 3;
                    }
                    put(' ');
                    pos += k;
                }
                case 3 -> {
                    if (c == quote) {
                        pos++;
                        return;
                    }
                    put(c);
                    pos++;
                }
                case 4 -> attrReference();
                case 5 -> throw wf(Rule.NO_LT_IN_ATTRIBUTE);
                case 6 -> {
                    need(4);
                    int cp = decode(pos);
                    int k = ulen;
                    if (xml11 && fd == 0 && (cp == 0x85 || cp == 0x2028)) {
                        put(' ');
                    } else {
                        if (fd == 0 && !literalChar(cp)) throw wf(Rule.CHAR);
                        vAscii = false;
                        if (vSide) sideAppend(b, pos, k);
                        else {
                            if (wr != pos) System.arraycopy(b, pos, b, wr, k);
                            wr += k;
                        }
                    }
                    pos += k;
                }
                default -> {
                    if (fd == 0) throw wf(Rule.CHAR);
                    put(c);
                    pos++;
                }
            }
        }
    }

    private void put(int c) {
        if (vSide) {
            if (sideLen == side.length) growSide(1);
            side[sideLen++] = (byte) c;
        } else {
            b[wr++] = (byte) c;
        }
    }

    private void putChar(int cp) {
        if (vSide) {
            if (sideLen + 4 > side.length) growSide(4);
            sideLen += Feed.Transcoding.put(side, sideLen, cp);
        } else {
            wr += Feed.Transcoding.put(b, wr, cp);
        }
        if (cp >= 0x80) vAscii = false;
    }

    private void sideAppend(byte[] a, int off, int n) {
        if (sideLen + (long) n > side.length) growSide(n);
        System.arraycopy(a, off, side, sideLen, n);
        sideLen += n;
    }

    private void growSide(int n) {
        long want = Math.max(sideLen + (long) n, side.length * 2L);
        long max = limits.entityBytes() + tokenMax + 16;
        if (sideLen + (long) n > max) throw fail(ParseError.Reason.ENTITY, Rule.NONE, tokStart);
        want = Math.min(want, max);
        charge(want - side.length);
        side = Arrays.copyOf(side, (int) want);
    }

    /** A reference in an attribute value at {@link #pos}. */
    private void attrReference() {
        int at = pos;
        if (!need(2)) throw wf(Rule.REFERENCE);
        if (b[pos + 1] == '#') {
            // q is kept as its distance from pos, the reference's start: need may move the window
            int q = pos + 2;
            for (;;) {
                if (q >= lim) {
                    int off = q - pos;
                    if (!need(off + 1)) throw wf(Rule.CHAR_REF);
                    q = pos + off;
                }
                if (b[q] == ';') break;
                if (!refDigit(b[q])) throw wf(Rule.CHAR_REF);
                q++;
            }
            int cp = charRef(pos + 2, q);
            pos = q + 1;
            putChar(cp);
            return;
        }
        pos++;
        scanName(Rule.REFERENCE);
        if (peek() != ';') throw wf(Rule.REFERENCE);
        // taken after peek, which may move the window: m1 moves with it
        int ns = m1;
        int len = pos - ns;
        at = ns - 1;
        int p = predefined(b, ns, ns + len);
        if (p > 0) {
            pos++;
            put(p);
            return;
        }
        int ent = dtd == null ? -1 : dtd.general.find(b, ns, len);
        if (ent < 0) throw wf(Rule.ENTITY_DECLARED, at);
        if (dtd.gKind[ent] == Dtd.EXTERNAL) throw wf(Rule.NO_EXTERNAL_ENTITY, at);
        if (dtd.gKind[ent] == Dtd.UNPARSED) throw wf(Rule.PARSED_ENTITY, at);
        pos++;
        if (!vSide) {
            vSide = true;
            int start = sideLen;
            sideAppend(b, vStart, wr - vStart);
            vStart = start;
        }
        expand(ent, at);
    }

    /**
     * Appends entity {@code ent}'s replacement text to the side buffer under attribute-value normalization, with the
     * references in it expanded through an explicit stack.
     */
    private void expand(int ent, int at) {
        int xd = 0;
        xd = xpush(xd, ent, at);
        byte[] st = dtd.store;
        while (xd > 0) {
            int i = xd - 1;
            if (xPos[i] >= xEnd[i]) {
                xd--;
                continue;
            }
            st = dtd.store;
            int c = st[xPos[i]] & 0xFF;
            if (c == '<') throw wf(Rule.NO_LT_IN_ATTRIBUTE, at);
            if (c == '\t' || c == '\n' || c == '\r') {
                put(' ');
                xPos[i]++;
            } else if (c == '&') {
                int s0 = xPos[i] + 1;
                int semi = s0;
                while (semi < xEnd[i] && st[semi] != ';') semi++;
                if (semi >= xEnd[i]) throw wf(Rule.REFERENCE, at);
                xPos[i] = semi + 1;
                if (st[s0] == '#') {
                    putChar(charRef(st, s0 + 1, semi, at));
                } else {
                    int p = predefined(st, s0, semi);
                    if (p > 0) {
                        put(p);
                    } else {
                        int e2 = dtd.general.find(st, s0, semi - s0);
                        if (e2 < 0) throw wf(Rule.ENTITY_DECLARED, at);
                        if (dtd.gKind[e2] == Dtd.EXTERNAL) throw wf(Rule.NO_EXTERNAL_ENTITY, at);
                        if (dtd.gKind[e2] == Dtd.UNPARSED) throw wf(Rule.PARSED_ENTITY, at);
                        xd = xpush(xd, e2, at);
                    }
                }
            } else {
                int n = c < 0x80 ? 1 : c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
                if (c >= 0x80) vAscii = false;
                if (sideLen + n > side.length) growSide(n);
                System.arraycopy(st, xPos[i], side, sideLen, n);
                sideLen += n;
                xPos[i] += n;
            }
        }
    }

    private int xpush(int xd, int ent, int at) {
        if (fd + xd + 1 > limits.entityDepth()) throw fail(ParseError.Reason.ENTITY, Rule.NONE, at);
        for (int i = 0; i < xd; i++) if (xEnt[i] == ent) throw wf(Rule.NO_RECURSION, at);
        for (int i = 0; i < fd; i++) if (fEnt[i] == ent) throw wf(Rule.NO_RECURSION, at);
        entityUsed += dtd.gLen[ent];
        if (entityUsed > limits.entityBytes()) throw fail(ParseError.Reason.ENTITY, Rule.NONE, at);
        if (xd == xEnt.length) {
            int cap = xEnt.length * 2;
            xEnt = Arrays.copyOf(xEnt, cap);
            xPos = Arrays.copyOf(xPos, cap);
            xEnd = Arrays.copyOf(xEnd, cap);
        }
        xEnt[xd] = ent;
        xPos[xd] = dtd.gOff[ent];
        xEnd[xd] = dtd.gOff[ent] + dtd.gLen[ent];
        return xd + 1;
    }

    // ================================================================== comments, PIs

    private int comment() {
        tokStart = pos;
        pos += 4;
        m1 = wr = pos;
        boolean ascii = true;
        for (;;) {
            if (pos >= lim && !need(1)) throw wf(Rule.COMMENT);
            int c = b[pos] & 0xFF;
            if (c == '-') {
                if (!need(2)) throw wf(Rule.COMMENT);
                if (b[pos + 1] == '-') {
                    if (!need(3) || b[pos + 2] != '>') throw wf(Rule.COMMENT);
                    pos += 3;
                    break;
                }
                b[wr++] = '-';
                pos++;
            } else if (c >= 0x80) {
                ascii = false;
                copyChar();
            } else if (c == '\r') {
                newline();
            } else if (c < 0x20 && c != '\t' && c != '\n' || c == 0x7F && xml11) {
                throw wf(Rule.CHAR);
            } else {
                b[wr++] = (byte) c;
                pos++;
            }
        }
        value = b;
        valueStart = m1;
        valueLength = wr - m1;
        flags = ascii ? F_ASCII : 0;
        return COMMENT;
    }

    /** Copies one validated non-ASCII character at {@link #pos} to the write position; NEL and LS become LF in XML 1.1. */
    private void copyChar() {
        need(4);
        int cp = decode(pos);
        int n = ulen;
        if (xml11 && fd == 0 && (cp == 0x85 || cp == 0x2028)) {
            b[wr++] = '\n';
            pos += n;
            return;
        }
        if (!literalChar(cp)) throw wf(Rule.CHAR);
        if (wr != pos) System.arraycopy(b, pos, b, wr, n);
        wr += n;
        pos += n;
    }

    /** A CR at {@link #pos}, written as LF with the LF or NEL after it consumed; kept as CR inside an entity. */
    private void newline() {
        if (fd > 0) {
            b[wr++] = '\r';
            pos++;
            return;
        }
        need(xml11 ? 3 : 2);
        int n = 1;
        if (lim - pos > 1 && b[pos + 1] == '\n') n = 2;
        else if (xml11 && lim - pos > 2 && (b[pos + 1] & 0xFF) == 0xC2 && (b[pos + 2] & 0xFF) == 0x85) n = 3;
        b[wr++] = '\n';
        pos += n;
    }

    private int pi() {
        tokStart = pos;
        pos += 2;
        scanName(Rule.PI);
        int ts = m1;
        int tl = pos - m1;
        for (int i = 0; i < tl; i++) if (b[ts + i] == ':') throw wf(Rule.NAME, ts);
        if (tl == 3 && (b[ts] | 0x20) == 'x' && (b[ts + 1] | 0x20) == 'm' && (b[ts + 2] | 0x20) == 'l') throw wf(Rule.PI_TARGET, ts);
        int local = doc.local(b, ts, tl);
        int c = peek();
        m1 = wr = pos;
        boolean ascii = true;
        if (c == '?') {
            if (!need(2) || b[pos + 1] != '>') throw wf(Rule.PI);
            pos += 2;
        } else {
            if (!s()) throw wf(Rule.PI);
            m1 = wr = pos;
            for (;;) {
                if (pos >= lim && !need(1)) throw wf(Rule.PI);
                int x = b[pos] & 0xFF;
                if (x == '?') {
                    if (!need(2)) throw wf(Rule.PI);
                    if (b[pos + 1] == '>') {
                        pos += 2;
                        break;
                    }
                    b[wr++] = '?';
                    pos++;
                } else if (x >= 0x80) {
                    ascii = false;
                    copyChar();
                } else if (x == '\r') {
                    newline();
                } else if (x < 0x20 && x != '\t' && x != '\n' || x == 0x7F && xml11) {
                    throw wf(Rule.CHAR);
                } else {
                    b[wr++] = (byte) x;
                    pos++;
                }
            }
        }
        name = doc.name(Names.NO_NAMESPACE, local);
        prefix = 0;
        value = b;
        valueStart = m1;
        valueLength = wr - m1;
        flags = ascii ? F_ASCII : 0;
        return PI;
    }

    // ================================================================== declarations

    /** The XML declaration, or for a fragment the text declaration, when the input starts with one. */
    private void declaration() {
        tokStart = pos;
        if (!need(6) || !matches("<?xml") || !isS(b[pos + 5] & 0xFF)) return;
        boolean text = shape == Shape.FRAGMENT;
        Rule rule = text ? Rule.TEXT_DECL : Rule.XML_DECL;
        inDecl = false;
        pos += 5;
        s();
        boolean version = false;
        if (keyword("version")) {
            eq(rule);
            int q = quote(rule);
            // relative to the declaration's start, which a refill moves with the window
            int fromRel = pos - tokStart;
            while (peek() >= '0' && peek() <= '9' || peek() == '.') pos++;
            if (peek() != q) throw wf(Rule.VERSION);
            int from = tokStart + fromRel;
            int len = pos - from;
            if (len < 3 || b[from] != '1' || b[from + 1] != '.') throw wf(Rule.VERSION, from);
            for (int i = from + 2; i < pos; i++) if (b[i] < '0' || b[i] > '9') throw wf(Rule.VERSION, from);
            xml11 = len == 3 && b[from + 2] == '1';
            pos++;
            version = true;
        } else if (!text) {
            throw wf(rule);
        }
        boolean sp = s();
        boolean encoding = false;
        if (keyword("encoding")) {
            if (version && !sp) throw wf(rule);
            eq(rule);
            int q = quote(Rule.ENCODING_DECL);
            int fromRel = pos - tokStart;
            int c = peek();
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z')) throw wf(Rule.ENCODING_DECL);
            pos++;
            for (;;) {
                c = peek();
                if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '_' || c == '-') pos++;
                else break;
                if (pos - tokStart - fromRel > 256) throw wf(Rule.ENCODING_DECL);
            }
            if (c != q) throw wf(Rule.ENCODING_DECL);
            pos++;
            encoding = true;
            sp = s();
        } else if (text) {
            throw wf(rule);
        }
        if (!text && keyword("standalone")) {
            if (!sp) throw wf(rule);
            eq(rule);
            int q = quote(Rule.STANDALONE);
            if (keyword("yes") || keyword("no")) {
                if (peek() != q) throw wf(Rule.STANDALONE);
                pos++;
            } else {
                throw wf(Rule.STANDALONE);
            }
            s();
        }
        if (!need(2) || b[pos] != '?' || b[pos + 1] != '>') throw wf(rule);
        pos += 2;
        inDecl = true;
        if (!encoding && text) throw wf(rule);
    }

    private static boolean isS(int c) { return c == ' ' || c == '\t' || c == '\n' || c == '\r'; }

    /** Consumes {@code k} at {@link #pos} when it is there. */
    private boolean keyword(String k) {
        if (!need(k.length())) return false;
        if (!matches(k)) return false;
        pos += k.length();
        return true;
    }

    private void eq(Rule rule) {
        s();
        expect('=', rule);
        s();
    }

    private int quote(Rule rule) {
        int q = peek();
        if (q != '"' && q != '\'') throw wf(rule);
        pos++;
        return q;
    }

    // ================================================================== the DTD

    private void doctype() {
        tokStart = pos;
        sawDoctype = true;
        dtdMode = true;
        dtd = keptDtd != null ? keptDtd : new Dtd(rt.k0, rt.k1, budget);
        if (keptDtd == null) charge(dtd.bytes());
        keptDtd = dtd;
        pos += 9;
        requireS(Rule.DOCTYPE);
        scanName(Rule.DOCTYPE);
        boolean sp = s();
        int c = peek();
        if (c == 'S' || c == 'P') {
            if (!sp) throw wf(Rule.DOCTYPE);
            externalId(false);
            s();
            c = peek();
        }
        if (c == '[') {
            pos++;
            subset();
            s();
            c = peek();
        }
        if (c != '>') throw wf(Rule.DOCTYPE);
        pos++;
        dtdMode = false;
    }

    /** The internal subset, to its closing {@code ]}. */
    private void subset() {
        for (;;) {
            skipS();
            tokStart = pos;
            if (pos >= lim) {
                if (fd > 0) {
                    popFrame();
                    continue;
                }
                if (!need(1)) throw wf(Rule.DOCTYPE, lim);
                continue;
            }
            int c = b[pos] & 0xFF;
            if (c == ']') {
                if (fd > 0) throw wf(Rule.MARKUP_DECL);
                pos++;
                return;
            }
            if (c == '%') {
                peReference();
                continue;
            }
            if (c != '<' || !need(2)) throw wf(Rule.MARKUP_DECL);
            int d = b[pos + 1];
            if (d == '?') {
                pi();
                continue;
            }
            if (d != '!' || !need(3)) throw wf(Rule.MARKUP_DECL);
            if (b[pos + 2] == '-') {
                if (!need(4) || b[pos + 3] != '-') throw wf(Rule.COMMENT);
                comment();
                continue;
            }
            if (b[pos + 2] == '[') throw wf(Rule.CONDITIONAL_SECT);
            if (need(8) && matches("<!ENTITY")) entityDecl();
            else if (need(9) && matches("<!ATTLIST")) attlistDecl();
            else if (need(9) && matches("<!ELEMENT")) elementDecl();
            else if (need(10) && matches("<!NOTATION")) notationDecl();
            else throw wf(Rule.MARKUP_DECL);
        }
    }

    /** A parameter-entity reference between declarations: an internal one is read; another is skipped. */
    private void peReference() {
        // the reference's start, kept in tokStart so that a refill inside the name moves it with the window
        tokStart = pos;
        pos++;
        scanName(Rule.REFERENCE);
        if (peek() != ';') throw wf(Rule.REFERENCE);
        // taken after peek, which may move the window: m1 moves with it
        int ns = m1;
        int len = pos - ns;
        pos++;
        int ent = dtd.parameter.find(b, ns, len);
        if (ent < 0 || dtd.pKind[ent] != Dtd.INTERNAL) return;
        pushFrame(ent, true, tokStart);
    }

    private void endDecl(Rule rule) {
        s();
        expect('>', rule);
    }

    private void entityDecl() {
        tokStart = pos;
        pos += 8;
        requireS(Rule.ENTITY_DECL);
        boolean param = false;
        if (peek() == '%') {
            pos++;
            if (!s()) throw wf(Rule.PE_IN_INTERNAL_SUBSET);
            param = true;
        }
        scanName(Rule.ENTITY_DECL);
        int ns = m1;
        int nl = pos - ns;
        for (int i = 0; i < nl; i++) if (b[ns + i] == ':') throw wf(Rule.NAME, ns);
        // the name, kept before the literal moves the window
        int nameAt = sideLen;
        sideAppend(b, ns, nl);
        requireS(Rule.ENTITY_DECL);
        int c = peek();
        if (c == '"' || c == '\'') {
            int vs = sideLen;
            entityValue(c);
            int vl = sideLen - vs;
            int i = param ? dtd.parameter(side, nameAt, nl, Dtd.INTERNAL) : dtd.general(side, nameAt, nl, Dtd.INTERNAL);
            if (i >= 0) {
                int off = dtd.put(side, vs, vl);
                if (param) {
                    dtd.pOff[i] = off;
                    dtd.pLen[i] = vl;
                } else {
                    dtd.gOff[i] = off;
                    dtd.gLen[i] = vl;
                }
            }
            endDecl(Rule.ENTITY_DECL);
        } else {
            int[] lit = externalId(false);
            boolean sp = s();
            int kind = Dtd.EXTERNAL;
            if (!param && keyword("NDATA")) {
                if (!sp) throw wf(Rule.ENTITY_DECL);
                requireS(Rule.ENTITY_DECL);
                scanName(Rule.ENTITY_DECL);
                for (int i = m1; i < pos; i++) if (b[i] == ':') throw wf(Rule.NAME, m1);
                kind = Dtd.UNPARSED;
            }
            int i = param ? dtd.parameter(side, nameAt, nl, kind) : dtd.general(side, nameAt, nl, kind);
            if (i >= 0 && !param) {
                dtd.gSysOff[i] = dtd.put(side, lit[0], lit[1]);
                dtd.gSysLen[i] = lit[1];
                if (lit[2] >= 0) {
                    dtd.gPubOff[i] = dtd.put(side, lit[2], lit[3]);
                    dtd.gPubLen[i] = lit[3];
                }
            }
            endDecl(Rule.ENTITY_DECL);
        }
        sideLen = 0;
    }

    /**
     * An external identifier at {@link #pos}: SYSTEM and a system literal, or PUBLIC, a public literal and (unless
     * {@code publicOnly} allows it to be left out) a system literal. Returns the literals' places in the side buffer:
     * system offset and length (−1 when none), public offset and length (−1 when none).
     */
    private int[] externalId(boolean publicOnly) {
        int[] r = {-1, 0, -1, 0};
        if (keyword("SYSTEM")) {
            requireS(Rule.EXTERNAL_ID);
            literal(r, 0, false);
        } else if (keyword("PUBLIC")) {
            requireS(Rule.EXTERNAL_ID);
            literal(r, 2, true);
            boolean sp = s();
            int c = peek();
            if (c == '"' || c == '\'') {
                if (!sp) throw wf(Rule.EXTERNAL_ID);
                literal(r, 0, false);
            } else if (!publicOnly) {
                throw wf(Rule.EXTERNAL_ID);
            }
        } else {
            throw wf(peek() == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.EXTERNAL_ID);
        }
        return r;
    }

    /** A system or public literal, copied to the side buffer as written; its offset and length into {@code r}. */
    private void literal(int[] r, int at, boolean pub) {
        int q = peek();
        if (q != '"' && q != '\'') throw wf(pub ? Rule.PUBID_LITERAL : Rule.SYSTEM_LITERAL);
        pos++;
        int start = sideLen;
        for (;;) {
            int c = peek();
            if (c < 0) throw wf(pub ? Rule.PUBID_LITERAL : Rule.SYSTEM_LITERAL);
            if (c == q) {
                pos++;
                break;
            }
            if (pub) {
                if (!(c == ' ' || c == '\r' || c == '\n' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                        || "-'()+,./:=?;!*#@$_%".indexOf(c) >= 0)) {
                    throw wf(Rule.PUBID_LITERAL);
                }
                put1(c);
                pos++;
            } else if (c >= 0x80) {
                need(4);
                int cp = decode(pos);
                if (!literalChar(cp)) throw wf(Rule.CHAR);
                sideAppend(b, pos, ulen);
                pos += ulen;
            } else if (c < 0x20 && c != '\t' && c != '\n' && c != '\r' || c == 0x7F && xml11) {
                throw wf(Rule.CHAR);
            } else {
                put1(c);
                pos++;
            }
        }
        r[at] = start;
        r[at + 1] = sideLen - start;
    }

    private void put1(int c) {
        if (sideLen == side.length) growSide(1);
        side[sideLen++] = (byte) c;
    }

    /**
     * An entity's literal value into the side buffer: character references replaced, references to general entities kept
     * as written, a parameter-entity reference an error in the internal subset, line ends normalized outside entities.
     */
    private void entityValue(int q) {
        pos++;
        for (;;) {
            int c = peek();
            if (c < 0) throw wf(Rule.ENTITY_VALUE);
            if (c == q) {
                pos++;
                return;
            }
            if (c == '%') throw wf(Rule.PE_IN_INTERNAL_SUBSET);
            if (c == '&') {
                if (!need(2)) throw wf(Rule.REFERENCE);
                if (b[pos + 1] == '#') {
                    // k is kept as its distance from pos, the reference's start: need may move the window
                    int k = pos + 2;
                    for (;;) {
                        if (k >= lim) {
                            int off = k - pos;
                            if (!need(off + 1)) throw wf(Rule.CHAR_REF);
                            k = pos + off;
                        }
                        if (b[k] == ';') break;
                        if (!refDigit(b[k])) throw wf(Rule.CHAR_REF);
                        k++;
                    }
                    int cp = charRef(pos + 2, k);
                    if (sideLen + 4 > side.length) growSide(4);
                    sideLen += Feed.Transcoding.put(side, sideLen, cp);
                    pos = k + 1;
                } else {
                    pos++;
                    scanName(Rule.REFERENCE);
                    if (peek() != ';') throw wf(Rule.REFERENCE);
                    pos++;
                    // from the '&' before the name: a refill inside the name moves the window, and m1 with it
                    sideAppend(b, m1 - 1, pos - (m1 - 1));
                }
            } else if (c == '\r') {
                if (fd == 0) {
                    need(xml11 ? 3 : 2);
                    int n = 1;
                    if (lim - pos > 1 && b[pos + 1] == '\n') n = 2;
                    else if (xml11 && lim - pos > 2 && (b[pos + 1] & 0xFF) == 0xC2 && (b[pos + 2] & 0xFF) == 0x85) n = 3;
                    put1('\n');
                    pos += n;
                } else {
                    put1('\r');
                    pos++;
                }
            } else if (c >= 0x80) {
                need(4);
                int cp = decode(pos);
                int n = ulen;
                if (xml11 && fd == 0 && (cp == 0x85 || cp == 0x2028)) {
                    put1('\n');
                } else {
                    if (!literalChar(cp)) throw wf(Rule.CHAR);
                    sideAppend(b, pos, n);
                }
                pos += n;
            } else if (c < 0x20 && c != '\t' && c != '\n' || c == 0x7F && xml11) {
                throw wf(Rule.CHAR);
            } else {
                put1(c);
                pos++;
            }
        }
    }

    private void attlistDecl() {
        tokStart = pos;
        pos += 9;
        requireS(Rule.ATTLIST_DECL);
        scanName(Rule.ATTLIST_DECL);
        int elem = entry(b, m1, pos - m1);
        int list = qAtt[elem];
        if (list < 0) {
            list = dtd.list();
            qAtt[elem] = list;
        }
        for (;;) {
            boolean sp = s();
            int c = peek();
            if (c == '>') {
                pos++;
                break;
            }
            if (!sp) throw wf(c == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.ATTLIST_DECL);
            scanName(Rule.ATTLIST_DECL);
            int attr = entry(b, m1, pos - m1);
            requireS(Rule.ATTLIST_DECL);
            int type = attType();
            requireS(Rule.ATTLIST_DECL);
            if (qSpecial[attr] == 2) type = Dtd.T_ID;
            int d = dtd.attribute(list, elem, attr, type);
            if (keyword("#REQUIRED") || keyword("#IMPLIED")) continue;
            if (keyword("#FIXED")) requireS(Rule.DEFAULT_DECL);
            int q = peek();
            if (q != '"' && q != '\'') throw wf(q == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.DEFAULT_DECL);
            sideLen = 0;
            attrValue(q, true);
            int len = sideLen - vStart;
            if (type != Dtd.T_CDATA) len = collapse(side, vStart, len);
            if (d >= 0) dtd.defaultOf(list, d, dtd.put(side, vStart, len), len, vAscii);
            sideLen = 0;
        }
    }

    private int attType() {
        if (keyword("CDATA")) return Dtd.T_CDATA;
        if (keyword("IDREFS")) return Dtd.T_IDREFS;
        if (keyword("IDREF")) return Dtd.T_IDREF;
        if (keyword("ID")) return Dtd.T_ID;
        if (keyword("ENTITY")) return Dtd.T_ENTITY;
        if (keyword("ENTITIES")) return Dtd.T_ENTITIES;
        if (keyword("NMTOKENS")) return Dtd.T_NMTOKENS;
        if (keyword("NMTOKEN")) return Dtd.T_NMTOKEN;
        if (keyword("NOTATION")) {
            requireS(Rule.ATTLIST_DECL);
            expect('(', Rule.ATTLIST_DECL);
            enumeration(true);
            return Dtd.T_NOTATION;
        }
        if (peek() == '(') {
            pos++;
            enumeration(false);
            return Dtd.T_ENUM;
        }
        throw wf(peek() == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.ATTLIST_DECL);
    }

    /** The names or name tokens of an enumeration, after its {@code (}, to its {@code )}. */
    private void enumeration(boolean names) {
        for (;;) {
            s();
            if (names) {
                scanName(Rule.ATTLIST_DECL);
                for (int i = m1; i < pos; i++) if (b[i] == ':') throw wf(Rule.NAME, m1);
            } else {
                nmtoken();
            }
            s();
            int c = peek();
            if (c == ')') {
                pos++;
                return;
            }
            expect('|', Rule.ATTLIST_DECL);
        }
    }

    private void nmtoken() {
        // relative to the declaration's start, which a refill moves with the window
        int fromRel = pos - tokStart;
        long max = limits.nameBytes();
        for (;;) {
            int c = peek();
            if (c < 0) break;
            if (c < 0x80) {
                if ((NAMEC[c] & N_CHAR) == 0) break;
                pos++;
            } else {
                need(4);
                int cp = decode(pos);
                if (!nameChar(cp)) break;
                pos += ulen;
            }
            if (pos - tokStart - fromRel > max) throw fail(ParseError.Reason.NAME, Rule.NONE, tokStart + fromRel);
        }
        if (pos == tokStart + fromRel) throw wf(peek() == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.NMTOKEN);
    }

    private void elementDecl() {
        tokStart = pos;
        pos += 9;
        requireS(Rule.ELEMENT_DECL);
        scanName(Rule.ELEMENT_DECL);
        int elem = entry(b, m1, pos - m1);
        requireS(Rule.ELEMENT_DECL);
        int kind;
        if (keyword("EMPTY") || keyword("ANY")) {
            kind = 1;
        } else if (peek() == '(') {
            pos++;
            s();
            if (keyword("#PCDATA")) {
                mixed();
                kind = 1;
            } else {
                children();
                kind = 2;
            }
        } else {
            throw wf(peek() == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.CONTENT_SPEC);
        }
        endDecl(Rule.ELEMENT_DECL);
        if (qElem[elem] == 0) qElem[elem] = kind;
    }

    /** A mixed content model after {@code (#PCDATA}. */
    private void mixed() {
        boolean names = false;
        for (;;) {
            s();
            int c = peek();
            if (c == ')') {
                pos++;
                if (peek() == '*') pos++;
                else if (names) throw wf(Rule.CONTENT_SPEC);
                return;
            }
            expect('|', Rule.CONTENT_SPEC);
            s();
            scanName(Rule.CONTENT_SPEC);
            names = true;
        }
    }

    /** A children content model after its first {@code (}: nested groups on an explicit stack, at most {@code depth} deep. */
    private void children() {
        int[] sep = new int[16];
        int[] items = new int[16];
        int level = 0;
        sep[0] = 0;
        items[0] = 0;
        boolean wantItem = true;
        for (;;) {
            s();
            int c = peek();
            if (wantItem) {
                if (c == '(') {
                    pos++;
                    if (level + 2 > limits.depth()) throw fail(ParseError.Reason.DEPTH, Rule.NONE, pos);
                    level++;
                    if (level == sep.length) {
                        charge(8L * sep.length);
                        sep = Arrays.copyOf(sep, sep.length * 2);
                        items = Arrays.copyOf(items, items.length * 2);
                    }
                    sep[level] = 0;
                    items[level] = 0;
                    continue;
                }
                scanName(Rule.CONTENT_SPEC);
                occurrence();
                items[level]++;
                wantItem = false;
                continue;
            }
            if (c == ')') {
                pos++;
                if (sep[level] == '|' && items[level] < 2) throw wf(Rule.CONTENT_SPEC);
                occurrence();
                if (level == 0) return;
                level--;
                items[level]++;
                continue;
            }
            if (c == ',' || c == '|') {
                if (sep[level] != 0 && sep[level] != c) throw wf(Rule.CONTENT_SPEC);
                sep[level] = c;
                pos++;
                wantItem = true;
                continue;
            }
            throw wf(c == '%' ? Rule.PE_IN_INTERNAL_SUBSET : Rule.CONTENT_SPEC);
        }
    }

    private void occurrence() {
        int c = peek();
        if (c == '?' || c == '*' || c == '+') pos++;
    }

    private void notationDecl() {
        tokStart = pos;
        pos += 10;
        requireS(Rule.NOTATION_DECL);
        scanName(Rule.NOTATION_DECL);
        for (int i = m1; i < pos; i++) if (b[i] == ':') throw wf(Rule.NAME, m1);
        requireS(Rule.NOTATION_DECL);
        externalId(true);
        endDecl(Rule.NOTATION_DECL);
        sideLen = 0;
    }

    // ================================================================== what readers ask

    /** The offset of the token's first byte in the UTF-8 form of the input; inside an entity, of the outermost reference. */
    public long offset() { return fd > 0 ? outer : base + tokStart; }

    /** Open elements after this token. */
    public int depth() { return depth; }

    public boolean xml11() { return xml11; }

    /** The number of prefix slots; slot 0 is the default namespace. */
    public int prefixSlots() { return doc.prefixSlots(); }

    /** The namespace code bound to {@code prefixSlot} now, or −1. */
    public int bound(int prefixSlot) {
        return prefixSlot < bound.length ? bound[prefixSlot] : -1;
    }

    /** The namespace declarations on the open elements, outermost first. */
    public int scopeCount() { return undoN; }

    /** The prefix slot of declaration {@code i}; a slot may repeat. */
    public int scopeSlot(int i) { return undoSlot[i]; }

    /** The slot of a prefix written in content, for QNames there; −1 if the document never declared it. */
    public int prefixSlot(byte[] a, int off, int len) { return doc.findPrefix(a, off, len); }

    /** This document's own names. */
    public DocNames names() { return doc; }

    /** The DTD, from the first START on; null without a DOCTYPE. */
    public Dtd dtd() { return dtd; }

    /** The decision of the feed, for a parse that recounts lines. */
    Feed.Decision decision() { return feed == null ? null : feed.decision; }

    /** The bytes consumed so far, in the UTF-8 form of the input. */
    long consumed() { return base + pos; }

    /** The kept source of a module, at its exact length. */
    byte[] source() { return src == null ? null : Arrays.copyOf(src, srcLen); }

    int sourceLength() { return srcLen; }

    /** The unparsed entities: name, system literal, public literal or null, in declaration order. */
    String[][] unparsed() {
        if (dtd == null) return new String[3][0];
        int n = 0;
        for (int i = 0; i < dtd.general.count(); i++) if (dtd.gKind[i] == Dtd.UNPARSED) n++;
        String[][] r = new String[3][n];
        n = 0;
        for (int i = 0; i < dtd.general.count(); i++) {
            if (dtd.gKind[i] != Dtd.UNPARSED) continue;
            r[0][n] = dtd.name(i);
            r[1][n] = dtd.text(dtd.gSysOff[i], dtd.gSysLen[i]);
            r[2][n] = dtd.gPubOff[i] < 0 ? null : dtd.text(dtd.gPubOff[i], dtd.gPubLen[i]);
            n++;
        }
        return r;
    }

    /** The bytes the strings of {@link #unparsed} hold, at most. */
    long unparsedBytes() {
        if (dtd == null) return 0;
        long n = 0;
        for (int i = 0; i < dtd.general.count(); i++) {
            if (dtd.gKind[i] != Dtd.UNPARSED) continue;
            n += 3 * 48 + 2L * (dtd.general.len(i) + dtd.gSysLen[i] + Math.max(0, dtd.gPubLen[i]));
        }
        return n;
    }

    /** The offset of attribute {@code i} of this START in the UTF-8 form of the input. */
    int attrOffset(int i) { return attrPos[i]; }

    long entityUsed() { return entityUsed; }

    long defaultsApplied() { return defaults; }

    int windowLength() { return win == null ? 0 : win.length; }

    ByteKeys qnames() { return qn; }

    /** Releases what this scanner charged; a second call does nothing. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (meter != null && charged > 0) meter.release(charged);
        charged = 0;
        closeStream();
    }

    boolean closed() { return closed; }

    /** Forgets the meter's charges without releasing them: the tree has taken them over. */
    void handOver() {
        charged = 0;
        closed = true;
    }
}
