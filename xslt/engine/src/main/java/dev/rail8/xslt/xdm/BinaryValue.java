package dev.rail8.xslt.xdm;

import java.util.Arrays;
import java.util.Base64;

/** An {@code xs:hexBinary} or {@code xs:base64Binary}: a sequence of octets. */
public final class BinaryValue extends AtomicValue {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final String B04 = "AQgw";
    private static final String B16 = "AEIMQUYcgkosw048";

    private final byte[] bytes;
    private final BuiltInType type;

    private BinaryValue(byte[] bytes, BuiltInType type) {
        this.bytes = bytes;
        this.type = type;
    }

    /** A value of {@code type}, {@code xs:hexBinary} or {@code xs:base64Binary}, holding a copy of {@code bytes}. */
    public static BinaryValue of(byte[] bytes, BuiltInType type) {
        if (type != BuiltInType.HEX_BINARY && type != BuiltInType.BASE64_BINARY) throw new IllegalArgumentException(type.toString());
        return new BinaryValue(bytes.clone(), type);
    }

    /** The lexical form of {@code type}, around whitespace; FORG0001 otherwise. */
    static BinaryValue parse(BuiltInType type, String lexical) {
        String s = XmlChars.collapse(lexical);
        return type == BuiltInType.HEX_BINARY ? hex(s, lexical) : base64(s, lexical);
    }

    private static BinaryValue hex(String s, String lexical) {
        if (s.length() % 2 != 0) throw invalid(BuiltInType.HEX_BINARY, lexical);
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0 || s.charAt(2 * i) > 'f' || s.charAt(2 * i + 1) > 'f') throw invalid(BuiltInType.HEX_BINARY, lexical);
            out[i] = (byte) (hi << 4 | lo);
        }
        return new BinaryValue(out, BuiltInType.HEX_BINARY);
    }

    /** XSD's base64: groups of four characters, single spaces allowed between them, padding only as the last group allows. */
    private static BinaryValue base64(String s, String lexical) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ') {
                if (i == 0 || s.charAt(i - 1) == ' ') throw invalid(BuiltInType.BASE64_BINARY, lexical);
                continue;
            }
            boolean letter = c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '+' || c == '/';
            if (!letter && c != '=') throw invalid(BuiltInType.BASE64_BINARY, lexical);
            b.append(c);
        }
        int n = b.length();
        if (n % 4 != 0) throw invalid(BuiltInType.BASE64_BINARY, lexical);
        int pad = n > 0 && b.charAt(n - 1) == '=' ? n > 1 && b.charAt(n - 2) == '=' ? 2 : 1 : 0;
        for (int i = 0; i < n - pad; i++) if (b.charAt(i) == '=') throw invalid(BuiltInType.BASE64_BINARY, lexical);
        if (pad == 2 && B04.indexOf(b.charAt(n - 3)) < 0 || pad == 1 && B16.indexOf(b.charAt(n - 2)) < 0) {
            throw invalid(BuiltInType.BASE64_BINARY, lexical);
        }
        // the single space between "=" and "=" that XSD allows was removed with the others
        return new BinaryValue(Base64.getDecoder().decode(b.toString()), BuiltInType.BASE64_BINARY);
    }

    /** A copy of the octets. */
    public byte[] bytes() { return bytes.clone(); }

    public int length() { return bytes.length; }

    @Override
    public BuiltInType type() { return type; }

    /** Upper-case hex digits, or base64 with no whitespace. */
    @Override
    public String stringValue() {
        if (type == BuiltInType.BASE64_BINARY) return Base64.getEncoder().encodeToString(bytes);
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[2 * i] = HEX[(bytes[i] >> 4) & 0xF];
            out[2 * i + 1] = HEX[bytes[i] & 0xF];
        }
        return new String(out);
    }

    @Override
    public boolean sameKey(AtomicValue other) {
        return other instanceof BinaryValue b && type == b.type && Arrays.equals(bytes, b.bytes);
    }

    @Override
    public int keyHash() { return Arrays.hashCode(bytes) * 31 + type.ordinal(); }
}
