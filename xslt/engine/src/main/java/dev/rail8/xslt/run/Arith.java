package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DecimalValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.DurationValue;
import dev.rail8.xslt.xdm.FloatValue;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.XdmError;
import dev.rail8.xslt.xpath.Op;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;

/**
 * The arithmetic operators on atomic values (XPath 3.1 §3.5, F&O §4, §8, §10): numbers promoted to the wider of their
 * types, durations, and dates and times with durations.
 */
public final class Arith {

    private Arith() { }

    /** The digits after the point a decimal division keeps at least. */
    private static final int DIVIDE_SCALE = 18;

    /** The value as a double. */
    static double toDouble(AtomicValue v) {
        return switch (v) {
            case DoubleValue d -> d.value();
            case FloatValue f -> f.value();
            case IntegerValue i -> i.isLong() ? (double) i.longValue() : i.bigValue().doubleValue();
            case DecimalValue d -> Charges.toDouble(d.value());
            default -> throw new IllegalArgumentException(v.type().toString());
        };
    }

    /** The exact value of an integer or a decimal. */
    static BigDecimal toDecimal(AtomicValue v) {
        return switch (v) {
            case IntegerValue i -> i.decimalValue();
            case DecimalValue d -> d.value();
            default -> throw new IllegalArgumentException(v.type().toString());
        };
    }

    /** 0 for an integer, 1 for a decimal, 2 for a float, 3 for a double. */
    private static int rank(AtomicValue v) {
        return switch (v) {
            case IntegerValue _ -> 0;
            case DecimalValue _ -> 1;
            case FloatValue _ -> 2;
            default -> 3;
        };
    }

    /**
     * {@code a op b} for one of {@code + - * div idiv mod}; an untyped operand is a double. A date or time without a
     * timezone is taken in {@code zone}, the implicit timezone in minutes, where it is compared with one.
     */
    public static AtomicValue apply(Op op, AtomicValue a, AtomicValue b, int zone, int at) {
        if (a instanceof IntegerValue x && b instanceof IntegerValue y) return integers(op, x, y, at);
        if (a.type() == BuiltInType.UNTYPED_ATOMIC) a = Casts.cast(a, BuiltInType.DOUBLE, null, at);
        if (b.type() == BuiltInType.UNTYPED_ATOMIC) b = Casts.cast(b, BuiltInType.DOUBLE, null, at);
        if (a.type().isNumeric() && b.type().isNumeric()) return numeric(op, a, b, at);
        try {
            return temporal(op, a, b, zone, at);
        } catch (ArithmeticException | IllegalArgumentException e) {
            throw Errors.dynamic("FODT0002", "the result of " + op.spelling() + " is out of range", at);
        }
    }

    /** {@code -v} or {@code +v}. */
    public static AtomicValue negate(AtomicValue v, boolean minus, int at) {
        if (v.type() == BuiltInType.UNTYPED_ATOMIC) v = Casts.cast(v, BuiltInType.DOUBLE, null, at);
        if (!v.type().isNumeric()) throw Errors.type("XPTY0004", "a sign applies to numbers, not to " + v.type(), at);
        if (!minus) return promoteNumber(v);
        return switch (v) {
            case IntegerValue i -> {
                if (i.isLong() && i.longValue() != Long.MIN_VALUE) yield IntegerValue.of(-i.longValue());
                BigInteger x = i.bigValue();
                Charges.charge(Charges.linear(x.bitLength()), x.bitLength());
                yield IntegerValue.of(x.negate());
            }
            case DecimalValue d -> DecimalValue.of(negate(d.value()));
            case FloatValue f -> FloatValue.of(-f.value());
            case DoubleValue d -> DoubleValue.of(-d.value());
            default -> throw new IllegalStateException();
        };
    }

    /** {@code -x}, its digits charged. */
    static BigDecimal negate(BigDecimal x) {
        long bits = Charges.plainBits(x);
        Charges.charge(Charges.linear(bits), bits);
        return x.negate();
    }

    /** A number as its primitive numeric type: a value of a type derived from integer as an integer. */
    static AtomicValue promoteNumber(AtomicValue v) {
        if (v instanceof IntegerValue i && i.type() != BuiltInType.INTEGER) return i.isLong() ? IntegerValue.of(i.longValue()) : IntegerValue.of(i.bigValue());
        return v;
    }

