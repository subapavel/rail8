package dev.rail8.xslt.xdm;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** Long numerals read by halves give exactly what the JDK reads from them, and charge the bound account before the work. */
class ChargesTest {

    private static String digits(SplittableRandom r, int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) b.append((char) ('0' + r.nextInt(10)));
        return b.toString();
    }

    @Test
    void anIntegerReadByHalvesIsTheJdksAtEveryLength() {
        SplittableRandom r = new SplittableRandom(1243);
        List<String> cases = new ArrayList<>(List.of("0", "000", "0".repeat(5_000), "0".repeat(3_000) + "7",
                "9".repeat(1_001), "1" + "0".repeat(4_000), "1".repeat(999), "1".repeat(1_000), "1".repeat(2_001)));
        for (int i = 0; i < 300; i++) {
            String d = digits(r, 1 + r.nextInt(i < 250 ? 3_000 : 40_000));
            cases.add(r.nextBoolean() ? d : "0".repeat(r.nextInt(50)) + d);
        }
        for (String d : cases) {
            assertThat(Charges.parse(d, 0, d.length())).as(d.length() + " digits").isEqualTo(new BigInteger(d));
            for (String sign : List.of("", "+", "-")) {
                IntegerValue v = (IntegerValue) AtomicValue.parse(BuiltInType.INTEGER, " " + sign + d + "\n", null);
                assertThat(v.bigValue()).isEqualTo(new BigInteger(sign + d));
            }
        }
    }

    @Test
    void aDecimalReadByHalvesIsTheJdksInEveryFormXsdAllows() {
        SplittableRandom r = new SplittableRandom(1131);
        List<String> cases = new ArrayList<>(List.of("0.0", ".5", "5.", "-0.000", "+.0", "00012.3400",
                "1" + "0".repeat(3_000) + ".", "." + "0".repeat(3_000) + "1", "-" + "9".repeat(2_000) + "." + "9".repeat(2_000)));
        for (int i = 0; i < 300; i++) {
            String whole = r.nextInt(5) == 0 ? "" : digits(r, 1 + r.nextInt(2_500));
            String fraction = digits(r, r.nextInt(2_500));
            String sign = switch (r.nextInt(3)) {
                case 0 -> "";
                case 1 -> "+";
                default -> "-";
            };
            String point = whole.isEmpty() || !fraction.isEmpty() || r.nextBoolean() ? "." : "";
            if (whole.isEmpty() && fraction.isEmpty()) fraction = "1";
            cases.add(sign + whole + point + fraction);
        }
        for (String s : cases) {
            BigDecimal read = ((DecimalValue) AtomicValue.parse(BuiltInType.DECIMAL, s, null)).value();
            BigDecimal jdk = new BigDecimal(s);
            assertThat(read.unscaledValue()).as(s).isEqualTo(jdk.unscaledValue());
            assertThat(read.scale()).as(s).isEqualTo(jdk.scale());
        }
    }

    @Test
    void readingALongNumeralChargesTheBoundAccountBeforeItReadsIt() {
        long[] charged = new long[2];
        Charges.Account account = new Charges.Account() {
            @Override public void charge(long units) { charged[0] += units; }

            @Override public void chargeBuilt(long bytes) { charged[1] += bytes; }
        };
        String d = "7".repeat(20_000);
        BigInteger v = Charges.within(account, () -> Charges.parse(d, 0, d.length()));
        assertThat(v).isEqualTo(new BigInteger(d));
        assertThat(charged[0]).isGreaterThan(400_000);
        assertThat(charged[1]).isGreaterThan(8_000);
        long before = charged[0];
        Charges.within(account, () -> Charges.parse("12345", 0, 5));
        assertThat(charged[0]).isEqualTo(before);
    }
}
