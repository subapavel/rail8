package dev.rail8.xslt.xsl;

import dev.rail8.xslt.run.Ctx;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.List;

/**
 * The attribute sets an element constructor uses ({@code use-attribute-sets}), in order: each set's attributes are
 * written, the sets it uses first, with the focus and the current mode of the element constructor.
 */
final class AttributeSets {

    /** One named attribute set: every declaration of its name, lowest import precedence first. */
    static final class Set {
        final QName name;
        final List<Part> parts = new ArrayList<>();
        /** Whether it is being expanded: a set that uses itself is XTSE0720, found when it is compiled. */
        boolean expanding;
        /** Whether it uses itself through a set of another package: using it is XTDE0640. */
        boolean circular;

        Set(QName name) { this.name = name; }

        void push(Ctx c, Emit out) {
            if (circular) throw XdmError.at("XTDE0640", "the attribute set " + name.lexical() + " uses itself", -1);
            for (Part p : parts) {
                if (p.uses != null) p.uses.push(c, out);
                if (p.body == null) continue;
                Ctx f = c.frame(p.frameSize);
                f.item = c.item;
                f.pos = c.pos;
                f.size = c.size;
                f.current = c.item;
                XCtx x = XCtx.of(c);
                f.xsl = x.rule == null && x.mode == null && x.group == null && x.state == x.bare().state ? x.bare() : new XCtx(x.run, x.rule, x.mode, null, x.group, x.state);
                p.body.push(f, out);
            }
        }
    }

    /** One declaration of a set: the sets it uses, and its attribute instructions over a frame of their own. */
    static final class Part {
        AttributeSets uses;
        Inst body;
        int frameSize;
    }

    final Set[] sets;

    AttributeSets(Set[] sets) { this.sets = sets; }

    void push(Ctx c, Emit out) {
        for (Set s : sets) s.push(c, out);
    }
}
