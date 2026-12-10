package dev.rail8.schemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static dev.rail8.schemas.FlowWaysSchemaTest.flowWith;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code setProp} step names its {@code prop} and takes exactly one of {@code set}, a constant of 1 to 256 characters, and
 * {@code value}, an expression of 1 to 1024 characters with an optional {@code language} and {@code default}; it stands
 * wherever steps stand, a router's branch included.
 */
class SetPropSchemaTest {

    @Test
    void aConstantAndAnExpressionAreValidWhereverStepsStand() {
        Schemas.Report r = flowWith("""
                [{ type: setProp, id: a00001, name: Kind, prop: KIND, set: invoice },
                 { type: setProp, id: a00002, prop: PARTNER, value: "/Invoice/Partner", language: xpath, default: unknown },
                 { type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: setProp, id: a00003, prop: P, set: a }] }],
                   otherwise: { id: w00002, steps: [{ type: setProp, id: a00004, prop: P, value: /b }] } }]""");
        assertTrue(r.valid(), r.toString());
    }

    @ParameterizedTest(name = "{0} at {2}")
    @CsvSource(delimiter = '|', value = {
            "no prop|[{ type: setProp, id: a00001, set: a }]|/steps/0",
            "a language with set|[{ type: setProp, id: a00001, prop: P, set: a, language: xpath }]|/steps/0",
            "an empty value|[{ type: setProp, id: a00001, prop: P, value: '' }]|/steps/0/value",
            "an empty constant|[{ type: setProp, id: a00001, prop: P, set: '' }]|/steps/0/set",
            "an empty default|[{ type: setProp, id: a00001, prop: P, value: /a, default: '' }]|/steps/0/default",
            "an empty language|[{ type: setProp, id: a00001, prop: P, value: /a, language: '' }]|/steps/0/language",
            "both forms in a branch|[{ type: route, id: r00001, routes: [{ id: w00001, when: /a, steps: [{ type: setProp, id: a00001, prop: P, set: a, value: /b }] }] }]|/steps/0/routes/0/steps/0",
    })
    void aSetPropOfTheWrongShapeIsRefusedAtItsPath(String what, String steps, String path) {
        Schemas.Report r = flowWith(steps);
        assertFalse(r.valid(), what + " must be invalid");
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals(path)), what + ": a problem at " + path + ", got " + r);
    }

    @Test
    void aDefaultIsAtMost256Characters() {
        assertTrue(flowWith("[{ type: setProp, id: a00001, prop: P, value: /a, default: " + "d".repeat(256) + " }]").valid());
        Schemas.Report r = flowWith("[{ type: setProp, id: a00001, prop: P, value: /a, default: " + "d".repeat(257) + " }]");
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("/steps/0/default")), r.toString());
    }
}
