package dev.rail8.xslt.run;

import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class DatePictureLanguagesTest {

    @Test
    void the_languages_a_picture_writes_names_in_are_the_languages_of_the_jdk_s_locales() {
        Set<String> jdk = new TreeSet<>();
        for (Locale l : Locale.getAvailableLocales()) if (!l.getLanguage().isEmpty()) jdk.add(l.getLanguage());
        assertThat(new TreeSet<>(DatePicture.LANGUAGES)).isEqualTo(jdk);
    }
}
