package dev.rail8.xslt.ser;

import dev.rail8.xslt.run.Run;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Writes a tree as the xml, xhtml, html and text output methods do, from events: elements with their namespaces and
 * attributes, text, comments and processing instructions. The events need not be namespace-normalized: the writer
 * declares what an element's name and attributes need and leaves out what is already in scope. Layout and escaping
 * follow Saxon 12: three spaces of indentation, attributes wrapped past 80 characters, hexadecimal character
 * references. Text arrives as UTF-8 bytes; runs that need no escaping are copied to the output as they are.
 */
final class Markup {

    static final int XML = 0, XHTML = 1, HTML = 2, TEXT = 3;

    static final String XHTML_NS = "http://www.w3.org/1999/xhtml";
    private static final String SVG_NS = "http://www.w3.org/2000/svg";
    private static final String MATHML_NS = "http://www.w3.org/1998/Math/MathML";
    private static final String XML_NS = "http://www.w3.org/XML/1998/namespace";

    // ----- escape tables for ASCII: 0 copies the byte, 1 is special

    private static final byte[] IN_TEXT = new byte[128];
    private static final byte[] IN_ATTR = new byte[128];

    static {
        for (int i = 0; i < 32; i++) {
            IN_TEXT[i] = 1;
            IN_ATTR[i] = 1;
        }
        IN_TEXT['\n'] = 0;
        IN_TEXT['\t'] = 0;
        for (char c : new char[] {'<', '>', '&', 127}) {
            IN_TEXT[c] = 1;
            IN_ATTR[c] = 1;
        }
        IN_ATTR['"'] = 1;
    }

    private static final byte[] LT = ascii("&lt;"), GT = ascii("&gt;"), AMP = ascii("&amp;"), QUOT = ascii("&#34;"),
            NL = ascii("&#xA;"), CR = ascii("&#xD;"), TAB = ascii("&#x9;"), NBSP = ascii("&nbsp;"),
            CDATA_START = ascii("<![CDATA["), CDATA_END = ascii("]]>");

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    // ----- HTML tables