    private static AtomicValue numeric(Op op, AtomicValue a, AtomicValue b, int at) {
        int r = Math.max(rank(a), rank(b));
        if (r == 0) return integers(op, (IntegerValue) a, (IntegerValue) b, at);
        if (r == 1) return decimals(op, toDecimal(a), toDecimal(b), at);
        if (r == 2) {
            float x = (float) toDouble(a);
            float y = (float) toDouble(b);
            return switch (op) {
                case PLUS -> FloatValue.of(x + y);
                case MINUS -> FloatValue.of(x - y);
                case MULTIPLY -> FloatValue.of(x * y);
                case DIV -> FloatValue.of(x / y);
                case MOD -> FloatValue.of(x % y);
                default -> idivFloating(x, y, at);
            };
        }
        double x = toDouble(a);
        double y = toDouble(b);
        return switch (op) {
            case PLUS -> DoubleValue.of(x + y);
            case MINUS -> DoubleValue.of(x - y);
            case MULTIPLY -> DoubleValue.of(x * y);
            case DIV -> DoubleValue.of(x / y);
            case MOD -> DoubleValue.of(x % y);
            default -> idivFloating(x, y, at);
        };
    }

    private static IntegerValue idivFloating(double x, double y, int at) {
        if (y == 0) throw Errors.dynamic("FOAR0001", "integer division by zero", at);
        if (Double.isNaN(x) || Double.isNaN(y) || Double.isInfinite(x)) {
            throw Errors.dynamic("FOAR0002", "integer division of NaN or infinity", at);
        }
        double q = x / y;
        if (Double.isInfinite(q)) throw Errors.dynamic("FOAR0002", "integer division overflows", at);
        q = q < 0 ? Math.ceil(q) : Math.floor(q);
        if (Math.abs(q) < 0x1p62) return IntegerValue.of((long) q);
        return IntegerValue.of(new BigDecimal(q).toBigInteger());
    }

    private static AtomicValue integers(Op op, IntegerValue a, IntegerValue b, int at) {
        if (a.isLong() && b.isLong()) {
            long x = a.longValue();
            long y = b.longValue();
            try {
                switch (op) {
                    case PLUS: return IntegerValue.of(Math.addExact(x, y));
                    case MINUS: return IntegerValue.of(Math.subtractExact(x, y));
                    case MULTIPLY: return IntegerValue.of(Math.multiplyExact(x, y));
                    case IDIV:
                        if (y == 0) throw Errors.dynamic("FOAR0001", "integer division by zero", at);
                        if (x != Long.MIN_VALUE || y != -1) return IntegerValue.of(x / y);
                        break;
                    case MOD:
                        if (y == 0) throw Errors.dynamic("FOAR0001", "modulus by zero", at);
                        return IntegerValue.of(y == -1 ? 0 : x % y);
                    default:
                        break;
                }
            } catch (ArithmeticException overflow) {
                // computed below on big integers
            }
        }
        BigInteger x = a.bigValue();
        BigInteger y = b.bigValue();
        long bx = x.bitLength();
        long by = y.bitLength();
        return switch (op) {
            case PLUS, MINUS -> {
                long bits = Math.max(bx, by) + 1;
                Charges.charge(Charges.linear(bits), bits);
                yield IntegerValue.of(op == Op.PLUS ? x.add(y) : x.subtract(y));
            }
            case MULTIPLY -> {
                Charges.charge(Charges.product(bx, by), bx + by);
                yield IntegerValue.of(x.multiply(y));
            }
            case DIV -> decimals(op, new BigDecimal(x), new BigDecimal(y), at);
            case IDIV -> {
                if (y.signum() == 0) throw Errors.dynamic("FOAR0001", "integer division by zero", at);
                long q = Math.max(bx - by + 1, 1);
                Charges.charge(Charges.quotient(q, by), q);
                yield IntegerValue.of(x.divide(y));
            }
            default -> {
                if (y.signum() == 0) throw Errors.dynamic("FOAR0001", "modulus by zero", at);
                Charges.charge(Charges.quotient(Math.max(bx - by + 1, 1), by), by);
                yield IntegerValue.of(x.remainder(y));
            }
        };
    }

