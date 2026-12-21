package dev.rail8.xslt.types;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.regex.Meter;
import dev.rail8.xslt.regex.RegexLimits;
import dev.rail8.xslt.regex.RegexRun;
import dev.rail8.xslt.regex.Regexes;
import dev.rail8.xslt.schema.XsdVersion;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.Charges;
import dev.rail8.xslt.xdm.Namespaces;
import dev.rail8.xslt.xdm.QName;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The facets of a decimal type charge the bound account for the digits of the value they check. */
class FacetChargeTest {

    private static final Meter METER = units -> { };
    private static final RegexRun RUN = new RegexRun(RegexLimits.defaults(), METER);

    /** A decimal of ten thousand digits after the point. */
    private static final String LARGE = "1." + "0".repeat(10_000) + "1";

    @Test
    void eachFacetChargesTheDigitsOfALargeDecimal() throws TypeProblem {
        SimpleType decimal = SimpleTypes.builtIn(BuiltInType.DECIMAL);
        long plain = charged(decimal, LARGE);
        Map<String, List<Facet>> facets = new LinkedHashMap<>();
        facets.put("totalDigits", List.of(facet("totalDigits", "10")));
        facets.put("fractionDigits", List.of(facet("fractionDigits", "2")));
        facets.put("minInclusive", List.of(facet("minInclusive", "0.5")));
        // more values than an enumeration scans, so that it hashes the value
        facets.put("enumeration", IntStream.rangeClosed(1, 9).mapToObj(i -> facet("enumeration", Integer.toString(i))).toList());
        // the least fuel each check costs for that decimal
        Map<String, Long> least = Map.of("totalDigits", 200_000L, "fractionDigits", 100_000L, "minInclusive", 50_000L,
                "enumeration", 200_000L);
        for (Map.Entry<String, List<Facet>> f : facets.entrySet()) {
            SimpleType t = SimpleTypes.restrict(decimal, f.getValue(), XsdVersion.V1_1, new Regexes(RegexLimits.defaults()), METER);
            assertThat(charged(t, LARGE) - plain).as(f.getKey()).isGreaterThan(least.get(f.getKey()));
        }
    }

    private static Facet facet(String kind, String value) {
        return new Facet(new QName(Namespaces.XS, kind, "xs"), value, false, p -> null, null, 1);
    }

    /** The fuel that checking {@code lexical} against {@code t} charges, whether or not it is valid. */
    private static long charged(SimpleType t, String lexical) {
        long[] fuel = {0};
        Charges.Account account = new Charges.Account() {
            @Override public void charge(long units) { fuel[0] += units; }

            @Override public void chargeBuilt(long bytes) { }
        };
        Charges.within(account, () -> {
            try {
                return SimpleTypes.value(t, lexical, p -> null, RUN);
            } catch (TypeProblem e) {
                return e.code();
            }
        });
        return fuel[0];
    }
}