    private static final Set<String> HTML5_VOID = Set.of("area", "base", "basefont", "br", "col", "embed", "frame", "hr",
            "img", "input", "isindex", "keygen", "link", "meta", "param", "source", "track", "wbr");
    private static final Set<String> HTML4_VOID = Set.of("area", "base", "basefont", "br", "col", "embed", "frame", "hr",
            "img", "input", "isindex", "link", "meta", "param");
    private static final Set<String> XHTML1_VOID = HTML4_VOID;
    private static final Set<String> XHTML5_VOID = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input",
            "keygen", "link", "meta", "param", "source", "track", "wbr");
    private static final Set<String> HTML5_ELEMENTS = Set.of("a", "abbr", "address", "area", "article", "aside", "audio",
            "b", "base", "bdi", "bdo", "blockquote", "body", "br", "button", "canvas", "caption", "cite", "code", "col",
            "colgroup", "datalist", "dd", "del", "details", "dfn", "dialog", "div", "dl", "dt", "em", "embed", "fieldset",
            "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hgroup", "hr",
            "html", "i", "iframe", "img", "input", "ins", "kbd", "keygen", "label", "legend", "li", "link", "map", "mark",
            "menu", "meta", "meter", "nav", "noscript", "object", "ol", "optgroup", "option", "output", "p", "param",
            "pre", "progress", "q", "rp", "rt", "ruby", "s", "samp", "script", "section", "select", "small", "source",
            "span", "strong", "style", "sub", "summary", "sup", "table", "tbody", "td", "textarea", "tfoot", "th",
            "thead", "time", "title", "tr", "track", "u", "ul", "var", "video", "wbr");
    private static final Set<String> BOOLEAN = Set.of("*+hidden", "area+nohref", "audio+autoplay", "audio+controls",
            "audio+loop", "audio+muted", "button+disabled", "button+autofocus", "button+formnovalidate", "details+open",
            "dialog+open", "dir+compact", "dl+compact", "fieldset+disabled", "form+novalidate", "frame+noresize",
            "hr+noshade", "img+ismap", "input+checked", "input+disabled", "input+multiple", "input+readonly",
            "input+required", "input+autofocus", "input+formnovalidate", "iframe+seamless", "keygen+autofocus",
            "keygen+disabled", "menu+compact", "object+declare", "object+typemustmatch", "ol+compact", "ol+reversed",
            "optgroup+disabled", "option+selected", "option+disabled", "script+defer", "script+async",
            "select+multiple", "select+disabled", "select+autofocus", "select+required", "style+scoped", "td+nowrap",
            "textarea+disabled", "textarea+readonly", "textarea+autofocus", "textarea+required", "th+nowrap",
            "track+default", "ul+compact", "video+autoplay", "video+controls", "video+loop", "video+muted");
    private static final Set<String> URI_ATTRIBUTES = Set.of("form+action", "object+archive", "body+background",
            "q+cite", "blockquote+cite", "del+cite", "ins+cite", "object+classid", "object+codebase", "applet+codebase",
            "object+data", "button+datasrc", "div+datasrc", "input+datasrc", "object+datasrc", "select+datasrc",
            "span+datasrc", "table+datasrc", "textarea+datasrc", "script+for", "a+href", "a+name", "area+href",
            "link+href", "base+href", "img+longdesc", "frame+longdesc", "iframe+longdesc", "head+profile",
            "script+src", "input+src", "frame+src", "iframe+src", "img+src", "img+usemap", "input+usemap",
            "object+usemap");
    private static final Set<String> INLINE = Set.of("a", "abbr", "acronym", "applet", "area", "audio", "b", "basefont",
            "bdi", "bdo", "big", "br", "button", "canvas", "cite", "code", "data", "datalist", "del", "dfn", "em", "embed",
            "font", "i", "iframe", "img", "input", "ins", "kbd", "label", "map", "mark", "math", "meter", "noscript",
            "object", "output", "picture", "progress", "q", "ruby", "s", "samp", "script", "select", "small", "span",
            "strike", "strong", "sub", "sup", "svg", "template", "textarea", "time", "tt", "u", "var", "video", "wbr");
    private static final Set<String> FORMATTED = Set.of("pre", "script", "style", "textarea", "title", "xmp");

    private static final int H_INLINE = 1, H_FORMATTED = 2, H_SUPPRESSED = 4;

    // ----- configuration

    private final Out out;
    private final Run run;
    private final int method;
    private final boolean html5;
    private final boolean indent;
    private final boolean undeclare;
    private final String version;
    private final String encodingName;
    private final Params p;
    private final Map<Integer, String> map;
    private final boolean[] mappedAscii = new boolean[128];
    private final boolean hasMap;
    private final Normalizer.Form form;
    private final String doctypeSystem;
    private final String doctypePublic;
    private final boolean wellFormed;
    private final boolean fastUtf8;
    private final Set<QName> cdata;
    private final Set<QName> suppress;
    private final Set<String> suppressLower;
    private final boolean metaTag;
    private final boolean escapeUris;

    // ----- the start tag being collected

    private Name tag;
    private int nsCount;
    private String[] nsPrefix = new String[8];
    private String[] nsUri = new String[8];
    private int attrCount;
    private Name[] attrName = new Name[8];
    private byte[][] attrBuf = new byte[8][];
    private int[] attrOff = new int[8];
    private int[] attrLen = new int[8];
    private boolean[] attrAscii = new boolean[8];
    private boolean[] attrNoMap = new boolean[8];

    // ----- open elements

    private Name[] stack = new Name[32];
    private int[] scopeMark = new int[32];
    private boolean[] cdataAt = new boolean[32];
    private int depth;
    private int skip;
    private boolean seekingHead = true;
    private int dropMetaAt = -1;
    private final ByteBuf cdataText = new ByteBuf();

    // ----- namespaces in scope in the output

    private String[] scopePrefix = new String[16];
    private String[] scopeUri = new String[16];
    private int scopeTop;

    // ----- the XML indenter

    private int level;
    private boolean sameline;
    private boolean afterStartTag;
    private boolean afterEndTag;
    private byte[] pending;
    private int line;
    private int column;
    private int suppressedAt = -1;
    private int wrapIndent = -1;

    // ----- the HTML indenter

    private int[] hProps = new int[32];
    private boolean inFormatted;
    private boolean afterInline;
    private boolean afterEndElement;

    // ----- the emitter

    private boolean started;
    private boolean startedElement;
    private boolean openStartTag;
    private int inScript = -1_000_000;

    /** Whether this writes the text method, which writes nothing but text. */
    boolean textOnly() { return method == TEXT; }

    Markup(Out out, Run run, int method, Params p) {
        this.out = out;
        this.run = run;
        this.method = method;
        this.p = p;
        this.html5 = method == HTML ? htmlVersion5(p) : method == XHTML && p.htmlVersion() != null && isFive(p.htmlVersion());
        this.indent = p.indent() != null ? p.indent() : method == HTML || method == XHTML;
        this.version = p.version() == null ? "1.0" : p.version();
        String enc = p.encoding() == null ? "UTF-8" : p.encoding();
        this.encodingName = enc.equalsIgnoreCase("utf8") ? "UTF-8" : enc;
        this.undeclare = p.undeclarePrefixes();
        this.map = p.characterMap();
        this.hasMap = !map.isEmpty();
        for (Integer c : map.keySet()) if (c < 128) mappedAscii[c] = true;
        this.form = form(p.normalizationForm());
        this.doctypeSystem = p.doctypeSystem() == null || p.doctypeSystem().isEmpty() ? null : p.doctypeSystem();
        this.doctypePublic = p.doctypePublic() == null || p.doctypePublic().isEmpty() ? null : p.doctypePublic();
        this.wellFormed = (method == XML || method == XHTML) && (doctypeSystem != null || p.standalone() != null);
        this.fastUtf8 = out.unicode() && !hasMap;
        this.cdata = p.cdataSectionElements();
        this.suppress = p.suppressIndentation();
        if (method == HTML || method == XHTML) {
            java.util.HashSet<String> s = new java.util.HashSet<>();
            for (QName q : suppress) s.add(q.local().toLowerCase(Locale.ROOT));
            this.suppressLower = s;
        } else {
            this.suppressLower = Set.of();
        }
        this.metaTag = (method == HTML || method == XHTML) && p.includeContentType();
        this.escapeUris = (method == HTML || method == XHTML) && p.escapeUriAttributes();
        this.afterEndTag = p.omitXmlDeclaration() == null || !p.omitXmlDeclaration() || doctypeSystem != null;
    }

    /** The normalization form a normalization-form value names; null for none. */
    static Normalizer.Form form(String name) {
        return switch (name == null ? "none" : name) {
            case "NFC" -> Normalizer.Form.NFC;
            case "NFD" -> Normalizer.Form.NFD;
            case "NFKC" -> Normalizer.Form.NFKC;
            case "NFKD" -> Normalizer.Form.NFKD;
            default -> null;
        };
    }

    /** Whether the html method writes HTML5: the html-version, or else the version, is absent or 5. */
    static boolean htmlVersion5(Params p) {
        String v = p.htmlVersion() != null ? p.htmlVersion() : p.version();
        return v == null || isFive(v);
    }

    private static boolean isFive(String v) {
        try {
            Charges.work(Charges.tenBits(v.length()), 1);
            return new BigDecimal(v.trim()).compareTo(BigDecimal.valueOf(5)) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // =====================================================================================================================
    // events

    void startElement(Name name) {
        if (skip > 0) {
            skip++;
            return;
        }
        flushCdata();
        tag = name;
        nsCount = 0;
        attrCount = 0;
    }

    void namespace(String prefix, String uri) {
        if (skip > 0) return;
        if (nsCount == nsPrefix.length) {
            nsPrefix = Arrays.copyOf(nsPrefix, nsCount * 2);
            nsUri = Arrays.copyOf(nsUri, nsCount * 2);
        }
        nsPrefix[nsCount] = prefix;
        nsUri[nsCount++] = uri;
    }

    void attribute(Name name, byte[] b, int off, int len, boolean ascii) {
        if (skip > 0) return;
        if (attrCount == attrName.length) {
            int n = attrCount * 2;
            attrName = Arrays.copyOf(attrName, n);
            attrBuf = Arrays.copyOf(attrBuf, n);
            attrOff = Arrays.copyOf(attrOff, n);
            attrLen = Arrays.copyOf(attrLen, n);
            attrAscii = Arrays.copyOf(attrAscii, n);
            attrNoMap = Arrays.copyOf(attrNoMap, n);
        }
        attrName[attrCount] = name;
        attrBuf[attrCount] = b;
        attrOff[attrCount] = off;
        attrLen[attrCount] = len;
        attrAscii[attrCount] = ascii;
        attrNoMap[attrCount++] = false;
    }

    void attribute(Name name, String value) {
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        attribute(name, b, 0, b.length, b.length == value.length());
    }

    /** The start tag is complete: everything since {@link #startElement} was its namespaces and attributes. */
    void startContent() {
        if (skip > 0) return;
        if (method == TEXT) {
            push(tag, false);
            return;
        }
        if (dropMetaAt == depth && isNamed(tag, "meta") && contentTypeMeta()) {
            skip = 1;
            return;
        }
        if (escapeUris) escapeUriAttributes();
        if (html5 && (method == HTML || method == XHTML)) removeHtmlPrefixes();
        boolean isCdata = isCdataElement(tag);
        Name head = tag;
        writeStart(tag);
        push(head, isCdata);
        if (metaTag && seekingHead && isNamed(head, "head")) {
            seekingHead = false;
            Name meta = new Name(head.prefix, head.uri, "meta");
            String mt = p.mediaType() == null ? "text/html" : p.mediaType();
            String enc = p.encoding() == null ? "UTF-8" : p.encoding();
            tag = meta;
            nsCount = 0;
            attrCount = 0;
            attribute(new Name("", "", "http-equiv"), "Content-Type");
            attribute(new Name("", "", "content"), mt + "; charset=" + enc);
            writeStart(meta);
            push(meta, false);
            depth--;
            scopeTop = scopeMark[depth];
            writeEnd(meta);
            dropMetaAt = depth;
        }
    }

    void endElement() {
        if (skip > 0) {
            skip--;
            return;
        }
        if (method == TEXT) {
            depth--;
            return;
        }
        flushCdata();
        depth--;
        Name n = stack[depth];
        scopeTop = scopeMark[depth];
        if (dropMetaAt == depth + 1) dropMetaAt = -1;
        writeEnd(n);
    }

    /** Text: UTF-8 bytes; {@code ascii} when they are all ASCII. */
    void text(byte[] b, int off, int len, boolean ascii) {
        if (skip > 0 || len == 0) return;
        if (method == TEXT) {
            plain(b, off, len, ascii);
            return;
        }
        if (depth > 0 && cdataAt[depth - 1]) {
            cdataText.add(b, off, len);
            return;
        }
        characters(b, off, len, ascii, false);
    }

    /**
     * Text written as it is, with no escaping and no character map, as {@code disable-output-escaping} asks: outside any
     * CDATA section, which is another way of escaping.
     */
    void unescapedText(byte[] b, int off, int len, boolean ascii) {
        if (skip > 0 || len == 0) return;
        if (method == TEXT) {
            plain(b, off, len, ascii);
            return;
        }
        flushCdata();
        characters(b, off, len, ascii, true);
    }

    void text(String s) {
        if (s.isEmpty()) return;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        text(b, 0, b.length, b.length == s.length());
    }

    void comment(byte[] b, int off, int len) {
        if (skip > 0 || method == TEXT) return;
        flushCdata();
        if (method == XML && indent) {
            if (afterEndTag) xIndent(); else flushPending();
        } else if (method != XML && indent) {
            if (afterEndElement && depth != 0 && (hProps[depth - 1] & H_INLINE) == 0) hIndent();
            afterEndElement = false;
        }
        String s = new String(b, off, len, StandardCharsets.UTF_8);
        open();
        int bad = out.unencodable(s);
        if (bad >= 0) throw unencodable("comment", bad);
        closeStartTag();
        out.ascii('<');
        out.ascii('!');
        out.ascii('-');
        out.ascii('-');
        out.bytes(b, off, len);
        out.ascii('-');
        out.ascii('-');
        out.ascii('>');
    }

    void pi(String target, byte[] b, int off, int len) {
        if (skip > 0 || method == TEXT) return;
        flushCdata();
        if (method == XML && indent) {
            if (afterEndTag) xIndent(); else flushPending();
        } else if (method != XML && indent) {
            if (afterEndElement && depth != 0 && (hProps[depth - 1] & H_INLINE) == 0) hIndent();
            afterEndElement = false;
        }
        open();
        String data = new String(b, off, len, StandardCharsets.UTF_8);
        int bad = out.unencodable(target);
        if (bad < 0) bad = out.unencodable(data);
        if (bad >= 0) throw unencodable("processing instruction", bad);
        if (method == HTML && data.indexOf('>') >= 0) {
            throw XdmError.of("SERE0015", "a processing instruction in HTML must not contain a > character");
        }
        closeStartTag();
        out.ascii('<');
        out.ascii('?');
        out.string(target);
        if (method == HTML) {
            out.ascii(' ');
            out.bytes(b, off, len);
            out.ascii('>');
        } else {
            if (len > 0) {
                out.ascii(' ');
                out.bytes(b, off, len);
            }
            out.ascii('?');
            out.ascii('>');
        }
    }

    /** The end of the output. */
    void end() {
        flushCdata();
        open();
        closeStartTag();
        if (method == XML && indent && afterEndTag) out.ascii('\n');
    }

    // =====================================================================================================================
    // the filters before the writer

    private void push(Name n, boolean isCdata) {
        if (depth == stack.length) {
            stack = Arrays.copyOf(stack, depth * 2);
            scopeMark = Arrays.copyOf(scopeMark, depth * 2);
            cdataAt = Arrays.copyOf(cdataAt, depth * 2);
        }
        stack[depth] = n;
        cdataAt[depth] = isCdata;
        depth++;
    }

    private boolean isNamed(Name n, String local) {
        if (method == XHTML) {
            if (!n.local.equals(local)) return false;
            return n.uri.equals(XHTML_NS) || html5 && n.uri.isEmpty();
        }
        return n.local.equalsIgnoreCase(local);
    }

    /** Whether the collected meta element declares the content type, so the one the writer adds replaces it. */
    private boolean contentTypeMeta() {
        for (int i = 0; i < attrCount; i++) {
            String a = attrName[i].local;
            if (method == XHTML ? a.equals("http-equiv") : a.equalsIgnoreCase("http-equiv")) {
                String v = new String(attrBuf[i], attrOff[i], attrLen[i], StandardCharsets.UTF_8).strip();
                if (v.equalsIgnoreCase("Content-Type")) return true;
            } else if (method == XHTML ? a.equals("charset") : a.equalsIgnoreCase("charset")) {
                return true;
            }
        }
        return false;
    }

    private void escapeUriAttributes() {
        for (int i = 0; i < attrCount; i++) {
            Name a = attrName[i];
            boolean uriAttribute;
            if (method == HTML) {
                uriAttribute = URI_ATTRIBUTES.contains(tag.lexicalLower() + "+" + a.lexicalLower());
            } else {
                uriAttribute = tag.uri.equals(XHTML_NS) && a.uri.isEmpty() && URI_ATTRIBUTES.contains(tag.local + "+" + a.local);
            }
            if (!uriAttribute) continue;
            // a URI attribute escaped this way is not character-mapped, whether or not any of its characters needs escaping
            attrNoMap[i] = true;
            byte[] b = attrBuf[i];
            int off = attrOff[i];
            int end = off + attrLen[i];
            boolean needs = false;
            for (int k = off; k < end; k++) {
                int c = b[k] & 0xFF;
                if (c < 32 || c > 126) {
                    needs = true;
                    break;
                }
            }
            if (!needs) continue;
            String v = Normalizer.normalize(new String(b, off, end - off, StandardCharsets.UTF_8), Normalizer.Form.NFC);
            byte[] u = v.getBytes(StandardCharsets.UTF_8);
            ByteBuf e = new ByteBuf();
            for (byte x : u) {
                int c = x & 0xFF;
                if (c < 32 || c > 126) {
                    e.add((byte) '%');
                    e.add((byte) "0123456789ABCDEF".charAt(c >> 4));
                    e.add((byte) "0123456789ABCDEF".charAt(c & 0xF));
                } else {
                    e.add(x);
                }
            }
            attrBuf[i] = e.toArray();
            attrOff[i] = 0;
            attrLen[i] = e.size();
            attrAscii[i] = true;
        }
    }

    private static boolean special(String uri) { return uri.equals(XHTML_NS) || uri.equals(SVG_NS) || uri.equals(MATHML_NS); }

    /** HTML5: elements in the XHTML, SVG and MathML namespaces lose their prefix and take the default namespace. */
    private void removeHtmlPrefixes() {
        int k = 0;
        for (int i = 0; i < nsCount; i++) {
            if (special(nsUri[i])) continue;
            nsPrefix[k] = nsPrefix[i];
            nsUri[k++] = nsUri[i];
        }
        nsCount = k;
        if (special(tag.uri)) {
            if (!tag.prefix.isEmpty()) tag = new Name("", tag.uri, tag.local);
            dropPrefix("");
            namespace("", tag.uri);
        }
        for (int i = 0; i < attrCount; i++) {
            Name a = attrName[i];
            if (special(a.uri)) {
                dropPrefix(a.prefix);
                namespace(a.prefix, a.uri);
            }
        }
    }

    private void dropPrefix(String prefix) {
        int k = 0;
        for (int i = 0; i < nsCount; i++) {
            if (nsPrefix[i].equals(prefix)) continue;
            nsPrefix[k] = nsPrefix[i];
            nsUri[k++] = nsUri[i];
        }
        nsCount = k;
    }

    private boolean isCdataElement(Name n) {
        if (cdata.isEmpty()) return false;
        if (method == HTML && (n.uri.isEmpty() || html5 && n.uri.equals(XHTML_NS))) return false;
        return cdata.contains(QName.of(n.uri, n.local));
    }

    /** Writes the text held for a CDATA element as CDATA sections; characters the encoding lacks go between them. */
    private void flushCdata() {
        if (cdataText.size() == 0) return;
        byte[] b = cdataText.toArray();
        cdataText.clear();
        String s = new String(b, StandardCharsets.UTF_8);
        if (form != null) s = Normalizer.normalize(s, form);
        boolean allWhite = isWhite(b, 0, b.length);
        beforeText(allWhite, b, 0, b.length);
        open();
        if (wellFormed && depth == 0 && !allWhite) throw topLevelText();
        closeStartTag();
        StringBuilder run = new StringBuilder();
        boolean inside = false;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            if (!out.canEncode(c)) {
                if (inside) {
                    writeCdataRun(run);
                    out.ascii(CDATA_END);
                    inside = false;
                }
                out.hexRef(c);
                continue;
            }
            if (!inside) {
                out.ascii(CDATA_START);
                inside = true;
            }
            run.appendCodePoint(c);
        }
        if (inside) {
            writeCdataRun(run);
            out.ascii(CDATA_END);
        }
    }

    private void writeCdataRun(StringBuilder run) {
        String r = run.toString();
        run.setLength(0);
        int at = 0;
        int k;
        while ((k = r.indexOf("]]>", at)) >= 0) {
            out.string(r.substring(at, k + 2));
            out.ascii(CDATA_END);
            out.ascii(CDATA_START);
            at = k + 2;
        }
        out.string(r.substring(at));
    }

    // =====================================================================================================================
    // the indenters and the writer

    private void writeStart(Name n) {
        int mark = scopeTop;
        declare(n);
        if (method == XML && indent) {
            if (afterStartTag || afterEndTag) xIndent(); else flushPending();
            level++;
            if (suppressedAt < 0) {
                for (int i = 0; i < attrCount; i++) {
                    if (attrName[i].is(XML_NS, "space")
                            && new String(attrBuf[i], attrOff[i], attrLen[i], StandardCharsets.UTF_8).strip().equals("preserve")) {
                        suppressedAt = level;
                    }
                }
            }
            sameline = true;
            afterStartTag = true;
            afterEndTag = false;
            line = 0;
            if (suppressedAt == -1 && suppress.contains(QName.of(n.uri, n.local))) suppressedAt = level;
            if (suppressedAt < 0) {
                long len = 0;
                for (int i = mark; i < scopeTop; i++) {
                    String pr = scopePrefix[i];
                    len += pr.isEmpty() ? 9 + scopeUri[i].length() : pr.length() + 10 + scopeUri[i].length();
                }
                for (int i = 0; i < attrCount; i++) {
                    Name a = attrName[i];
                    len += a.local.length() + chars(attrBuf[i], attrOff[i], attrLen[i]) + 4
                            + (a.prefix.isEmpty() ? 4 : a.prefix.length() + 5);
                }
                if (len > 80) wrapIndent = (level - 1) * 3 + 2;
            }
        } else if ((method == HTML || method == XHTML) && indent) {
            int within = depth == 0 ? 0 : hProps[depth - 1] & H_SUPPRESSED;
            String l = n.lower();
            int props = (INLINE.contains(l) ? H_INLINE : 0) | (FORMATTED.contains(l) ? H_FORMATTED : 0)
                    | (suppressLower.contains(l) ? H_SUPPRESSED : 0) | within;
            if (depth >= hProps.length) hProps = Arrays.copyOf(hProps, depth * 2 + 2);
            hProps[depth] = props;
            if ((props & H_INLINE) == 0 && !inFormatted && !afterInline && within == 0 && depth != 0) hIndent();
        }
        emitStart(n, mark);
        if ((method == HTML || method == XHTML) && indent) {
            inFormatted = inFormatted || (hProps[depth] & H_FORMATTED) != 0;
            afterInline = false;
            afterEndElement = false;
        }
        if (depth == scopeMark.length) {
            scopeMark = Arrays.copyOf(scopeMark, depth * 2);
            stack = Arrays.copyOf(stack, depth * 2);
            cdataAt = Arrays.copyOf(cdataAt, depth * 2);
        }
        scopeMark[depth] = mark;
    }

    private void writeEnd(Name n) {
        if (method == XML && indent) {
            level--;
            if (afterEndTag && !sameline) xIndent(); else flushPending();
            emitEnd(n);
            sameline = false;
            afterEndTag = true;
            afterStartTag = false;
            line = 0;
            if (level == suppressedAt - 1) suppressedAt = -1;
            return;
        }
        if ((method == HTML || method == XHTML) && indent) {
            int props = hProps[depth];
            boolean inline = (props & H_INLINE) != 0;
            if (afterEndElement && !inline && (props & H_SUPPRESSED) == 0 && !afterInline && !sameline && !inFormatted) {
                hIndent();
                afterInline = false;
            } else {
                afterInline = inline;
            }
            emitEnd(n);
            inFormatted = inFormatted && (props & H_FORMATTED) == 0;
            sameline = false;
            afterEndElement = true;
            return;
        }
        emitEnd(n);
    }

    private void characters(byte[] b, int off, int len, boolean ascii, boolean raw) {
        if (method == XML && indent) {
            if (suppressedAt < 0 && isWhite(b, off, len)) {
                pending = Arrays.copyOfRange(b, off, off + len);
                return;
            }
            flushPending();
            for (int i = off, end = off + len; i < end; i++) {
                int c = b[i];
                if ((c & 0xC0) == 0x80) continue;
                if (c == '\n') {
                    sameline = false;
                    line++;
                    column = 0;
                }
                column++;
            }
            emitText(b, off, len, ascii, raw);
            afterStartTag = false;
            afterEndTag = false;
            return;
        }
        if ((method == HTML || method == XHTML) && indent) {
            int within = depth == 0 ? 0 : hProps[depth - 1] & H_SUPPRESSED;
            if (raw || inFormatted || within > 0 || inScript > 0) {
                emitText(b, off, len, ascii, raw);
            } else {
                lines(b, off, len, ascii);
            }
            afterInline = false;
            afterEndElement = false;
            return;
        }
        emitText(b, off, len, ascii, raw);
    }

    /** Text outside preformatted elements: a newline, and a space past 80 characters, start an indented line. */
    private void lines(byte[] b, int off, int len, boolean ascii) {
        boolean nl = false;
        for (int i = off, end = off + len; i < end; i++) {
            if (b[i] == '\n') {
                nl = true;
                break;
            }
        }
        if (!nl && len <= 80) {
            emitText(b, off, len, ascii, false);
            return;
        }
        int[] cps = new String(b, off, len, StandardCharsets.UTF_8).codePoints().toArray();
        int lastNL = 0;
        for (int i = 0; i < cps.length; i++) {
            int ch = cps[i];
            if (ch == '\n' || i - lastNL > 80 && ch == ' ') {
                sameline = false;
                emitText(new String(cps, lastNL, i - lastNL));
                hIndent();
                lastNL = i + 1;
                while (lastNL < cps.length && cps[lastNL] == ' ') lastNL++;
            }
        }
        if (lastNL < cps.length) emitText(new String(cps, lastNL, cps.length - lastNL));
    }

    private void emitText(String s) {
        if (s.isEmpty()) return;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        emitText(b, 0, b.length, b.length == s.length(), false);
    }

    /** What the indenters do before text that is written as it stands, such as a CDATA section. */
    private void beforeText(boolean allWhite, byte[] b, int off, int len) {
        if (method == XML && indent) {
            flushPending();
            for (int i = off, end = off + len; i < end; i++) {
                int c = b[i];
                if ((c & 0xC0) == 0x80) continue;
                if (c == '\n') {
                    sameline = false;
                    line++;
                    column = 0;
                }
                column++;
            }
            afterStartTag = false;
            afterEndTag = false;
        } else if ((method == HTML || method == XHTML) && indent) {
            afterInline = false;
            afterEndElement = false;
        }
    }

    private void xIndent() {
        if (suppressedAt >= 0) {
            flushPending();
            return;
        }
        pending = null;
        int spaces = level * 3;
        if (line > 0) {
            spaces -= column;
            if (spaces <= 0) return;
        }
        whitespace(line == 0, spaces);
        sameline = false;
    }

    private void flushPending() {
        byte[] w = pending;
        if (w != null) {
            pending = null;
            emitText(w, 0, w.length, true, false);
        }
    }

    private void hIndent() {
        whitespace(true, depth * 3);
        sameline = false;
    }

    private void whitespace(boolean newline, int spaces) {
        open();
        closeStartTag();
        if (newline) out.ascii('\n');
        out.spaces(spaces);
    }

    // ----- the writer

    /** Starts the output: the byte order mark and the XML declaration. */
    private void open() {
        if (started) return;
        started = true;
        String enc = encodingName;
        if (method == HTML) {
            if (p.byteOrderMark() && enc.equalsIgnoreCase("UTF-8")) out.codePoint(0xFEFF);
            if (!html5) {
                String v = p.htmlVersion() != null ? p.htmlVersion() : p.version();
                if (v != null && !v.equals("4.0") && !v.equals("4.01")) {
                    throw XdmError.of("SESU0013", "the HTML version " + v + " is not supported");
                }
            }
            return;
        }
        if (p.byteOrderMark()
                && (enc.equalsIgnoreCase("UTF-8") || enc.equalsIgnoreCase("UTF-16LE") || enc.equalsIgnoreCase("UTF-16BE"))) {
            out.codePoint(0xFEFF);
        }
        if (method == TEXT) return;
        if (p.omitXmlDeclaration() != null && !p.omitXmlDeclaration()) {
            out.string("<?xml version=\"");
            out.string(version);
            out.string("\" encoding=\"");
            out.string(enc);
            out.ascii('"');
            if (p.standalone() != null) {
                out.string(" standalone=\"");
                out.string(p.standalone());
                out.ascii('"');
            }
            out.ascii('?');
            out.ascii('>');
        }
    }

    private void closeStartTag() {
        if (openStartTag) {
            out.ascii('>');
            openStartTag = false;
        }
    }

    /**
     * Works out the namespace declarations the element needs: those it was given that differ from what is in scope in
     * the output, and those its name and attributes need. They go on the scope stack from {@link #scopeTop}.
     */
    private void declare(Name n) {
        for (int i = 0; i < nsCount; i++) bind(nsPrefix[i], nsUri[i], false);
        bind(n.prefix, n.uri, true);
        for (int i = 0; i < attrCount; i++) {
            Name a = attrName[i];
            if (!a.prefix.isEmpty()) bind(a.prefix, a.uri, true);
        }
    }

    private void bind(String prefix, String uri, boolean need) {
        if (prefix.isEmpty()) {
            // no namespace with nothing declared: the common case of a document without namespaces
            if (scopeTop == 0 && uri.isEmpty()) return;
        } else if (prefix.equals("xml") || prefix.equals("xmlns")) {
            return;
        }
        String current = inScope(prefix);
        if (uri.equals(current == null ? "" : current)) {
            if (current != null || uri.isEmpty()) return;
        }
        if (uri.isEmpty() && current == null) return;
        if (uri.isEmpty() && !prefix.isEmpty() && !(undeclare && !need)) return;
        if (scopeTop == scopePrefix.length) {
            scopePrefix = Arrays.copyOf(scopePrefix, scopeTop * 2);
            scopeUri = Arrays.copyOf(scopeUri, scopeTop * 2);
        }
        scopePrefix[scopeTop] = prefix;
        scopeUri[scopeTop++] = uri;
    }

    /** The URI bound to {@code prefix} in the output, "" for an undeclared default; null when it is not bound. */
    private String inScope(String prefix) {
        for (int i = scopeTop - 1; i >= 0; i--) if (scopePrefix[i].equals(prefix)) return scopeUri[i];
        return prefix.isEmpty() ? "" : null;
    }

    private void emitStart(Name n, int mark) {
        if (!started) {
            open();
        } else if (wellFormed && depth == 0 && startedElement) {
            throw XdmError.of("SEPM0004", "with standalone or doctype-system given, the output must have one top-level element");
        }
        boolean first = !startedElement;
        startedElement = true;
        if (!out.unicode()) {
            int bad = out.unencodable(n.lexical);
            if (bad >= 0) throw unencodable("element name", bad);
        }
        if (first) doctype(n);
        closeStartTag();
        out.ascii('<');
        out.bytes(n.bytes, 0, n.bytes.length);
        if (wrapIndent >= 0) wrapIndent += n.lexical.length();
        // the declarations, sorted by prefix
        int count = scopeTop - mark;
        boolean isFirst = true;
        if (count > 0) {
            int[] order = new int[count];
            for (int i = 0; i < count; i++) order[i] = mark + i;
            if (count > 1) sortByPrefix(order);
            for (int i : order) {
                String pr = scopePrefix[i];
                if (!out.unicode() && !pr.isEmpty()) {
                    int bad = out.unencodable(pr);
                    if (bad >= 0) throw unencodable("namespace prefix", bad);
                }
                attributeSpace(isFirst);
                isFirst = false;
                out.string(pr.isEmpty() ? "xmlns" : "xmlns:" + pr);
                out.ascii('=');
                out.ascii('"');
                byte[] u = scopeUri[i].getBytes(StandardCharsets.UTF_8);
                escape(u, 0, u.length, true, true);
                out.ascii('"');
            }
        }
        boolean html = method == HTML && isHtmlElement(n);
        for (int i = 0; i < attrCount; i++) {
            Name a = attrName[i];
            if (!out.unicode()) {
                int bad = out.unencodable(a.lexical);
                if (bad >= 0) throw unencodable("attribute name", bad);
            }
            attributeSpace(isFirst);
            isFirst = false;
            out.bytes(a.bytes, 0, a.bytes.length);
            if (html && isBooleanAttribute(n, a, i)) continue;
            out.ascii('=');
            out.ascii('"');
            if (method == HTML && inScript > 0) {
                out.bytes(attrBuf[i], attrOff[i], attrLen[i]);
            } else {
                value(attrBuf[i], attrOff[i], attrLen[i], attrAscii[i], true, attrNoMap[i]);
            }
            out.ascii('"');
        }
        openStartTag = true;
        wrapIndent = -1;
        if (method == HTML) {
            if (isHtmlElement(n) && (n.lexical.equalsIgnoreCase("script") || n.lexical.equalsIgnoreCase("style"))) inScript = 0;
            inScript++;
        }
    }

    private void sortByPrefix(int[] order) {
        for (int i = 1; i < order.length; i++) {
            int x = order[i];
            int j = i - 1;
            while (j >= 0 && scopePrefix[order[j]].compareTo(scopePrefix[x]) > 0) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = x;
        }
    }

    private void attributeSpace(boolean first) {
        if (first || wrapIndent < 0) {
            out.ascii(' ');
        } else {
            out.ascii('\n');
            out.spaces(wrapIndent);
        }
    }

    private boolean isBooleanAttribute(Name e, Name a, int i) {
        String an = a.lexical;
        String v = new String(attrBuf[i], attrOff[i], attrLen[i], StandardCharsets.UTF_8);
        if (!an.equalsIgnoreCase(v)) return false;
        String al = an.toLowerCase(Locale.ROOT);
        return BOOLEAN.contains(e.lower() + "+" + al) || BOOLEAN.contains("*+" + al);
    }

    private boolean isHtmlElement(Name n) {
        return n.uri.isEmpty() || html5 && n.uri.equals(XHTML_NS);
    }

    private boolean isRecognizedXhtml(Name n) {
        return n.uri.equals(XHTML_NS) || html5 && n.uri.isEmpty() && HTML5_ELEMENTS.contains(n.lower());
    }

    private void doctype(Name n) {
        switch (method) {
            case XML -> {
                if (doctypeSystem != null) writeDoctype(n.lexical, doctypeSystem, doctypePublic, !indent);
            }
            case XHTML -> {
                if (html5 && doctypeSystem == null) {
                    if (isRecognizedXhtml(n) && n.lower().equals("html")) {
                        out.string("<!DOCTYPE ");
                        out.string(n.lexical);
                        out.ascii('>');
                    }
                } else if (doctypeSystem != null) {
                    writeDoctype(n.lexical, doctypeSystem, doctypePublic, !indent);
                }
            }
            case HTML -> {
                if (html5) {
                    if (doctypeSystem == null && doctypePublic == null) {
                        if (n.local.equalsIgnoreCase("html")) {
                            out.string("<!DOCTYPE HTML>");
                            if (indent) out.ascii('\n');
                        }
                    } else {
                        writeDoctype("html", doctypeSystem, doctypePublic, false);
                    }
                } else if (doctypeSystem != null || doctypePublic != null) {
                    writeDoctype("html", doctypeSystem, doctypePublic, false);
                }
            }
            default -> { }
        }
    }

    private void writeDoctype(String name, String system, String pub, boolean newlineFirst) {
        if (newlineFirst) out.ascii('\n');
        out.string("<!DOCTYPE ");
        out.string(name);
        out.ascii('\n');
        String quoted = system == null ? null : system.contains("\"") ? "'" + system + "'" : '"' + system + '"';
        if (system != null && pub == null) {
            out.string("  SYSTEM ");
            out.string(quoted);
        } else if (system == null && pub != null) {
            out.string("  PUBLIC \"");
            out.string(pub);
            out.ascii('"');
        } else if (pub != null) {
            out.string("  PUBLIC \"");
            out.string(pub);
            out.string("\" ");
            out.string(quoted);
        }
        out.ascii('>');
        out.ascii('\n');
    }

    private void emitEnd(Name n) {
        switch (method) {
            case HTML -> {
                inScript--;
                if (inScript == 0) inScript = -1_000_000;
                boolean html = isHtmlElement(n);
                if (html && (html5 ? HTML5_VOID : HTML4_VOID).contains(n.lexical.toLowerCase(Locale.ROOT))) {
                    closeStartTag();
                    return;
                }
                if (openStartTag) {
                    if (html) {
                        out.ascii('>');
                        endTag(n);
                    } else {
                        out.ascii('/');
                        out.ascii('>');
                    }
                    openStartTag = false;
                    return;
                }
                endTag(n);
            }
            case XHTML -> {
                if (openStartTag) {
                    openStartTag = false;
                    boolean empty = html5
                            ? isRecognizedXhtml(n) && XHTML5_VOID.contains(n.local)
                            : n.uri.equals(XHTML_NS) && XHTML1_VOID.contains(n.local);
                    if (empty) {
                        if (!html5) out.ascii(' ');
                        out.ascii('/');
                        out.ascii('>');
                    } else {
                        out.ascii('>');
                        endTag(n);
                    }
                    return;
                }
                endTag(n);
            }
            default -> {
                if (openStartTag) {
                    out.ascii('/');
                    out.ascii('>');
                    openStartTag = false;
                    return;
                }
                endTag(n);
            }
        }
    }

    private void endTag(Name n) {
        out.ascii('<');
        out.ascii('/');
        out.bytes(n.bytes, 0, n.bytes.length);
        out.ascii('>');
    }

    private void emitText(byte[] b, int off, int len, boolean ascii, boolean raw) {
        if (!started) {
            if (method == XHTML && html5 && isWhite(b, off, len)) return;
            open();
        }
        if (wellFormed && depth == 0 && !isWhite(b, off, len)) throw topLevelText();
        closeStartTag();
        if (raw || method == HTML && inScript > 0) {
            unescaped(b, off, len, ascii);
        } else {
            value(b, off, len, ascii, false, false);
        }
    }

    private static XdmError topLevelText() {
        return XdmError.of("SEPM0004", "with standalone or doctype-system given, the output must have no text outside the element");
    }

    // ----- escaping

    /** A text or attribute value: the character map, normalization, then escaping. */
    private void value(byte[] b, int off, int len, boolean ascii, boolean attr, boolean noMap) {
        if (len >= 64) run.charge(len >> 6);
        if (form == null || ascii) {
            escape(b, off, len, attr, noMap);
            return;
        }
        String s = new String(b, off, len, StandardCharsets.UTF_8);
        if (!hasMap || noMap) {
            byte[] n = Normalizer.normalize(s, form).getBytes(StandardCharsets.UTF_8);
            escape(n, 0, n.length, attr, noMap);
            return;
        }
        // mapped characters are written as their strings; the runs between them are normalized
        int from = 0;
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            int next = i + Character.charCount(c);
            String m = map.get(c);
            if (m != null) {
                if (i > from) {
                    byte[] n = Normalizer.normalize(s.substring(from, i), form).getBytes(StandardCharsets.UTF_8);
                    escape(n, 0, n.length, attr, true);
                }
                out.string(m);
                from = next;
            }
            i = next;
        }
        if (from < s.length()) {
            byte[] n = Normalizer.normalize(s.substring(from), form).getBytes(StandardCharsets.UTF_8);
            escape(n, 0, n.length, attr, true);
        }
    }

    /** Escapes {@code b} as text or as an attribute value of the method, copying runs that need nothing. */
    private void escape(byte[] b, int off, int len, boolean attr, boolean noMap) {
        byte[] table = attr ? IN_ATTR : IN_TEXT;
        boolean html = method == HTML;
        boolean map = hasMap && !noMap;
        boolean fast = fastUtf8 || noMap && out.unicode();
        int end = off + len;
        int start = off;
        int i = off;
        while (i < end) {
            int c = b[i] & 0xFF;
            if (c < 0x80) {
                if (table[c] == 0 && !(map && mappedAscii[c])) {
                    i++;
                    continue;
                }
                if (i > start) out.bytes(b, start, i - start);
                if (map && mappedAscii[c]) {
                    out.string(this.map.get(c));
                } else if (html) {
                    htmlAscii(c, attr, i + 1 < end && b[i + 1] == '{');
                } else {
                    xmlAscii(c, attr);
                }
                start = ++i;
                continue;
            }
            int n = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
            if (fast) {
                if (html ? c != 0xC2 && c < 0xF0 : c != 0xC2 && c != 0xE2) {
                    i += n;
                    continue;
                }
                if (!html && c == 0xE2 && !(b[i + 1] == (byte) 0x80 && b[i + 2] == (byte) 0xA8)) {
                    i += n;
                    continue;
                }
                if (c == 0xC2 && (b[i + 1] & 0xFF) > (html ? 0xA0 : 0x9F)) {
                    i += n;
                    continue;
                }
            }
            int cp = decode(b, i, n);
            String m = map ? this.map.get(cp) : null;
            boolean special;
            if (m != null) {
                special = true;
            } else if (html) {
                special = cp <= 0xA0 || cp > 0xFFFF || !out.canEncode(cp);
            } else {
                special = cp < 0xA0 || cp == 0x2028 || !out.canEncode(cp);
            }
            if (!special) {
                i += n;
                continue;
            }
            if (i > start) out.bytes(b, start, i - start);
            if (m != null) {
                out.string(m);
            } else if (html && cp < 0xA0) {
                if (!html5) throw XdmError.of("SERE0014", "the character " + cp + " is not allowed in HTML 4 output");
                out.hexRef(cp);
            } else if (html && cp == 0xA0) {
                out.ascii(NBSP);
            } else {
                out.hexRef(cp);
            }
            i += n;
            start = i;
        }
        if (end > start) out.bytes(b, start, end - start);
    }

    private void xmlAscii(int c, boolean attr) {
        switch (c) {
            case '<' -> out.ascii(LT);
            case '>' -> out.ascii(GT);
            case '&' -> out.ascii(AMP);
            case '"' -> out.ascii(QUOT);
            case '\n' -> out.ascii(NL);
            case '\r' -> out.ascii(CR);
            case '\t' -> out.ascii(TAB);
            default -> out.hexRef(c);
        }
    }

    private void htmlAscii(int c, boolean attr, boolean braceNext) {
        if (attr) {
            switch (c) {
                case '<' -> out.ascii('<');
                case '>' -> out.ascii(GT);
                case '&' -> {
                    if (braceNext) out.ascii('&'); else out.ascii(AMP);
                }
                case '"' -> out.ascii(QUOT);
                case '\n' -> out.ascii(NL);
                case '\t' -> out.ascii(TAB);
                case '\r' -> out.ascii(CR);
                default -> out.hexRef(c);
            }
            return;
        }
        switch (c) {
            case '<' -> out.ascii(LT);
            case '>' -> out.ascii(GT);
            case '&' -> out.ascii(AMP);
            case '\r' -> out.ascii(CR);
            default -> out.hexRef(c);
        }
    }

    /** Text written without escaping; a character the encoding lacks becomes a character reference. */
    private void unescaped(byte[] b, int off, int len, boolean ascii) {
        if (ascii || out.unicode()) {
            out.bytes(b, off, len);
            return;
        }
        int end = off + len;
        int start = off;
        for (int i = off; i < end; ) {
            int c = b[i] & 0xFF;
            if (c < 0x80) {
                i++;
                continue;
            }
            int n = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : 2;
            int cp = decode(b, i, n);
            if (out.canEncode(cp)) {
                i += n;
                continue;
            }
            if (i > start) out.bytes(b, start, i - start);
            out.hexRef(cp);
            i += n;
            start = i;
        }
        if (end > start) out.bytes(b, start, end - start);
    }

    /** The text method: the character map and normalization; a character the encoding lacks is an error. */
    private void plain(byte[] b, int off, int len, boolean ascii) {
        if (!started) open();
        if (len >= 64) run.charge(len >> 6);
        if (!hasMap && (form == null || ascii)) {
            if (!ascii && !out.unicode()) {
                int bad = out.unencodable(new String(b, off, len, StandardCharsets.UTF_8));
                if (bad >= 0) throw unencodable("text", bad);
            }
            out.bytes(b, off, len);
            return;
        }
        String s = new String(b, off, len, StandardCharsets.UTF_8);
        StringBuilder seg = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            String m = map.get(c);
            if (m != null) {
                plainSegment(seg);
                out.string(m);
            } else {
                seg.appendCodePoint(c);
            }
        }
        plainSegment(seg);
    }

    private void plainSegment(StringBuilder seg) {
        if (seg.isEmpty()) return;
        String s = form == null ? seg.toString() : Normalizer.normalize(seg, form);
        seg.setLength(0);
        int bad = out.unencodable(s);
        if (bad >= 0) throw unencodable("text", bad);
        out.string(s);
    }

    private static XdmError unencodable(String where, int c) {
        return XdmError.of("SERE0008", "a character in a " + where + " (U+" + Integer.toHexString(c).toUpperCase(Locale.ROOT)
                + ") is not available in the encoding");
    }

    // ----- helpers

    static int decode(byte[] b, int i, int n) {
        return switch (n) {
            case 2 -> (b[i] & 0x1F) << 6 | b[i + 1] & 0x3F;
            case 3 -> (b[i] & 0x0F) << 12 | (b[i + 1] & 0x3F) << 6 | b[i + 2] & 0x3F;
            default -> (b[i] & 0x07) << 18 | (b[i + 1] & 0x3F) << 12 | (b[i + 2] & 0x3F) << 6 | b[i + 3] & 0x3F;
        };
    }

    static boolean isWhite(byte[] b, int off, int len) {
        for (int i = off, end = off + len; i < end; i++) {
            byte c = b[i];
            if (c != ' ' && c != '\n' && c != '\t' && c != '\r') return false;
        }
        return true;
    }

    /** The UTF-16 length of UTF-8 bytes. */
    private static int chars(byte[] b, int off, int len) {
        int n = 0;
        for (int i = off, end = off + len; i < end; i++) {
            int c = b[i] & 0xFF;
            if ((c & 0xC0) != 0x80) n += c >= 0xF0 ? 2 : 1;
        }
        return n;
    }

    /** A growable byte array. */
    static final class ByteBuf {
        private byte[] b = new byte[64];
        private int n;

        void add(byte x) {
            if (n == b.length) b = Arrays.copyOf(b, n * 2);
            b[n++] = x;
        }

        void add(byte[] src, int off, int len) {
            if (n + len > b.length) b = Arrays.copyOf(b, Math.max(b.length * 2, n + len));
            System.arraycopy(src, off, b, n, len);
            n += len;
        }

        int size() { return n; }

        void clear() { n = 0; }

        byte[] toArray() { return Arrays.copyOf(b, n); }
    }
}
