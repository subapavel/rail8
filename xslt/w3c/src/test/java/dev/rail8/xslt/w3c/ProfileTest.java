package dev.rail8.xslt.w3c;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The engine's answers to the suites' dependencies. */
class ProfileTest {

    private static Profile.Applies qt3(String type, String value, boolean satisfied) {
        return Profile.applies(Suite.QT3, List.of(new Profile.Dependency(type, value, satisfied)));
    }

    private static Profile.Applies xslt(String type, String value) {
        return Profile.applies(Suite.XSLT30, List.of(new Profile.Dependency(type, value, true)));
    }

    @Test
    void anXPath31ProcessorTakesEarlierXPathCasesAndNoXQueryOnes() {
        assertThat(qt3("spec", "XP20+ XQ10+", true)).isEqualTo(Profile.YES);
        assertThat(qt3("spec", "XP31", true)).isEqualTo(Profile.YES);
        assertThat(qt3("spec", "XP30", true)).isInstanceOf(Profile.Applies.No.class);
        assertThat(qt3("spec", "XQ31+", true)).isInstanceOf(Profile.Applies.No.class);
        assertThat(qt3("spec", "XP40+", true)).isInstanceOf(Profile.Applies.No.class);
    }

    @Test
    void aCaseForProcessorsWithoutAFeatureTheEngineHasIsLeftOut() {
        assertThat(qt3("feature", "higherOrderFunctions", true)).isEqualTo(Profile.YES);
        assertThat(qt3("feature", "higherOrderFunctions", false)).isInstanceOf(Profile.Applies.No.class);
        assertThat(qt3("feature", "staticTyping", true)).isInstanceOf(Profile.Applies.No.class);
    }

    @Test
    void anXslt30ProcessorWithTheBarsFeatures() {
        assertThat(xslt("spec", "XSLT10+")).isEqualTo(Profile.YES);
        assertThat(xslt("spec", "XSLT20")).isInstanceOf(Profile.Applies.No.class);
        assertThat(xslt("feature", "schema_aware")).isEqualTo(Profile.YES);
        assertThat(xslt("feature", "streaming")).isEqualTo(Profile.YES);
        assertThat(xslt("feature", "dynamic_evaluation")).isEqualTo(Profile.YES);
        assertThat(xslt("on-multiple-match", "error")).isInstanceOf(Profile.Applies.Undecided.class);
    }

    @Test
    void assertionsAreASettingOfTheRunAndUnicodeIsTheJdks() {
        assertThat(xslt("enable_assertions", "")).isEqualTo(Profile.YES);
        assertThat(Profile.applies(Suite.XSLT30, List.of(new Profile.Dependency("enable_assertions", "", false))))
                .isEqualTo(Profile.YES);
        assertThat(xslt("unicode-version", "9.0")).isInstanceOf(Profile.Applies.No.class);
    }
}