    private static AtomicValue decimals(Op op, BigDecimal x, BigDecimal y, int at) {
        return switch (op) {
            case PLUS -> DecimalValue.of(add(x, y, false));
            case MINUS -> DecimalValue.of(add(x, y, true));
            case MULTIPLY -> {
                long bx = Charges.bits(x);
                long by = Charges.bits(y);
                Charges.charge(Charges.product(bx, by), bx + by + Charges.tenBits(Math.abs((long) x.scale() + y.scale())));
                yield DecimalValue.of(x.multiply(y));
            }
            case DIV -> DecimalValue.of(divide(x, y, at));
            case IDIV -> {
                if (y.signum() == 0) throw Errors.dynamic("FOAR0001", "integer division by zero", at);
                integral(x, y, false);
                yield IntegerValue.of(Charges.whole(x.divideToIntegralValue(y)));
            }
            default -> {
                if (y.signum() == 0) throw Errors.dynamic("FOAR0001", "modulus by zero", at);
                integral(x, y, true);
                yield DecimalValue.of(x.remainder(y));
            }
        };
    }

    /** {@code x + y}, or {@code x - y} when {@code minus}: the operands aligned to the larger scale, its digits charged. */
    private static BigDecimal add(BigDecimal x, BigDecimal y, boolean minus) {
        long bx = Charges.bits(x);
        long by = Charges.bits(y);
        long sx = x.scale();
        long sy = y.scale();
        long s = Math.max(sx, sy);
        long bits = Math.max(bx + Charges.tenBits(s - sx), by + Charges.tenBits(s - sy)) + 1;
        Charges.charge(Charges.linear(bits) + Charges.scaling(bx, s - sx) + Charges.scaling(by, s - sy),
                bits + Charges.tenBits(Math.abs(s)));
        return minus ? x.subtract(y) : x.add(y);
    }

    /**
     * Charges the whole quotient of {@code x} by {@code y}, and the remainder after it when {@code remainder}: the JDK
     * divides to as many digits as both operands and the difference of their scales hold, then cuts the fraction.
     */
    private static void integral(BigDecimal x, BigDecimal y, boolean remainder) {
        long bx = Charges.bits(x);
        long by = Charges.bits(y);
        long shift = Math.abs((long) x.scale() - y.scale());
        long q = bx + 4 * by + Charges.tenBits(shift) + 8;
        if (q <= Charges.SMALL_BITS) return;
        long fuel = Charges.scaling(bx, Charges.digits(q)) + Charges.quotient(q, by) + Charges.textFuel(q);
        if (remainder) fuel += Charges.product(q, by) + Charges.linear(q);
        Charges.charge(fuel, q + by);
    }

    /**
     * {@code x div y} of decimals: at least 18 digits after the point, the last rounded to the nearest and a half towards
     * zero; FOAR0001 for a zero divisor.
     */
    static BigDecimal divide(BigDecimal x, BigDecimal y, int at) {
        if (y.signum() == 0) throw Errors.dynamic("FOAR0001", "decimal division by zero", at);
        int scale = Math.max(DIVIDE_SCALE, Math.max(x.scale(), y.scale()));
        long bx = Charges.bits(x);
        long by = Charges.bits(y);
        long shift = (long) scale - x.scale() + y.scale();
        long dividend = bx + Charges.tenBits(Math.max(shift, 0));
        long divisor = by + Charges.tenBits(Math.max(-shift, 0));
        long quotient = Math.max(dividend - divisor + 2, 1);
        if (dividend > Charges.SMALL_BITS || divisor > Charges.SMALL_BITS) {
            Charges.charge(Charges.scaling(bx, Math.max(shift, 0)) + Charges.scaling(by, Math.max(-shift, 0))
                    + Charges.quotient(quotient, divisor) + Charges.textFuel(quotient),
                    Math.max(quotient + Charges.tenBits(scale), Math.max(dividend, divisor)));
        }
        BigDecimal q = x.divide(y, scale, RoundingMode.HALF_DOWN);
        return q.signum() == 0 ? BigDecimal.ZERO : q.stripTrailingZeros();
    }

    // ----- durations, dates and times

    private static boolean ym(AtomicValue v) {
        BuiltInType t = v.type();
        return t == BuiltInType.YEAR_MONTH_DURATION || t.derivesFrom(BuiltInType.YEAR_MONTH_DURATION);
    }

    private static boolean dt(AtomicValue v) {
        BuiltInType t = v.type();
        return t == BuiltInType.DAY_TIME_DURATION || t.derivesFrom(BuiltInType.DAY_TIME_DURATION);
    }

