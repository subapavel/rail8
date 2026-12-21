package dev.rail8.xslt.xdm;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.function.Supplier;

/**
 * What a large number costs the run or the compile that makes, compares, parses or writes it: fuel for the work and built
 * bytes for what it makes, both charged before the work. A number is sized by the digits of its plain form, so a decimal
 * held as a few digits and a large scale is as large as the zeros it stands for. Results of at most {@link #SMALL_BITS}
 * bits are not charged; numbers that fit a {@code long} never reach this class.
 *
 * <p>The account charged is the one bound with {@link #within} on the current thread: each run and each compile binds its
 * own. Outside any, nothing is charged.
 *
 * <p>Fuel is in units of roughly 10 ns, from upper bounds of the JDK's algorithms on words of 32 bits: linear work 1 unit
 * per 16 words, a product of {@code a} and {@code b} words {@code a·b/32}, a quotient of {@code q} words by {@code d} words
 * {@code q·d/8}, and the text of {@code w} words, either way, {@code w²/8}.
 */
public final class Charges {

    private Charges() { }

    /** The run's fuel and built bytes. */
    public interface Account {
        /** Charges {@code units} of fuel; throws the limit's error when the fuel is spent. */
        void charge(long units);

        /** Counts {@code bytes} built; throws the limit's error past the limit. */
        void chargeBuilt(long bytes);
    }

    private static final ScopedValue<Account> ACCOUNT = ScopedValue.newInstance();

    /** The largest result that is not charged, in bits. */
    public static final long SMALL_BITS = 256;

    /** {@code body}, with what numbers cost charged to {@code account}. */
    public static <R> R within(Account account, Supplier<R> body) { return ScopedValue.where(ACCOUNT, account).call(body::get); }

    /**
     * Charges {@code bytes} built, then {@code fuel} units, to the bound account: bytes only past {@link #SMALL_BITS} bits
     * of result, fuel only past the one unit its operator already paid.
     */
    public static void charge(long fuel, long resultBits) {
        if (fuel <= 1 && resultBits <= SMALL_BITS || !ACCOUNT.isBound()) return;
        Account a = ACCOUNT.get();
        if (resultBits > SMALL_BITS) a.chargeBuilt(bytes(resultBits));
        if (fuel > 1) a.charge(fuel - 1);
    }

    /** Charges writing or reading a number of {@code bits} as text of {@code chars} characters: its fuel and the string. */
    public static void text(long bits, long chars) {
        if (bits <= SMALL_BITS || !ACCOUNT.isBound()) return;
        Account a = ACCOUNT.get();
        a.chargeBuilt(40 + 2 * chars);
        a.charge(textFuel(bits));
    }

    /** The bytes of a number of {@code bits}. */
    static long bytes(long bits) { return 24 + (bits >> 3); }

    /** The 32-bit words of {@code bits}. */
    public static long words(long bits) { return (bits >> 5) + 1; }

    /** At least the bits of {@code digits} decimal digits, for a non-negative count. */
    public static long tenBits(long digits) { return digits * 3402 >> 10; }

    /** At most the decimal digits of a number of {@code bits}. */
    public static long digits(long bits) { return (bits * 1233 >> 12) + 1; }

    /** The bits of {@code v}'s magnitude. */
    public static long bits(BigInteger v) { return v.bitLength(); }

    /** The decimals of {@code ±Long.MAX_VALUE} unscaled and each scale from 0 to 18. */
    private static final BigDecimal[] LONG_MAX = new BigDecimal[19];
    private static final BigDecimal[] LONG_MIN = new BigDecimal[19];

    static {
        for (int s = 0; s < LONG_MAX.length; s++) {
            LONG_MAX[s] = BigDecimal.valueOf(Long.MAX_VALUE, s);
            LONG_MIN[s] = BigDecimal.valueOf(-Long.MAX_VALUE, s);
        }
    }

    /**
     * The bits of {@code d}'s unscaled value, or 63 when it fits a long and the scale is from 0 to 18: a comparison with a
     * long of the same scale tells that case apart in constant time and without making the unscaled value.
     */
    public static long bits(BigDecimal d) { return small(d) ? 63 : d.unscaledValue().bitLength(); }

