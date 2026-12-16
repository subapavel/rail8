package dev.rail8.xslt;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

/**
 * Dates, times and durations: {@code fn:parse-ietf-date} on the forms F&O 3.1 §9.9.1 accepts and the ones it refuses,
 * and the clock and implicit timezone the host injects, read once per run.
 */
class DatesTest {

    private static final Instant NOW = Instant.parse("2026-03-29T01:30:00Z");

    private static String eval(Engine engine, String xpath) {
        try {
            Program p = engine.compile(Source.xpath(xpath, Map.of(), Files.none(), Options.defaults()));
            return String.join(" ", p.run(Input.absent(), Want.strings(100), Bindings.none()));
        } catch (XmlError e) {
            return e.code().getLocalPart();
        }
    }

    private static String eval(String xpath) {
        return eval(new Engine(new Host(InstantSource.fixed(NOW), ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults()), xpath);
    }

    private static String ietf(String text) {
        return eval("string(parse-ietf-date('" + text.replace("'", "''") + "'))");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            Wed, 06 Jun 1994 07:29:35 GMT            | 1994-06-06T07:29:35Z
            Wed, 6 Jun 94 07:29:35 GMT               | 1994-06-06T07:29:35Z
            Sun Nov  6 08:49:37 1994                 | 1994-11-06T08:49:37Z
            Sunday, 06-Nov-94 08:49:37 GMT           | 1994-11-06T08:49:37Z
            Mon, 1 Jan 2000 00:00                    | 2000-01-01T00:00:00Z
            WEDNESDAY, 1 JAN 2000 00:00 utc          | 2000-01-01T00:00:00Z
            1 Jan 2000 7:05                          | 2000-01-01T07:05:00Z
            1 Jan 2000 12:00 EST                     | 2000-01-01T12:00:00-05:00
            1 Jan 2000 12:00 pdt                     | 2000-01-01T12:00:00-07:00
            1 Jan 2000 00:00 +0530                   | 2000-01-01T00:00:00+05:30
            1 Jan 2000 00:00 +530                    | 2000-01-01T00:00:00+05:30
            1 Jan 2000 00:00 +5                      | 2000-01-01T00:00:00+05:00
            1 Jan 2000 00:00 -5:30                   | 2000-01-01T00:00:00-05:30
            1 Jan 2000 00:00 -05:                    | 2000-01-01T00:00:00-05:00
            1 Jan 2000 00:00 -0000                   | 2000-01-01T00:00:00Z
            1 Jan 2000 00:00 +14:00                  | 2000-01-01T00:00:00+14:00
            1 Jan 2000 00:00 -1400 ( pst )           | 2000-01-01T00:00:00-14:00
            1 Jan 2000 00:00:00.5                    | 2000-01-01T00:00:00.5Z
            1 Jan 2000 00:00:00.1234567891           | 2000-01-01T00:00:00.123456789Z
            31 Dec 1999 24:00                        | 2000-01-01T00:00:00Z
            31 Dec 1999 24:00:00.000                 | 2000-01-01T00:00:00Z
            29 Feb 2000 00:00                        | 2000-02-29T00:00:00Z
            1 Jan 0070 00:00                         | 0070-01-01T00:00:00Z
            1 Jan 0000 00:00                         | 0000-01-01T00:00:00Z
            1 - jan - 99 00:00                       | 1999-01-01T00:00:00Z
            1 Jan -2000 00:00                        | 2000-01-01T00:00:00Z
            Jan 1 00:00 -05:00 (EST) 2000            | 2000-01-01T00:00:00-05:00
            """)
    void anIetfDateIsTheDateTimeItSpells(String text, String expected) {
        assertThat(ietf(text)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            ""                                       | the empty string
            Wed,1 Jan 2000 00:00                     | no space after the comma
            Wed 1 Jan 2000 00:00 GMT x               | text after the timezone
            1 Jan 20000 00:00                        | a five-digit year
            1 Jan 200 00:00                          | a three-digit year
            Jan 1 00:00 GMT -2000                    | a negative year
            1 Jan --2000 00:00                       | two hyphens between month and year
            001 Jan 2000 00:00                       | a three-digit day
            0 Jan 2000 00:00                         | day zero
            29 Feb 1900 00:00                        | 29 February of a year that is not leap
            29 Feb 00 00:00                          | a two-digit year that is 1900
            31 Apr 2000 00:00                        | 31 April
            1 January 2000 00:00                     | a month spelled out
            1 Jan 2000 007:05                        | three digits of hours
            1 Jan 2000 7:5                           | one digit of minutes
            1 Jan 2000 7:05:5                        | one digit of seconds
            1 Jan 2000 7:05:05.                      | a point without digits
            1 Jan 2000 25:00                         | hour 25
            1 Jan 2000 24:01                         | 24 with minutes
            1 Jan 2000 24:00:00.5                    | 24 with a fraction
            1 Jan 2000 00:60                         | minute 60
            1 Jan 2000 00:00:60                      | second 60
            1 Jan 2000 00:00 +1401                   | an offset past 14 hours
            1 Jan 2000 00:00 +15                     | an offset of 15 hours
            1 Jan 2000 00:00 +05:60                  | an offset of 60 minutes
            1 Jan 2000 00:00 +05:0                   | an offset with one minute digit
            1 Jan 2000 00:00 +05000                  | five digits of offset
            1 Jan 2000 00:00 + 05                    | a sign apart from its digits
            1 Jan 2000 00:00 CET                     | an unknown zone name
            1 Jan 2000 00:00 (EST)                   | a zone name in parentheses without an offset
            1 Jan 2000 00:00 +05 ()                  | empty parentheses
            1 Jan 2000 00:00 +05 EST                 | a zone name after an offset without parentheses
            1 Jan 2000 00:00 +05 (EST                | an unclosed parenthesis
            Jan,1 00:00 2000                         | a comma after the month
            Jan 1 00:00                              | an asctime date without its year
            Wedn, 1 Jan 2000 00:00                   | a day name cut short
            2000-01-01T00:00:00Z                     | an ISO 8601 date
            """)
    void aStringNotOfTheGrammarOrNotADateIsForg0010(String text, String why) {
        assertThat(ietf(text)).as(why).isEqualTo("FORG0010");
    }

    @Test
    void whitespaceIsSpaceTabCarriageReturnAndLineFeedOnly() {
        assertThat(eval("string(parse-ietf-date(codepoints-to-string((9, 49, 10, 74, 97, 110, 13, 50, 48, 48, 48, 32, 48, 58, 48, 48, 32))))"))
                .isEqualTo("2000-01-01T00:00:00Z");
        assertThat(eval("parse-ietf-date('1' || codepoints-to-string(160) || 'Jan 2000 00:00')")).isEqualTo("FORG0010");
        assertThat(eval("parse-ietf-date('1 Jan 2000 00:00' || codepoints-to-string(12288))")).isEqualTo("FORG0010");
    }

    @Test
    void lettersMatchTheirAsciiNamesInEitherCaseAndNoOtherLetters() {
        // U+017F, the long s, upper-cases to S; U+0131, the dotless i, to I; U+212A, the Kelvin sign, lower-cases to k
        assertThat(eval("parse-ietf-date('1 Jan 2000 00:00 E' || codepoints-to-string(383) || 'T')")).isEqualTo("FORG0010");
        assertThat(eval("parse-ietf-date('Fr' || codepoints-to-string(305) || ', 1 Jan 2000 00:00')")).isEqualTo("FORG0010");
        assertThat(eval("string(parse-ietf-date('fRi, 1 jAN 2000 00:00 gMt'))")).isEqualTo("2000-01-01T00:00:00Z");
    }

    @Test
    void anEmptySequenceGivesAnEmptySequenceAndUntypedTextIsAString() {
        assertThat(eval("count(parse-ietf-date(()))")).isEqualTo("0");
        assertThat(eval("string(parse-ietf-date(xs:untypedAtomic('1 Jan 2000 00:00')))")).isEqualTo("2000-01-01T00:00:00Z");
        assertThat(eval("parse-ietf-date('1 Jan 2000 00:00') instance of xs:dateTime")).isEqualTo("true");
        assertThat(eval("parse-ietf-date(1)")).isEqualTo("XPTY0004");
    }

    @Test
    void theCurrentDateAndTimeAreTheClocksInstantInTheHostsZoneWithItsSummerTime() {
        Engine prague = new Engine(new Host(InstantSource.fixed(NOW), ZoneId.of("Europe/Prague"), Diagnostics.discard()), Limits.defaults());
        assertThat(eval(prague, "string(current-dateTime())")).isEqualTo("2026-03-29T03:30:00+02:00");
        assertThat(eval(prague, "string(current-date())")).isEqualTo("2026-03-29+02:00");
        assertThat(eval(prague, "string(current-time())")).isEqualTo("03:30:00+02:00");
        assertThat(eval(prague, "string(implicit-timezone())")).isEqualTo("PT2H");
        Engine winter = new Engine(new Host(InstantSource.fixed(Instant.parse("2026-03-29T00:30:00Z")), ZoneId.of("Europe/Prague"),
                Diagnostics.discard()), Limits.defaults());
        assertThat(eval(winter, "string(current-dateTime())")).isEqualTo("2026-03-29T01:30:00+01:00");
    }

    @Test
    void aValueWithoutATimezoneIsTakenInTheImplicitOne() {
        String same = "xs:dateTime('2000-01-01T12:00:00') eq xs:dateTime('2000-01-01T12:00:00+02:00')";
        Engine plusTwo = new Engine(new Host(InstantSource.fixed(NOW), ZoneOffset.ofHours(2), Diagnostics.discard()), Limits.defaults());
        assertThat(eval(plusTwo, same)).isEqualTo("true");
        assertThat(eval(same)).isEqualTo("false");
        assertThat(eval(plusTwo, "string(adjust-dateTime-to-timezone(xs:dateTime('2000-01-01T12:00:00')))"))
                .isEqualTo("2000-01-01T12:00:00+02:00");
        assertThat(eval(plusTwo, "string(xs:dateTime('2000-01-01T12:00:00') - xs:dateTime('2000-01-01T12:00:00Z'))"))
                .isEqualTo("-PT2H");
    }

    @Test
    void aRunReadsTheClockOnceAndEveryReadingInItIsTheSame() {
        AtomicLong reads = new AtomicLong();
        InstantSource ticking = () -> NOW.plusMillis(reads.incrementAndGet());
        Engine engine = new Engine(new Host(ticking, ZoneOffset.UTC, Diagnostics.discard()), Limits.defaults());
        assertThat(eval(engine, "every $i in 1 to 10000 satisfies current-dateTime() eq (current-dateTime(), $i)[1]"))
                .isEqualTo("true");
        String first = eval(engine, "string(current-dateTime())");
        String second = eval(engine, "string(current-dateTime())");
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void anImplicitTimezoneWithinFourteenHoursRunsAndOneBeyondIsFodt0003() {
        assertThat(eval(engineIn(ZoneOffset.ofHours(14)), "string(implicit-timezone())")).isEqualTo("PT14H");
        assertThat(eval(engineIn(ZoneOffset.ofHours(-14)), "string(implicit-timezone())")).isEqualTo("-PT14H");
        assertThat(eval(engineIn(ZoneOffset.ofHoursMinutes(14, 1)), "1")).isEqualTo("FODT0003");
        assertThat(eval(engineIn(ZoneOffset.ofHours(-18)), "1")).isEqualTo("FODT0003");
        // Manila kept local mean time, 15:56 behind UTC, until the last day of 1844
        Engine manila = new Engine(new Host(InstantSource.fixed(Instant.parse("1800-01-01T00:00:00Z")), ZoneId.of("Asia/Manila"),
                Diagnostics.discard()), Limits.defaults());
        assertThat(eval(manila, "1")).isEqualTo("FODT0003");
    }

    @Test
    void theCurrentDateTimeIsADateTimeStampAndArithmeticGivesAPlainDateTime() {
        assertThat(eval("current-dateTime() instance of xs:dateTimeStamp")).isEqualTo("true");
        assertThat(eval("(current-dateTime() + xs:dayTimeDuration('PT1S')) instance of xs:dateTimeStamp")).isEqualTo("false");
        assertThat(eval("(xs:dateTimeStamp('2000-01-01T00:00:00Z') - xs:yearMonthDuration('P1M')) instance of xs:dateTimeStamp"))
                .isEqualTo("false");
        assertThat(eval("string(xs:dateTimeStamp('2000-01-31T00:00:00Z') + xs:yearMonthDuration('P1M'))")).isEqualTo("2000-02-29T00:00:00Z");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:yearMonthDuration('P11M') div xs:yearMonthDuration('P1Y')       | 0.91666666666666666667
            xs:yearMonthDuration('P2M') div xs:yearMonthDuration('-P3M')       | -0.66666666666666666667
            xs:yearMonthDuration('P3Y4M') div xs:yearMonthDuration('-P1Y4M')   | -2.5
            xs:yearMonthDuration('P1Y') div xs:yearMonthDuration('P1M')        | 12
            xs:dayTimeDuration('PT1S') div xs:dayTimeDuration('PT3S')          | 0.33333333333333333333
            xs:dayTimeDuration('-PT0.5S') div xs:dayTimeDuration('PT24H')      | -0.00000578703703703704
            xs:dayTimeDuration('P2DT53M11S') div xs:dayTimeDuration('PT1S')    | 175991
            """)
    void aRatioOfDurationsHasTwentyDigitsAfterThePointRounded(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:dayTimeDuration('P1DT2H30M10.5S') div 1.5     | PT17H40M7S
            xs:dayTimeDuration('P1DT2H3M4.5S') div 3         | PT8H41M1.5S
            xs:dayTimeDuration('PT2S') div 3                 | PT0.666666666S
            xs:dayTimeDuration('-PT2S') div 3                | -PT0.666666666S
            xs:dayTimeDuration('PT10S') div 7                | PT1.428571428S
            xs:dayTimeDuration('PT1S') * 0.0000000019        | PT0.000000001S
            xs:dayTimeDuration('PT1S') * -0.0000000019       | -PT0.000000001S
            xs:dayTimeDuration('PT1S') * 0.0000000005        | PT0S
            xs:dayTimeDuration('PT2H10M') * 2.1              | PT4H33M
            """)
    void aDayTimeDurationScaledIsExactToTheNanosecondAndCutTowardZeroBeyond(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:dateTime('-0001-02-03T04:05:06.5-05:30')        | -0001-02-03T04:05:06.5-05:30
            xs:dateTime('12345-12-31T23:59:59.000000001Z')     | 12345-12-31T23:59:59.000000001Z
            xs:dateTime('2000-01-01T00:00:00.120+14:00')       | 2000-01-01T00:00:00.12+14:00
            xs:dateTime('1999-12-31T24:00:00')                 | 2000-01-01T00:00:00
            xs:date('0000-01-01')                              | 0000-01-01
            xs:date('-10000-01-01-00:01')                      | -10000-01-01-00:01
            xs:time('24:00:00')                                | 00:00:00
            xs:time('13:20:00.0105Z')                          | 13:20:00.0105Z
            xs:gYearMonth('-2000-05Z')                         | -2000-05Z
            xs:gYear('0987')                                   | 0987
            xs:gMonthDay('--02-29')                            | --02-29
            xs:gMonth('--12-01:00')                            | --12-01:00
            xs:gDay('---31+00:00')                             | ---31Z
            """)
    void aDateOrTimeIsWrittenInItsCanonicalForm(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:date('2000-02-29')                                     | 2000-02-29
            xs:date('2024-02-29')                                     | 2024-02-29
            xs:date('0000-02-29')                                     | 0000-02-29
            xs:date('-0400-02-29')                                    | -0400-02-29
            xs:date('-0004-02-29')                                    | -0004-02-29
            xs:date('1900-02-29')                                     | FORG0001
            xs:date('2023-02-29')                                     | FORG0001
            xs:date('-0100-02-29')                                    | FORG0001
            xs:date('-0001-02-29')                                    | FORG0001
            xs:date('2000-02-29') + xs:yearMonthDuration('P100Y')     | 2100-02-28
            xs:date('1996-02-29') + xs:yearMonthDuration('P4Y')       | 2000-02-29
            xs:date('2000-02-29') + xs:yearMonthDuration('-P1900Y')   | 0100-02-28
            """)
    void aYearIsALeapYearByTheRulesOfTheGregorianCalendarYearZeroIncluded(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:dateTime('2000-12-31T20:00:00-14:00') gt xs:dateTime('2001-01-01T05:00:00Z')        | true
            xs:dateTime('2000-01-31T20:00:00-14:00') gt xs:dateTime('2000-02-01T05:00:00Z')        | true
            xs:dateTime('1999-12-31T23:00:00-14:00') lt xs:dateTime('2001-01-01T00:00:00+14:00')   | true
            xs:dateTime('2000-03-01T00:00:00+14:00') gt xs:dateTime('2000-01-31T23:00:00-14:00')   | true
            xs:dateTime('2000-01-01T00:00:00.5Z') gt xs:dateTime('2000-01-01T00:00:00.25Z')        | true
            xs:dateTime('2000-01-01T10:00:00') lt xs:dateTime('2000-01-01T11:00:00')               | true
            xs:dateTime('2000-01-01T10:00:00') eq xs:dateTime('2000-01-01T10:00:00Z')              | true
            xs:dateTime('2000-01-01T10:00:00-01:00') eq xs:dateTime('2000-01-01T11:00:00Z')        | true
            max((xs:date('2001-01-01+14:00'), xs:date('2000-12-31-14:00')))                        | 2000-12-31-14:00
            """)
    void datesAndTimesInTimezonesUpToFourteenHoursApartCompareAsInstants(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:dateTime('2000-03-01T02:00:00Z'), xs:dayTimeDuration('-PT5H')         | 2000-02-29T21:00:00-05:00
            xs:dateTime('2000-03-01T12:00:00Z'), xs:dayTimeDuration('-PT5H')         | 2000-03-01T07:00:00-05:00
            xs:dateTime('1999-12-31T23:00:00-05:00'), xs:dayTimeDuration('PT5H')     | 2000-01-01T09:00:00+05:00
            xs:dateTime('1999-12-31T23:00:00'), xs:dayTimeDuration('PT5H')           | 1999-12-31T23:00:00+05:00
            xs:dateTime('1999-12-31T23:00:00+01:00'), ()                             | 1999-12-31T23:00:00
            xs:dateTime('2000-12-31T23:30:00-14:00'), xs:dayTimeDuration('PT14H')    | 2001-01-02T03:30:00+14:00
            xs:dateTime('2000-03-01T00:30:00+14:00'), xs:dayTimeDuration('-PT14H')   | 2000-02-28T20:30:00-14:00
            xs:dateTime('2000-01-01T00:00:00Z'), xs:dayTimeDuration('PT15H')         | FODT0003
            """)
    void aDateTimeAdjustedToATimezoneKeepsItsInstantAcrossMidnight(String args, String expected) {
        assertThat(eval("string(adjust-dateTime-to-timezone(" + args + "))")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            string(adjust-time-to-timezone(xs:time('23:30:00-14:00'), xs:dayTimeDuration('PT14H')))                       | 03:30:00+14:00
            string(adjust-date-to-timezone(xs:date('2000-03-01+14:00'), xs:dayTimeDuration('-PT14H')))                     | 2000-02-28-14:00
            string(adjust-dateTime-to-timezone#2(xs:dateTime('2000-03-01T02:00:00Z'), xs:dayTimeDuration('-PT5H')))        | 2000-02-29T21:00:00-05:00
            string(adjust-dateTime-to-timezone(?, xs:dayTimeDuration('-PT5H'))(xs:dateTime('2000-03-01T02:00:00Z')))        | 2000-02-29T21:00:00-05:00
            string(adjust-dateTime-to-timezone(xs:untypedAtomic('2000-03-01T02:00:00Z'), xs:dayTimeDuration('-PT5H')))     | 2000-02-29T21:00:00-05:00
            adjust-dateTime-to-timezone((), xs:dayTimeDuration('-PT5H'))                                                    |
            """)
    void aDateOrTimeIsAdjustedTheSameByAStaticCallADynamicOneAndAPartialApplication(String xpath, String expected) {
        assertThat(eval(xpath)).isEqualTo(expected == null ? "" : expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:dateTime('2000-01-01T00:00:01.2Z') - xs:dateTime('2000-01-01T00:00:00.5Z')   | PT0.7S
            xs:dateTime('2000-01-01T00:00:00.5Z') - xs:dateTime('2000-01-01T00:00:01.2Z')   | -PT0.7S
            xs:dateTime('2000-01-01T00:00:00.5Z') - xs:dateTime('2000-01-01T00:00:00.7Z')   | -PT0.2S
            xs:dateTime('2000-01-02T00:00:00Z') - xs:dateTime('2000-01-01T00:00:00.25Z')    | PT23H59M59.75S
            xs:date('2000-03-01') - xs:date('2000-02-01')                                   | P29D
            xs:time('10:00:00') - xs:time('10:00:00')                                       | PT0S
            """)
    void theDifferenceOfTwoDatesOrTimesIsExactToTheNanosecond(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            xs:date(xs:dateTime('2000-01-01T10:00:00+05:00'))   | 2000-01-01+05:00
            xs:dateTime(xs:date('2000-01-01Z'))                 | 2000-01-01T00:00:00Z
            xs:time(xs:dateTime('2000-01-01T10:00:00.5'))       | 10:00:00.5
            xs:gYear(xs:date('2000-05-01'))                     | 2000
            xs:gMonthDay(xs:dateTime('2000-02-29T00:00:00'))    | --02-29
            xs:time(xs:date('2000-01-01'))                      | XPTY0004
            xs:date(xs:time('10:00:00'))                        | XPTY0004
            xs:gYear(xs:time('10:00:00'))                       | XPTY0004
            """)
    void aDateOrTimeCastToAnotherKeepsTheFieldsBothHave(String xpath, String expected) {
        assertThat(eval("string(" + xpath + ")")).isEqualTo(expected);
    }

    @Test
    void theFieldsOfADateOrTimeAreItsComponents() {
        assertThat(eval("""
                let $d := xs:dateTime('1999-05-31T13:20:07-05:00') return (year-from-dateTime($d), month-from-dateTime($d),
                day-from-dateTime($d), hours-from-dateTime($d), minutes-from-dateTime($d), year-from-date(xs:date($d)),
                month-from-date(xs:date($d)), day-from-date(xs:date($d)), hours-from-time(xs:time($d)),
                minutes-from-time(xs:time($d)))""")).isEqualTo("1999 5 31 13 20 1999 5 31 13 20");
    }

    private static Engine engineIn(ZoneId zone) {
        return new Engine(new Host(InstantSource.fixed(NOW), zone, Diagnostics.discard()), Limits.defaults());
    }
}
