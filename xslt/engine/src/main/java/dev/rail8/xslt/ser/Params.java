package dev.rail8.xslt.ser;

import dev.rail8.xslt.xdm.QName;

import java.util.Map;
import java.util.Set;

/**
 * The serialization parameters of Serialization 3.1, immutable. A parameter that is absent is null where the spec gives
 * it no value of its own: then the method's default applies ({@code indent}), the content decides ({@code method}), or
 * it is not written ({@code doctype-system}, {@code media-type}, {@code item-separator}, {@code html-version},
 * {@code version}). {@link #DEFAULTS} are the defaults of {@code fn:serialize}.
 *
 * @param method               xml, xhtml, html, text, json or adaptive; null to choose by the first element
 * @param allowDuplicateNames  json: a key may repeat
 * @param byteOrderMark        a byte order mark starts the output, for the UTF encodings that have one
 * @param cdataSectionElements the elements whose text children are written as CDATA sections
 * @param doctypePublic        the public identifier of the document type declaration
 * @param doctypeSystem        the system identifier of the document type declaration
 * @param encoding             the encoding's name as given
 * @param escapeUriAttributes  html and xhtml: URI attributes are %-escaped
 * @param htmlVersion          the HTML version as a decimal, "5.0", "4.01"
 * @param includeContentType   html and xhtml: a meta element names the media type and encoding
 * @param indent               whether the output is indented
 * @param itemSeparator        the string between items of the sequence
 * @param jsonNodeOutputMethod json: the method for nodes
 * @param mediaType            the media type
 * @param normalizationForm    NFC, NFD, NFKC, NFKD, fully-normalized or none
 * @param omitXmlDeclaration   whether the XML declaration is left out; null when not given, which writes none
 *                             but lets an indented document start on a new line
 * @param standalone           "yes", "no", or null for omit
 * @param suppressIndentation  the elements whose content is not indented
 * @param undeclarePrefixes    XML 1.1: a prefix no longer in scope is undeclared
 * @param characterMap         code point to the string written for it unescaped
 * @param version              the XML or HTML version
 */
public record Params(String method, boolean allowDuplicateNames, boolean byteOrderMark, Set<QName> cdataSectionElements,
                     String doctypePublic, String doctypeSystem, String encoding, boolean escapeUriAttributes,
                     String htmlVersion, boolean includeContentType, Boolean indent, String itemSeparator,
                     String jsonNodeOutputMethod, String mediaType, String normalizationForm, Boolean omitXmlDeclaration,
                     String standalone, Set<QName> suppressIndentation, boolean undeclarePrefixes,
                     Map<Integer, String> characterMap, String version) {

    /** The defaults of {@code fn:serialize}. */
    public static final Params DEFAULTS = new Params("xml", false, false, Set.of(), null, null, "UTF-8", true, null,
            true, false, null, "xml", null, "none", null, null, Set.of(), false, Map.of(), null);

    public Params {
        cdataSectionElements = Set.copyOf(cdataSectionElements);
        suppressIndentation = Set.copyOf(suppressIndentation);
        characterMap = Map.copyOf(characterMap);
    }

    /** These parameters, with {@code name} set to {@code value}; names and values as {@link Builder#set} takes them. */
    public Params with(String name, Object value) {
        Builder b = new Builder(this);
        b.set(name, value);
        return b.build();
    }

    /** Builds parameters one at a time from a start. */
    public static final class Builder {
        private String method;
        private boolean allowDuplicateNames;
        private boolean byteOrderMark;
        private Set<QName> cdata;
        private String doctypePublic;
        private String doctypeSystem;
        private String encoding;
        private boolean escapeUriAttributes;
        private String htmlVersion;
        private boolean includeContentType;
        private Boolean indent;
        private String itemSeparator;
        private String jsonNodeOutputMethod;
        private String mediaType;
        private String normalizationForm;
        private Boolean omitXmlDeclaration;
        private String standalone;
        private Set<QName> suppress;
        private boolean undeclarePrefixes;
        private Map<Integer, String> characterMap;
        private String version;

        public Builder(Params p) {
            method = p.method;
            allowDuplicateNames = p.allowDuplicateNames;
            byteOrderMark = p.byteOrderMark;
            cdata = p.cdataSectionElements;
            doctypePublic = p.doctypePublic;
            doctypeSystem = p.doctypeSystem;
            encoding = p.encoding;
            escapeUriAttributes = p.escapeUriAttributes;
            htmlVersion = p.htmlVersion;
            includeContentType = p.includeContentType;
            indent = p.indent;
            itemSeparator = p.itemSeparator;
            jsonNodeOutputMethod = p.jsonNodeOutputMethod;
            mediaType = p.mediaType;
            normalizationForm = p.normalizationForm;
            omitXmlDeclaration = p.omitXmlDeclaration;
            standalone = p.standalone;
            suppress = p.suppressIndentation;
            undeclarePrefixes = p.undeclarePrefixes;
            characterMap = p.characterMap;
            version = p.version;
        }

        /**
         * Sets the parameter of local name {@code name}: a {@code Boolean} for the yes-no parameters, a {@code String}
         * for the others, a {@code Set<QName>} for the lists of names, a {@code Map<Integer, String>} for
         * {@code use-character-maps}; null for absent where absent has a meaning.
         */
        @SuppressWarnings("unchecked")
        public Builder set(String name, Object value) {
            switch (name) {
                case "method" -> method = (String) value;
                case "allow-duplicate-names" -> allowDuplicateNames = (Boolean) value;
                case "byte-order-mark" -> byteOrderMark = (Boolean) value;
                case "cdata-section-elements" -> cdata = (Set<QName>) value;
                case "doctype-public" -> doctypePublic = (String) value;
                case "doctype-system" -> doctypeSystem = (String) value;
                case "encoding" -> encoding = (String) value;
                case "escape-uri-attributes" -> escapeUriAttributes = (Boolean) value;
                case "html-version" -> htmlVersion = (String) value;
                case "include-content-type" -> includeContentType = (Boolean) value;
                case "indent" -> indent = (Boolean) value;
                case "item-separator" -> itemSeparator = (String) value;
                case "json-node-output-method" -> jsonNodeOutputMethod = (String) value;
                case "media-type" -> mediaType = (String) value;
                case "normalization-form" -> normalizationForm = (String) value;
                case "omit-xml-declaration" -> omitXmlDeclaration = (Boolean) value;
                case "standalone" -> standalone = (String) value;
                case "suppress-indentation" -> suppress = (Set<QName>) value;
                case "undeclare-prefixes" -> undeclarePrefixes = (Boolean) value;
                case "use-character-maps" -> characterMap = (Map<Integer, String>) value;
                case "version" -> version = (String) value;
                default -> throw new IllegalArgumentException("no serialization parameter " + name);
            }
            return this;
        }

        public Params build() {
            return new Params(method, allowDuplicateNames, byteOrderMark, cdata, doctypePublic, doctypeSystem, encoding,
                    escapeUriAttributes, htmlVersion, includeContentType, indent, itemSeparator, jsonNodeOutputMethod,
                    mediaType, normalizationForm, omitXmlDeclaration, standalone, suppress, undeclarePrefixes,
                    characterMap, version);
        }
    }
}