    private static AtomicValue temporal(Op op, AtomicValue a, AtomicValue b, int zone, int at) {
        if (a instanceof DurationValue x && b instanceof DurationValue y) {
            if (ym(x) && ym(y)) {
                return switch (op) {
                    case PLUS -> months(Math.addExact(x.months(), y.months()));
                    case MINUS -> months(Math.subtractExact(x.months(), y.months()));
                    case DIV -> {
                        if (y.months() == 0) throw Errors.dynamic("FOAR0001", "division by a zero duration", at);
                        yield DecimalValue.of(ratio(BigDecimal.valueOf(x.months()), BigDecimal.valueOf(y.months())));
                    }
                    default -> throw undefined(op, a, b, at);
                };
            }
            if (dt(x) && dt(y)) {
                return switch (op) {
                    case PLUS -> seconds(seconds(x).add(seconds(y)));
                    case MINUS -> seconds(seconds(x).subtract(seconds(y)));
                    case DIV -> {
                        if (seconds(y).signum() == 0) throw Errors.dynamic("FOAR0001", "division by a zero duration", at);
                        yield DecimalValue.of(ratio(seconds(x), seconds(y)));
                    }
                    default -> throw undefined(op, a, b, at);
                };
            }
            throw undefined(op, a, b, at);
        }
        if (a instanceof DurationValue x && b.type().isNumeric() && (op == Op.MULTIPLY || op == Op.DIV) && (ym(x) || dt(x))) {
            return scale(x, b, op == Op.DIV, at);
        }
        if (b instanceof DurationValue y && a.type().isNumeric() && op == Op.MULTIPLY && (ym(y) || dt(y))) {
            return scale(y, a, false, at);
        }
        if (a instanceof DateTimeValue x && b instanceof DateTimeValue y && op == Op.MINUS && x.type().primitive() == y.type().primitive()) {
            BuiltInType p = x.type().primitive();
            if (p == BuiltInType.DATE_TIME || p == BuiltInType.DATE || p == BuiltInType.TIME) return difference(x, y, zone);
        }
        if (a instanceof DateTimeValue x && b instanceof DurationValue y && (op == Op.PLUS || op == Op.MINUS)) {
            return shift(x, y, op == Op.MINUS, a, b, op, at);
        }
        if (a instanceof DurationValue y && b instanceof DateTimeValue x && op == Op.PLUS) {
            return shift(x, y, false, a, b, op, at);
        }
        throw undefined(op, a, b, at);
    }

    private static XdmError undefined(Op op, AtomicValue a, AtomicValue b, int at) {
        return Errors.type("XPTY0004", "the operator " + op.spelling() + " is not defined for " + a.type() + " and " + b.type(), at);
    }

    /** {@code x div y} of the lengths of two durations: 20 digits after the point, rounded half to even. */
    private static BigDecimal ratio(BigDecimal x, BigDecimal y) {
        BigDecimal q = x.divide(y, 20, RoundingMode.HALF_EVEN);
        return q.signum() == 0 ? BigDecimal.ZERO : q.stripTrailingZeros();
    }

    private static DurationValue months(long m) { return DurationValue.of(m, 0, 0, BuiltInType.YEAR_MONTH_DURATION); }

    private static BigDecimal seconds(DurationValue d) {
        return d.nanos() == 0 ? BigDecimal.valueOf(d.seconds()) : BigDecimal.valueOf(d.seconds()).add(BigDecimal.valueOf(d.nanos(), 9));
    }

    /** A day-time duration of {@code s} seconds, to the nanosecond: a smaller part is cut off, toward zero. */
    static DurationValue seconds(BigDecimal s) {
        BigInteger[] qr = s.setScale(9, RoundingMode.DOWN).unscaledValue().divideAndRemainder(BigInteger.valueOf(1_000_000_000));
        return DurationValue.of(0, qr[0].longValueExact(), qr[1].intValue(), BuiltInType.DAY_TIME_DURATION);
    }

