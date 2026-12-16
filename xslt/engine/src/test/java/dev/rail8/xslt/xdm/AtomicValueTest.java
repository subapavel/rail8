package dev.rail8.xslt.xdm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class AtomicValueTest {

    private static AtomicValue parse(String type, String lexical) {
        return AtomicValue.parse(BuiltInType.named(type), lexical, p -> p.equals("p") ? "urn:p" : null);
    }

    @ParameterizedTest(name = "{0} {1} is {2}")
    @CsvSource(delimiter = '|', value = {
            "string | ' a  b ' | ' a  b '",
            "normalizedString | 'a\tb' | a b",
            "token | '  a   b  ' | a b",
            "token | 'a b ' | a b",
            "language | en-GB | en-GB",
            "NCName | ' x ' | x",
            "boolean | 1 | true",
            "boolean | ' false ' | false",
            "integer | +007 | 7",
            "integer | -0 | 0",
            "integer | 123456789012345678901234567890 | 123456789012345678901234567890",
            "unsignedByte | 255 | 255",
            "decimal | 001.500 | 1.5",
            "decimal | -0.0 | 0",
            "decimal | 5. | 5",
            "decimal | .5 | 0.5",
            "double | 1e0 | 1",
            "double | 1.5E7 | 1.5E7",
            "double | 100000 | 100000",
            "double | 1000000 | 1.0E6",
            "double | 0.000001 | 0.000001",
            "double | 0.0000001 | 1.0E-7",
            "double | -0 | -0",
            "double | INF | INF",
            "double | +INF | INF",
            "double | NaN | NaN",
            "float | 0.1 | 0.1",
            "float | 3.4028235E38 | 3.4028235E38",
            "duration | P1Y14M | P2Y2M",
            "duration | PT36H | P1DT12H",
            "duration | -PT0.50S | -PT0.5S",
            "duration | P0D | PT0S",
            "yearMonthDuration | P0Y | P0M",
            "dayTimeDuration | PT90M | PT1H30M",
            "dateTime | 2024-02-29T24:00:00Z | 2024-03-01T00:00:00Z",
            "dateTime | 2024-01-01T10:00:00.5000+01:00 | 2024-01-01T10:00:00.5+01:00",
            "dateTime | -0001-01-01T00:00:00-00:00 | -0001-01-01T00:00:00Z",
            "dateTimeStamp | 2024-01-01T00:00:00+14:00 | 2024-01-01T00:00:00+14:00",
            "date | 2000-02-29 | 2000-02-29",
            "time | 23:59:59.999 | 23:59:59.999",
            "time | 24:00:00 | 00:00:00",
            "gYearMonth | 12024-07 | 12024-07",
            "gYear | 0000 | 0000",
            "gMonthDay | --02-29 | --02-29",
            "gDay | ---31Z | ---31Z",
            "gMonth | --12 | --12",
            "hexBinary | 0fA1 | 0FA1",
            "base64Binary | ' AQID ' | AQID",
            "base64Binary | 'AQ = =' | AQ==",
            "anyURI | ' http://a/b c ' | http://a/b c",
            "QName | p:a | p:a",
            "untypedAtomic | ' x ' | ' x '",
    })
    void lexicalToCanonical(String type, String lexical, String canonical) {
        AtomicValue v = parse(type, lexical);
        assertThat(v.stringValue()).isEqualTo(canonical);
        assertThat(v.type()).isEqualTo(BuiltInType.named(type));
    }

    @ParameterizedTest(name = "{0} {1} is {2}")
    @CsvSource(delimiter = '|', value = {
            "boolean | yes | FORG0001",
            "integer | 1.0 | FORG0001",
            "integer | '' | FORG0001",
            "byte | 128 | FORG0001",
            "nonNegativeInteger | -1 | FORG0001",
            "positiveInteger | 0 | FORG0001",
            "unsignedLong | 18446744073709551616 | FORG0001",
            "decimal | 1e3 | FORG0001",
            "double | inf | FORG0001",
            "double | 1e | FORG0001",
            "language | en_GB | FORG0001",
            "NCName | a:b | FORG0001",
            "duration | P | FORG0001",
            "duration | PT | FORG0001",
            "duration | P1S | FORG0001",
            "yearMonthDuration | P1D | FORG0001",
            "dayTimeDuration | P1Y | FORG0001",
            "duration | P99999999999999999999Y | FODT0002",
            "dateTime | 2023-02-29T00:00:00 | FORG0001",
            "dateTime | 2024-01-01T24:00:01 | FORG0001",
            "dateTime | 2024-01-01T00:00:00+14:01 | FORG0001",
            "dateTimeStamp | 2024-01-01T00:00:00 | FORG0001",
            "date | 01-01-01 | FORG0001",
            "date | 99999999999-01-01 | FODT0001",
            "gYearMonth | 99999999999999999999999999999-XX | FORG0001",
            "date | 99999999999-01-32 | FORG0001",
            "date | 99999999999-02-29 | FORG0001",
            "date | 99999999996-02-29 | FODT0001",
            "gDay | ---32 | FORG0001",
            "hexBinary | abc | FORG0001",
            "base64Binary | AQJ= | FORG0001",
            "QName | q:a | FONS0004",
            "QName | 1a | FORG0001",
    })
    void invalidLexicals(String type, String lexical, String code) {
        XdmError e = catchThrowableOfType(XdmError.class, () -> parse(type, lexical));
        assertThat(e).as(type + " " + lexical).isNotNull();
        assertThat(e.code().local()).isEqualTo(code);
    }

    @Test
    void aDoubleIsTheNearestToItsDecimalWhateverItsDigits() {
        java.util.Random random = new java.util.Random(7);
        for (int k = 0; k < 200_000; k++) {
            StringBuilder b = new StringBuilder();
            if (random.nextInt(4) == 0) b.append(random.nextBoolean() ? '-' : '+');
            int whole = random.nextInt(12);
            for (int i = 0; i < whole; i++) b.append((char) ('0' + random.nextInt(10)));
            if (whole == 0 || random.nextBoolean()) {
                b.append('.');
                int fraction = 1 + random.nextInt(20);
                for (int i = 0; i < fraction; i++) b.append((char) ('0' + random.nextInt(10)));
            }
            String s = b.toString();
            assertThat(((DoubleValue) parse("double", s)).value()).as(s).isEqualTo(Double.parseDouble(s));
        }
    }

    @Test
    void numericKeysAreTheSameByExactValue() {
        AtomicValue one = IntegerValue.of(1);
        assertThat(one.sameKey(DecimalValue.of(new java.math.BigDecimal("1.0")))).isTrue();
        assertThat(one.sameKey(DoubleValue.of(1))).isTrue();
        assertThat(one.sameKey(FloatValue.of(1))).isTrue();
        assertThat(DecimalValue.of(new java.math.BigDecimal("0.1")).sameKey(DoubleValue.of(0.1))).isFalse();
        assertThat(DoubleValue.NaN.sameKey(FloatValue.of(Float.NaN))).isTrue();
        assertThat(DoubleValue.of(0.0).sameKey(DoubleValue.of(-0.0))).isTrue();
        assertThat(one.sameKey(StringValue.of("1"))).isFalse();
        AtomicValue big = parse("integer", "123456789012345678901234567890");
        AtomicValue bigDouble = DoubleValue.of(1.2345678901234568E29);
        assertThat(big.sameKey(bigDouble)).isFalse();
        AtomicValue twoTo70 = IntegerValue.of(java.math.BigInteger.TWO.pow(70));
        assertThat(twoTo70.sameKey(DoubleValue.of(Math.pow(2, 70)))).isTrue();
        assertThat(twoTo70.keyHash()).isEqualTo(DoubleValue.of(Math.pow(2, 70)).keyHash());
        assertThat(one.keyHash()).isEqualTo(DoubleValue.of(1).keyHash()).isEqualTo(DecimalValue.of(java.math.BigDecimal.ONE).keyHash());
    }

    @Test
    void stringAndUntypedAndUriKeysAreTheSameByCodepoints() {
        assertThat(StringValue.of("a").sameKey(parse("untypedAtomic", "a"))).isTrue();
        assertThat(StringValue.of("a").sameKey(parse("anyURI", "a"))).isTrue();
        assertThat(StringValue.of("a").keyHash()).isEqualTo(parse("anyURI", "a").keyHash());
    }

    @Test
    void dateTimeKeysCompareTheInstantOnlyWhenBothHaveOrBothLackATimezone() {
        AtomicValue utc = parse("dateTime", "2024-01-01T12:00:00Z");
        assertThat(utc.sameKey(parse("dateTime", "2024-01-01T13:00:00+01:00"))).isTrue();
        assertThat(utc.keyHash()).isEqualTo(parse("dateTime", "2024-01-01T13:00:00+01:00").keyHash());
        assertThat(utc.sameKey(parse("dateTime", "2024-01-01T12:00:00"))).isFalse();
        assertThat(utc.sameKey(parse("date", "2024-01-01Z"))).isFalse();
    }

    @ParameterizedTest(name = "{0}-{1}-{2}T{3}:{4}:{5} {6}")
    @CsvSource(delimiter = '|', value = {
            "dateTime | 2023 | 2 | 29 | 0 | 0 | 0",
            "dateTime | 2000 | 300 | 1 | 0 | 0 | 0",
            "dateTime | 2000 | 1 | 257 | 0 | 0 | 0",
            "dateTime | 2000 | 1 | 1 | 280 | 0 | 0",
            "dateTime | 2000 | 1 | 1 | 0 | 316 | 0",
            "dateTime | 2000 | 1 | 1 | 0 | 0 | -196",
            "date | 1900 | 2 | 29 | 0 | 0 | 0",
            "time | 1972 | 12 | 31 | 24 | 0 | 0",
            "gMonthDay | 1999 | 2 | 30 | 0 | 0 | 0",
    })
    void aDateOrTimeOfAFieldOutOfItsRangeIsRefusedNotWrapped(String type, int year, int month, int day, int hour, int minute,
                                                            int second) {
        assertThat(catchThrowableOfType(IllegalArgumentException.class, () -> DateTimeValue.of(BuiltInType.named(type), year,
                month, day, hour, minute, second, 0, DateTimeValue.NO_TIMEZONE))).isNotNull();
    }

    @Test
    void aDateOrTimeKeepsTheFieldsItsTypeHasAndTheReferenceDateForTheOthers() {
        assertThat(DateTimeValue.of(BuiltInType.DATE_TIME, 2000, 2, 29, 23, 59, 59, 5, -840).stringValue())
                .isEqualTo("2000-02-29T23:59:59.000000005-14:00");
        assertThat(DateTimeValue.of(BuiltInType.G_MONTH_DAY, 1999, 2, 29, 23, 59, 59, 5, 0).stringValue()).isEqualTo("--02-29Z");
        DateTimeValue month = DateTimeValue.of(BuiltInType.G_MONTH, 1999, 2, 9, 23, 59, 59, 5, NO_ZONE);
        assertThat(new int[] {month.year(), month.month(), month.day(), month.hour()}).containsExactly(1972, 2, 29, 0);
        assertThat(catchThrowableOfType(IllegalArgumentException.class, () -> DateTimeValue.of(BuiltInType.DATE_TIME_STAMP, 2000,
                1, 1, 0, 0, 0, 0, NO_ZONE))).isNotNull();
        assertThat(catchThrowableOfType(IllegalArgumentException.class, () -> DateTimeValue.of(BuiltInType.DATE_TIME, 2000,
                1, 1, 0, 0, 0, 0, 841))).isNotNull();
    }

    private static final int NO_ZONE = DateTimeValue.NO_TIMEZONE;

    @Test
    void durationsKeysAreByValueAcrossTheirSubtypes() {
        assertThat(parse("duration", "P1Y").sameKey(parse("yearMonthDuration", "P12M"))).isTrue();
        assertThat(parse("duration", "PT0S").sameKey(parse("yearMonthDuration", "P0M"))).isTrue();
        assertThat(parse("duration", "P1M").sameKey(parse("dayTimeDuration", "P30D"))).isFalse();
    }

    @Test
    void integerSubtypesKeepTheirRange() {
        assertThat(IntegerValue.of(255, BuiltInType.UNSIGNED_BYTE).type()).isEqualTo(BuiltInType.UNSIGNED_BYTE);
        assertThat(catchThrowableOfType(XdmError.class, () -> IntegerValue.of(256, BuiltInType.UNSIGNED_BYTE))).isNotNull();
        assertThat(parse("long", "-9223372036854775808").stringValue()).isEqualTo("-9223372036854775808");
        assertThat(catchThrowableOfType(XdmError.class, () -> parse("long", "9223372036854775808"))).isNotNull();
    }
}
