package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BuiltInType;
import dev.rail8.xslt.xdm.DateTimeValue;
import dev.rail8.xslt.xdm.DoubleValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.ItemType;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.Occurrence;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.SequenceType;
import dev.rail8.xslt.xdm.StringValue;

import java.util.ArrayList;
import java.util.List;

import static dev.rail8.xslt.run.Builtin.CONTEXT;

/**
 * {@code fn:random-number-generator} (F&O 3.1 §4.9): a map of a number in [0, 1), a function that gives the next such
 * map, and a function that permutes a sequence. Everything follows from one 64-bit state, so the same seed gives the
 * same numbers and permutations in every run; without a seed the state follows from the run's current dateTime.
 */
final class Random {

    private static final StringValue NUMBER = StringValue.of("number");
    private static final StringValue NEXT = StringValue.of("next");
    private static final StringValue PERMUTE = StringValue.of("permute");
    private static final SequenceType GENERATOR = new SequenceType(new ItemType.MapTest(new ItemType.Atomic(BuiltInType.STRING),
            new SequenceType(ItemType.AnyItem.INSTANCE, Occurrence.ONE)), Occurrence.ONE);

    private Random() { }

    static void register(Library l) {
        l.add("fn:random-number-generator() as map(xs:string, item())", CONTEXT, (c, a, at) -> generator(now(c), c));
        l.add("fn:random-number-generator(xs:anyAtomicType?) as map(xs:string, item())", CONTEXT, (c, a, at) ->
                generator(a[0].isEmpty() ? now(c) : seed((AtomicValue) a[0].first()), c));
    }

    /** The state the run's current dateTime gives, for a generator made without a seed. */
    private static long now(Ctx c) {
        DateTimeValue t = c.env.now();
        return mix(t.epochSeconds() * 1_000_000_000L + t.nano());
    }

    /** The state a seed gives: a 64-bit FNV-1a hash of its string value, mixed. */
    private static long seed(AtomicValue v) {
        long h = 0xcbf29ce484222325L;
        String s = v.stringValue();
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return mix(h);
    }

    /** The SplitMix64 finalizer: spreads the bits of {@code z} over the whole long. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** The state after {@code state}: one SplitMix64 step. */
    private static long step(long state) { return mix(state + 0x9e3779b97f4a7c15L); }

    /** The number in [0, 1) a state gives: its top 53 bits as a fraction. */
    private static double number(long state) { return (state >>> 11) * 0x1.0p-53; }

    private static MapItem generator(long state, Ctx c) {
        c.run.chargeBuilt(256);
        return MapItem.EMPTY
                .put(NUMBER, DoubleValue.of(number(state)))
                .put(NEXT, new Next(state))
                .put(PERMUTE, new Permute(state));
    }

    /** {@code ?next}: the generator of the following state. */
    private static final class Next extends Fn {
        private static final ItemType.FunctionTest SIGNATURE = new ItemType.FunctionTest(List.of(), GENERATOR);
        private final long state;

        Next(long state) { this.state = state; }

        @Override QName name() { return null; }

        @Override public int arity() { return 0; }

        @Override public ItemType.FunctionTest signature() { return SIGNATURE; }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) { return generator(step(state), c); }
    }

    /** {@code ?permute}: the items of its argument in an order the state fixes (Fisher–Yates). */
    private static final class Permute extends Fn {
        private static final ItemType.FunctionTest SIGNATURE = new ItemType.FunctionTest(List.of(SequenceType.ANY), SequenceType.ANY);
        private final long state;

        Permute(long state) { this.state = state; }

        @Override QName name() { return null; }

        @Override public int arity() { return 1; }

        @Override public ItemType.FunctionTest signature() { return SIGNATURE; }

        @Override
        Sequence once(Ctx c, Sequence[] args, int at) {
            List<Item> items = new ArrayList<>();
            SequenceIterator it = args[0].iterate();
            for (Item i; (i = it.next()) != null; ) {
                c.run.tick();
                items.add(i);
            }
            c.run.chargeBuilt(16L * items.size());
            long s = mix(state ^ 0x5851f42d4c957f2dL);
            for (int i = items.size() - 1; i > 0; i--) {
                s = step(s);
                int j = (int) Math.floorMod(s, (long) i + 1);
                Item t = items.get(i);
                items.set(i, items.get(j));
                items.set(j, t);
            }
            return items.isEmpty() ? Items.EMPTY : Items.of(items);
        }
    }
}