    private static DurationValue scale(DurationValue d, AtomicValue n, boolean divide, int at) {
        double f = toDouble(n);
        if (Double.isNaN(f)) throw Errors.dynamic("FOCA0005", "a duration cannot be multiplied or divided by NaN", at);
        if (divide && f == 0) throw Errors.dynamic("FODT0002", "a duration divided by zero", at);
        if (Double.isInfinite(f)) {
            if (divide) return ym(d) ? months(0) : DurationValue.of(0, 0, 0, BuiltInType.DAY_TIME_DURATION);
            throw Errors.dynamic("FODT0002", "a duration multiplied by infinity", at);
        }
        BigDecimal factor = n instanceof DoubleValue || n instanceof FloatValue ? new BigDecimal(Double.toString(f)) : toDecimal(n);
        Charges.work(Charges.plainBits(factor) + 128, 1);
        if (ym(d)) {
            BigDecimal m = BigDecimal.valueOf(d.months());
            BigDecimal r = divide ? m.divide(factor, 20, RoundingMode.HALF_EVEN) : m.multiply(factor);
            return months(r.add(new BigDecimal("0.5")).setScale(0, RoundingMode.FLOOR).longValueExact());
        }
        BigDecimal s = seconds(d);
        return seconds(divide ? s.divide(factor, 9, RoundingMode.DOWN) : s.multiply(factor));
    }

    /** {@code x - y} for two dates, dateTimes or times, a value without a timezone taken in the implicit one. */
    private static DurationValue difference(DateTimeValue x, DateTimeValue y, int zone) {
        long sx = x.epochSeconds() - (x.hasTimezone() || !y.hasTimezone() ? 0 : Values.zoneSeconds(zone));
        long sy = y.epochSeconds() - (y.hasTimezone() || !x.hasTimezone() ? 0 : Values.zoneSeconds(zone));
        long s = sx - sy;
        int n = x.nano() - y.nano();
        // the seconds and the nanoseconds of a duration have one sign
        if (s > 0 && n < 0) {
            s--;
            n += 1_000_000_000;
        } else if (s < 0 && n > 0) {
            s++;
            n -= 1_000_000_000;
        }
        return DurationValue.of(0, s, n, BuiltInType.DAY_TIME_DURATION);
    }

    /** {@code x + y}, or {@code x - y} when {@code minus}. */
    private static DateTimeValue shift(DateTimeValue x, DurationValue y, boolean minus, AtomicValue a, AtomicValue b, Op op, int at) {
        BuiltInType p = x.type().primitive();
        if (ym(y)) {
            if (p != BuiltInType.DATE_TIME && p != BuiltInType.DATE) throw undefined(op, a, b, at);
            long m = (long) x.year() * 12 + (x.month() - 1) + (minus ? -y.months() : y.months());
            long year = Math.floorDiv(m, 12);
            int month = Math.floorMod(m, 12) + 1;
            if (year > Integer.MAX_VALUE || year < Integer.MIN_VALUE) throw Errors.dynamic("FODT0001", "the date is out of range", at);
            int day = Math.min(x.day(), DateTimeValue.daysIn((int) year, month));
            return DateTimeValue.of(p, (int) year, month, day, x.hour(), x.minute(), x.second(), x.nano(), x.timezone());
        }
        if (!dt(y) || p != BuiltInType.DATE_TIME && p != BuiltInType.DATE && p != BuiltInType.TIME) throw undefined(op, a, b, at);
        long secs = minus ? -y.seconds() : y.seconds();
        long nanos = (long) x.nano() + (minus ? -y.nanos() : y.nanos());
        secs += Math.floorDiv(nanos, 1_000_000_000L);
        int nano = (int) Math.floorMod(nanos, 1_000_000_000L);
        long local = DateTimeValue.daysFromCivil(x.year(), x.month(), x.day()) * 86_400L + x.hour() * 3_600L + x.minute() * 60L + x.second();
        long t = Math.addExact(local, secs);
        if (p == BuiltInType.TIME) {
            long s = Math.floorMod(t, 86_400L);
            return DateTimeValue.of(p, 1972, 12, 31, (int) (s / 3600), (int) (s / 60 % 60), (int) (s % 60), nano, x.timezone());
        }
        long days = Math.floorDiv(t, 86_400L);
        long s = Math.floorMod(t, 86_400L);
        int[] ymd = DateTimeValue.civilFromDays(days);
        if (p == BuiltInType.DATE) return DateTimeValue.of(p, ymd[0], ymd[1], ymd[2], 0, 0, 0, 0, x.timezone());
        return DateTimeValue.of(p, ymd[0], ymd[1], ymd[2], (int) (s / 3600), (int) (s / 60 % 60), (int) (s % 60), nano, x.timezone());
    }
}
