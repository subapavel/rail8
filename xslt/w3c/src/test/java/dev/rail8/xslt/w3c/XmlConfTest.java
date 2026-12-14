package dev.rail8.xslt.w3c;

import static org.assertj.core.api.Assertions.assertThat;

import dev.rail8.xslt.xml.XmlRuntime;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/** The XML conformance runner over a small catalog of the suite's shape. */
class XmlConfTest {

    @Test
    void cases_are_grouped_and_judged_as_their_catalog_says() throws Exception {
        XmlEvents.liftLimits();
        Path root = Path.of(XmlConfTest.class.getResource("/xmlconf").toURI());
        List<XmlConf.Case> cases = XmlConf.cases(root);
        assertThat(cases).extracting(XmlConf.Case::id).containsExactly("set/good", "set/bad", "set/old", "set/ns");
        assertThat(cases).extracting(XmlConf.Case::group).containsExactly(
                XmlConf.Group.MUST_HOLD, XmlConf.Group.MUST_HOLD, XmlConf.Group.NOT_RUN, XmlConf.Group.FOLLOWS_REFERENCE);
        XmlRuntime rt = XmlRuntime.create();
        XmlRuntime small = new XmlRuntime(1L, 2L, 16);
        Map<String, Runner.Line> lines = cases.stream().map(c -> XmlConf.verdict(c, rt, small))
                .collect(Collectors.toMap(Runner.Line::id, l -> l));
        assertThat(lines.get("set/good").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("set/good").detail()).isEqualTo("accepted, events equal");
        assertThat(lines.get("set/bad").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("set/bad").detail()).startsWith("NOT_WELL_FORMED ELEMENT");
        assertThat(lines.get("set/old").verdict()).isEqualTo(Verdict.NOT_APPLICABLE);
        assertThat(lines.get("set/ns").verdict()).isEqualTo(Verdict.PASS);
        assertThat(lines.get("set/ns").detail()).startsWith("both reject");
    }
}