    /** Whether {@code d}'s unscaled value fits a long and its scale is from 0 to 18. */
    private static boolean small(BigDecimal d) {
        int s = d.scale();
        return s >= 0 && s < LONG_MAX.length && (d.signum() >= 0 ? d.compareTo(LONG_MAX[s]) : LONG_MIN[s].compareTo(d)) <= 0;
    }

    /** The bits of {@code d}'s plain form: its unscaled value and the zeros its scale stands for, either side of the point. */
    public static long plainBits(BigDecimal d) { return bits(d) + tenBits(Math.abs((long) d.scale())); }

    /** Work linear in {@code bits}. */
    public static long linear(long bits) { return 1 + (words(bits) >> 4); }

    /** A product of numbers of {@code a} and {@code b} bits. */
    public static long product(long a, long b) { return 1 + words(a) * words(b) / 32; }

    /** A quotient of {@code q} bits by a divisor of {@code d} bits. */
    public static long quotient(long q, long d) { return 1 + words(q) * words(d) / 8; }

    /** A number of {@code bits} written as text, or read from it, or cut of its trailing zeros. */
    public static long textFuel(long bits) {
        long w = words(bits);
        return 1 + w * w / 8;
    }

    /** Scaling a number of {@code bits} by {@code 10^digits}: the power and the product. */
    public static long scaling(long bits, long digits) {
        long p = tenBits(digits);
        if (digits == 0 || bits + p <= SMALL_BITS) return 0;
        long w = words(p);
        return w * w / 32 + product(bits, p);
    }

    /**
     * Charges comparing {@code x} and {@code y}. When their scales differ, the JDK counts the digits of each, which takes
     * a power of ten as large as it, and then aligns their scales.
     */
    public static void compare(BigDecimal x, BigDecimal y) {
        if (x.signum() == 0 || y.signum() == 0) return;
        long bx = bits(x);
        long by = bits(y);
        long sx = x.scale();
        long sy = y.scale();
        if (bx + by <= SMALL_BITS && sx == sy) return;
        long fuel = linear(Math.max(bx, by));
        if (sx != sy) fuel += precision(bx) + precision(by);
        if (sx < sy) fuel += scaling(bx, sy - sx);
        if (sy < sx) fuel += scaling(by, sx - sy);
        charge(fuel, 0);
    }

    /** Counting the decimal digits of a number of {@code bits}. */
    private static long precision(long bits) { return bits > SMALL_BITS ? product(bits, bits) : 0; }

    /** {@code d} as the nearest double, charged: the JDK divides its unscaled value by a power of ten when it is near 1. */
    public static double toDouble(BigDecimal d) {
        long b = bits(d);
        if (b > SMALL_BITS) charge(product(b, b), 0);
        return d.doubleValue();
    }

    /** Charges cutting the trailing zeros of {@code d}, and making the whole number it stands for when its scale is small. */
    public static void strip(BigDecimal d) {
        long b = bits(d);
        if (b > SMALL_BITS) charge(textFuel(b), 0);
    }

    /** The whole part of {@code d}, its digits charged. */
    public static BigInteger whole(BigDecimal d) {
        if (!small(d)) {
            long b = bits(d);
            long scale = d.scale();
            charge(scaling(b, Math.abs(scale)) + quotient(b, tenBits(Math.max(scale, 0))), b + tenBits(Math.max(-scale, 0)));
        }
        return d.toBigInteger();
    }

    /** Charges work that writes, reads or rescales a number of {@code bits} up to {@code times} over. */
    public static void work(long bits, int times) {
        if (bits > SMALL_BITS) charge(times * textFuel(bits), 0);
    }

    /** The digits of {@code s[from, to)}, all ASCII digits, as an integer: the JDK's below a thousand digits, else by halves. */
    public static BigInteger parse(CharSequence s, int from, int to) {
        if (to - from > SMALL_BITS / 3) charge(textFuel(tenBits(to - from)), tenBits(to - from));
        return halves(s, from, to);
    }

    private static final int JDK_DIGITS = 1_000;

    private static BigInteger halves(CharSequence s, int from, int to) {
        if (to - from <= JDK_DIGITS) return new BigInteger(s.subSequence(from, to).toString());
        int low = (to - from) / 2;
        BigInteger high = halves(s, from, to - low);
        return high.multiply(BigInteger.TEN.pow(low)).add(halves(s, to - low, to));
    }
}
