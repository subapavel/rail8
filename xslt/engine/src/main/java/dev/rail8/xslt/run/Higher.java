package dev.rail8.xslt.run;

import dev.rail8.xslt.xdm.ArrayItem;
import dev.rail8.xslt.xdm.AtomicValue;
import dev.rail8.xslt.xdm.BooleanValue;
import dev.rail8.xslt.xdm.FunctionItem;
import dev.rail8.xslt.xdm.IntegerValue;
import dev.rail8.xslt.xdm.Item;
import dev.rail8.xslt.xdm.Items;
import dev.rail8.xslt.xdm.MapItem;
import dev.rail8.xslt.xdm.QName;
import dev.rail8.xslt.xdm.QNameValue;
import dev.rail8.xslt.xdm.Sequence;
import dev.rail8.xslt.xdm.SequenceIterator;
import dev.rail8.xslt.xdm.StringValue;
import dev.rail8.xslt.xdm.XdmError;

import java.util.ArrayList;
import java.util.Iterator;
import dev.rail8.xslt.ir.Callable;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

import static dev.rail8.xslt.run.Builtin.FOCUS;
import static dev.rail8.xslt.run.Builtin.PURE;
import static dev.rail8.xslt.run.Functions.array;
import static dev.rail8.xslt.run.Functions.collation;
import static dev.rail8.xslt.run.Functions.function;
import static dev.rail8.xslt.run.Functions.map;

/** The higher-order functions, and the functions on maps and arrays. */
final class Higher {

    private Higher() { }

    static Sequence call(FunctionItem f, Ctx c, int at, Sequence... args) {
        return Fn.call(f, c, args, at);
    }

    static boolean test(FunctionItem f, Ctx c, int at, Sequence arg) {
        Sequence r = call(f, c, at, arg);
        Item i = r.first();
        if (!(i instanceof BooleanValue b) || r.count() != 1) {
            throw Errors.type("XPTY0004", "the predicate must return one xs:boolean", at);
        }
        return b.value();
    }

    /**
     * {@code fn:function-lookup}: a built-in function bound to the focus of the lookup, or a constructor function that
     * resolves a QName's prefix with {@code namespaces} (none when null).
     */
    static Builtin.Impl lookup(UnaryOperator<String> namespaces) { return lookup(namespaces, null, null); }

    /**
     * As {@link #lookup(UnaryOperator)}, a function the built-ins do not have looked up with {@code more}, and a built-in
     * function found bound by {@code bind} to the static context of the lookup (each when not null).
     */
    static Builtin.Impl lookup(UnaryOperator<String> namespaces, BiFunction<QName, Integer, Callable> more,
                               UnaryOperator<Builtin> bind) {
        return (c, a, at) -> {
            QName name = ((QNameValue) a[0].first()).name();
            long arity = Functions.integer(a[1]);
            if (arity < 0 || arity > 1024) return Items.EMPTY;
            Callable f = Library.INSTANCE.lookup(name, (int) arity);
            if (f == null && more != null) f = more.apply(name, (int) arity);
            if (f == null) {
                if (name.uri().equals(dev.rail8.xslt.xdm.Namespaces.XS) && arity == 1) return Constructors.function(name, namespaces);
                return Items.EMPTY;
            }
            if (f instanceof Fn fn) return fn;
            Builtin b = (Builtin) f;
            // function-lookup found by function-lookup looks up with the same namespaces
            if (arity == 2 && name.local().equals("function-lookup") && name.uri().equals(dev.rail8.xslt.xdm.Namespaces.FN)) {
                b = b.with(lookup(namespaces, more, bind));
            } else if (bind != null) {
                b = bind.apply(b);
            }
            return new Fn.Named(b, c.item, c.pos, c.size);
        };
    }

    static void register(Library l) {
        l.add("fn:function-lookup(xs:QName, xs:integer) as function(*)?", FOCUS, lookup(null));
        l.add("fn:function-name(function(*)) as xs:QName?", PURE, (c, a, at) -> {
            QName n = Fn.nameOf(function(a[0]));
            return n == null ? Items.EMPTY : QNameValue.of(n);
        });
        l.add("fn:function-arity(function(*)) as xs:integer", PURE, (c, a, at) -> IntegerValue.of(function(a[0]).arity()));
        l.add("fn:for-each(item()*, function(item()) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[1]);
            List<Item> out = new ArrayList<>();
            SequenceIterator it = a[0].iterate();
            for (Item x; (x = it.next()) != null; ) append(out, call(f, c, at, x), c);
            return Functions.ofList(out, c);
        });
        l.add("fn:filter(item()*, function(item()) as xs:boolean) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[1]);
            List<Item> out = new ArrayList<>();
            SequenceIterator it = a[0].iterate();
            for (Item x; (x = it.next()) != null; ) if (test(f, c, at, x)) out.add(x);
            return Functions.ofList(out, c);
        });
        l.add("fn:fold-left(item()*, item()*, function(item()*, item()) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            Sequence acc = a[1];
            SequenceIterator it = a[0].iterate();
            for (Item x; (x = it.next()) != null; ) acc = call(f, c, at, acc, x);
            return acc;
        });
        l.add("fn:fold-right(item()*, item()*, function(item(), item()*) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            List<Item> items = Functions.list(a[0], c);
            Sequence acc = a[1];
            for (int i = items.size() - 1; i >= 0; i--) acc = call(f, c, at, items.get(i), acc);
            return acc;
        });
        l.add("fn:for-each-pair(item()*, item()*, function(item(), item()) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            List<Item> out = new ArrayList<>();
            SequenceIterator x = a[0].iterate();
            SequenceIterator y = a[1].iterate();
            for (Item i, j; (i = x.next()) != null && (j = y.next()) != null; ) append(out, call(f, c, at, i, j), c);
            return Functions.ofList(out, c);
        });
        l.add("fn:sort(item()*) as item()*", 0, (c, a, at) -> sort(a[0], null, Collation.CODEPOINT, c, at));
        l.add("fn:sort(item()*, xs:string?) as item()*", 0, (c, a, at) -> sort(a[0], null, sortCollation(a[1], Collation.CODEPOINT, c, at), c, at));
        l.add("fn:sort(item()*, xs:string?, function(item()) as xs:anyAtomicType*) as item()*", 0,
                (c, a, at) -> sort(a[0], function(a[2]), sortCollation(a[1], Collation.CODEPOINT, c, at), c, at));
        l.add("fn:apply(function(*), array(*)) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[0]);
            ArrayItem args = array(a[1]);
            if (args.size() != f.arity()) throw Errors.type("FOAP0001", "fn:apply was given " + args.size() + " arguments for arity " + f.arity(), at);
            Sequence[] list = new Sequence[(int) args.size()];
            Iterator<Sequence> m = args.members();
            for (int i = 0; i < list.length; i++) list[i] = m.next();
            return Fn.call(f, c, list, at);
        });

        maps(l);
        arrays(l);
    }

    private static void append(List<Item> out, Sequence s, Ctx c) {
        SequenceIterator it = s.iterate();
        for (Item x; (x = it.next()) != null; ) {
            c.run.tick();
            out.add(x);
        }
    }

    /** The collation a sort's argument names, or {@code otherwise}, the default collation, when it is empty. */
    static Collation sortCollation(Sequence s, Collation otherwise, Ctx c, int at) {
        return s.isEmpty() ? otherwise : collation(s, c, at);
    }

    /** Sorts by the atomized items or by the keys {@code key} gives, stably, as {@code fn:sort} orders. */
    static Sequence sort(Sequence s, FunctionItem key, Collation k, Ctx c, int at) {
        List<Item> items = Functions.list(s, c);
        List<Sequence> keys = new ArrayList<>(items.size());
        for (Item i : items) {
            Sequence v = key == null ? i : call(key, c, at, i);
            keys.add(c.hold(Values.atomize(v.iterate(), at)));
        }
        Integer[] order = new Integer[items.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        int zone = c.env.implicitZone();
        c.run.charge(order.length * (long) (33 - Integer.numberOfLeadingZeros(Math.max(order.length, 1))));
        java.util.Arrays.sort(order, (x, y) -> compareKeys(keys.get(x), keys.get(y), zone, k, at));
        List<Item> out = new ArrayList<>(order.length);
        for (Integer i : order) out.add(items.get(i));
        return Functions.ofList(out, c);
    }

    private static int compareKeys(Sequence a, Sequence b, int zone, Collation k, int at) {
        SequenceIterator x = a.iterate();
        SequenceIterator y = b.iterate();
        while (true) {
            Item i = x.next();
            Item j = y.next();
            if (i == null) return j == null ? 0 : -1;
            if (j == null) return 1;
            AtomicValue u = (AtomicValue) i;
            AtomicValue v = (AtomicValue) j;
            if (u.type() == dev.rail8.xslt.xdm.BuiltInType.UNTYPED_ATOMIC) u = StringValue.of(u.stringValue());
            if (v.type() == dev.rail8.xslt.xdm.BuiltInType.UNTYPED_ATOMIC) v = StringValue.of(v.stringValue());
            boolean nu = Values.isNaN(u);
            boolean nv = Values.isNaN(v);
            if (nu || nv) {
                if (nu && nv) continue;
                return nu ? -1 : 1;
            }
            int r;
            try {
                r = Values.compare(u, v, true, zone, k, at);
            } catch (XdmError e) {
                throw Errors.type("XPTY0004", "the sort keys cannot be compared", at);
            }
            if (r != 0) return r;
        }
    }

    // ----- maps

    private static void maps(Library l) {
        l.add("map:merge(map(*)*) as map(*)", PURE, (c, a, at) -> merge(a[0], "use-first", c, at));
        l.add("map:merge(map(*)*, map(*)) as map(*)", PURE, (c, a, at) -> {
            Sequence d = map(a[1]).get(StringValue.of("duplicates"));
            String mode = "use-first";
            if (d != null) {
                AtomicValue v = Values.atomizeOne(d.iterate(), at);
                mode = v == null ? "" : v.stringValue();
                if (!List.of("reject", "use-first", "use-last", "use-any", "combine").contains(mode) || d.count() != 1
                        || !(v instanceof StringValue)) {
                    throw Errors.type("FOJS0005", "the duplicates option is not valid", at);
                }
            }
            return merge(a[0], mode, c, at);
        });
        l.add("map:size(map(*)) as xs:integer", PURE, (c, a, at) -> IntegerValue.of(map(a[0]).size()));
        l.add("map:keys(map(*)) as xs:anyAtomicType*", PURE, (c, a, at) -> c.hold(map(a[0]).keys()));
        l.add("map:contains(map(*), xs:anyAtomicType) as xs:boolean", PURE,
                (c, a, at) -> BooleanValue.of(map(a[0]).contains((AtomicValue) a[1].first())));
        l.add("map:get(map(*), xs:anyAtomicType) as item()*", PURE, (c, a, at) -> {
            Sequence v = map(a[0]).get((AtomicValue) a[1].first());
            return v == null ? Items.EMPTY : v;
        });
        l.add("map:find(item()*, xs:anyAtomicType) as array(*)", PURE, (c, a, at) -> {
            List<Sequence> out = new ArrayList<>();
            find(a[0], (AtomicValue) a[1].first(), out, c);
            c.run.chargeBuilt(48L * out.size());
            return ArrayItem.of(out);
        });
        l.add("map:put(map(*), xs:anyAtomicType, item()*) as map(*)", PURE, (c, a, at) -> {
            c.run.chargeBuilt(96);
            return map(a[0]).put((AtomicValue) a[1].first(), a[2]);
        });
        l.add("map:entry(xs:anyAtomicType, item()*) as map(*)", PURE, (c, a, at) -> {
            c.run.chargeBuilt(96);
            return MapItem.EMPTY.put((AtomicValue) a[0].first(), a[1]);
        });
        l.add("map:remove(map(*), xs:anyAtomicType*) as map(*)", PURE, (c, a, at) -> {
            MapItem m = map(a[0]);
            SequenceIterator it = a[1].iterate();
            for (Item k; (k = it.next()) != null; ) {
                c.run.tick();
                m = m.remove((AtomicValue) k);
            }
            return m;
        });
        l.add("map:for-each(map(*), function(xs:anyAtomicType, item()*) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[1]);
            List<Item> out = new ArrayList<>();
            List<AtomicValue> keys = new ArrayList<>();
            List<Sequence> values = new ArrayList<>();
            map(a[0]).forEach((k, v) -> {
                keys.add(k);
                values.add(v);
            });
            for (int i = 0; i < keys.size(); i++) append(out, call(f, c, at, keys.get(i), values.get(i)), c);
            return Functions.ofList(out, c);
        });
    }

    private static Sequence merge(Sequence maps, String mode, Ctx c, int at) {
        MapItem out = MapItem.EMPTY;
        SequenceIterator it = maps.iterate();
        for (Item x; (x = it.next()) != null; ) {
            MapItem m = (MapItem) x;
            List<AtomicValue> keys = new ArrayList<>();
            List<Sequence> values = new ArrayList<>();
            m.forEach((k, v) -> {
                keys.add(k);
                values.add(v);
            });
            for (int i = 0; i < keys.size(); i++) {
                c.run.tick();
                c.run.chargeBuilt(64);
                AtomicValue k = keys.get(i);
                Sequence old = out.get(k);
                if (old == null) out = out.put(k, values.get(i));
                else switch (mode) {
                    case "reject" -> throw Errors.dynamic("FOJS0003", "map:merge found the key " + k.stringValue() + " twice", at);
                    case "use-last" -> out = out.put(k, values.get(i));
                    case "combine" -> {
                        List<Item> both = new ArrayList<>();
                        append(both, old, c);
                        append(both, values.get(i), c);
                        out = out.put(k, Functions.ofList(both, c));
                    }
                    default -> { }
                }
            }
        }
        return out;
    }

    /** Every value of {@code key} in the maps among {@code s} and inside its maps and arrays, depth first, without recursion. */
    private static void find(Sequence s, AtomicValue key, List<Sequence> out, Ctx c) {
        java.util.ArrayDeque<SequenceIterator> stack = new java.util.ArrayDeque<>();
        stack.push(s.iterate());
        while (!stack.isEmpty()) {
            Item x = stack.peek().next();
            if (x == null) {
                stack.pop();
                continue;
            }
            c.run.tick();
            if (x instanceof MapItem m) {
                Sequence v = m.get(key);
                if (v != null) out.add(v);
                List<Item> values = new ArrayList<>();
                m.forEach((k, w) -> appendAll(values, w));
                stack.push(Sequences.iterate(values));
            } else if (x instanceof ArrayItem arr) {
                List<Item> values = new ArrayList<>();
                for (Iterator<Sequence> i = arr.members(); i.hasNext(); ) appendAll(values, i.next());
                stack.push(Sequences.iterate(values));
            }
        }
    }

    private static void appendAll(List<Item> out, Sequence s) {
        SequenceIterator it = s.iterate();
        for (Item x; (x = it.next()) != null; ) out.add(x);
    }

    // ----- arrays

    private static void arrays(Library l) {
        l.add("array:size(array(*)) as xs:integer", PURE, (c, a, at) -> IntegerValue.of(array(a[0]).size()));
        l.add("array:get(array(*), xs:integer) as item()*", PURE, (c, a, at) -> Fn.member(array(a[0]), (IntegerValue) a[1].first(), at));
        l.add("array:put(array(*), xs:integer, item()*) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            long i = index(arr, a[1], at, false);
            c.run.chargeBuilt(64);
            return arr.put(i, a[2]);
        });
        l.add("array:append(array(*), item()*) as array(*)", PURE, (c, a, at) -> {
            c.run.chargeBuilt(64);
            return array(a[0]).append(a[1]);
        });
        l.add("array:subarray(array(*), xs:integer) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            long s = start(arr, a[1], at);
            return slice(arr, s, arr.size() - s, at, c);
        });
        l.add("array:subarray(array(*), xs:integer, xs:integer) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            long s = start(arr, a[1], at);
            long n = Functions.integer(a[2]);
            if (n < 0) throw Errors.dynamic("FOAY0002", "array:subarray was given a negative length", at);
            return slice(arr, s, n, at, c);
        });
        l.add("array:remove(array(*), xs:integer*) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            java.util.TreeSet<Long> drop = new java.util.TreeSet<>();
            SequenceIterator it = a[1].iterate();
            for (Item x; (x = it.next()) != null; ) drop.add(index(arr, x, at, false));
            for (Long i : drop.descendingSet()) {
                c.run.tick();
                arr = arr.removeAt(i);
            }
            return arr;
        });
        l.add("array:insert-before(array(*), xs:integer, item()*) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            long i = index(arr, a[1], at, true);
            c.run.chargeBuilt(64);
            return arr.insert(i, a[2]);
        });
        l.add("array:head(array(*)) as item()*", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            if (arr.size() == 0) throw Errors.dynamic("FOAY0001", "array:head of an empty array", at);
            return arr.get(0);
        });
        l.add("array:tail(array(*)) as array(*)", PURE, (c, a, at) -> {
            ArrayItem arr = array(a[0]);
            if (arr.size() == 0) throw Errors.dynamic("FOAY0001", "array:tail of an empty array", at);
            return slice(arr, 1, arr.size() - 1, at, c);
        });
        l.add("array:reverse(array(*)) as array(*)", PURE, (c, a, at) -> {
            List<Sequence> m = members(array(a[0]), c);
            return ArrayItem.of(m.reversed());
        });
        l.add("array:join(array(*)*) as array(*)", PURE, (c, a, at) -> {
            List<Sequence> out = new ArrayList<>();
            SequenceIterator it = a[0].iterate();
            for (Item x; (x = it.next()) != null; ) out.addAll(members((ArrayItem) x, c));
            return ArrayItem.of(out);
        });
        l.add("array:for-each(array(*), function(item()*) as item()*) as array(*)", 0, (c, a, at) -> {
            FunctionItem f = function(a[1]);
            List<Sequence> out = new ArrayList<>();
            for (Sequence m : members(array(a[0]), c)) out.add(c.hold(call(f, c, at, m)));
            return ArrayItem.of(out);
        });
        l.add("array:filter(array(*), function(item()*) as xs:boolean) as array(*)", 0, (c, a, at) -> {
            FunctionItem f = function(a[1]);
            List<Sequence> out = new ArrayList<>();
            for (Sequence m : members(array(a[0]), c)) if (test(f, c, at, m)) out.add(m);
            return ArrayItem.of(out);
        });
        l.add("array:fold-left(array(*), item()*, function(item()*, item()*) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            Sequence acc = a[1];
            for (Sequence m : members(array(a[0]), c)) acc = call(f, c, at, acc, m);
            return acc;
        });
        l.add("array:fold-right(array(*), item()*, function(item()*, item()*) as item()*) as item()*", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            List<Sequence> m = members(array(a[0]), c);
            Sequence acc = a[1];
            for (int i = m.size() - 1; i >= 0; i--) acc = call(f, c, at, m.get(i), acc);
            return acc;
        });
        l.add("array:for-each-pair(array(*), array(*), function(item()*, item()*) as item()*) as array(*)", 0, (c, a, at) -> {
            FunctionItem f = function(a[2]);
            List<Sequence> x = members(array(a[0]), c);
            List<Sequence> y = members(array(a[1]), c);
            List<Sequence> out = new ArrayList<>();
            for (int i = 0; i < Math.min(x.size(), y.size()); i++) out.add(c.hold(call(f, c, at, x.get(i), y.get(i))));
            return ArrayItem.of(out);
        });
        l.add("array:sort(array(*)) as array(*)", 0, (c, a, at) -> sortArray(array(a[0]), null, Collation.CODEPOINT, c, at));
        l.add("array:sort(array(*), xs:string?) as array(*)", 0,
                (c, a, at) -> sortArray(array(a[0]), null, sortCollation(a[1], Collation.CODEPOINT, c, at), c, at));
        l.add("array:sort(array(*), xs:string?, function(item()*) as xs:anyAtomicType*) as array(*)", 0,
                (c, a, at) -> sortArray(array(a[0]), function(a[2]), sortCollation(a[1], Collation.CODEPOINT, c, at), c, at));
        l.add("array:flatten(item()*) as item()*", PURE, (c, a, at) -> {
            List<Item> out = new ArrayList<>();
            flatten(a[0], out, c);
            return Functions.ofList(out, c);
        });
    }

    private static List<Sequence> members(ArrayItem a, Ctx c) {
        List<Sequence> out = new ArrayList<>((int) a.size());
        for (Iterator<Sequence> m = a.members(); m.hasNext(); ) {
            c.run.tick();
            out.add(m.next());
        }
        c.run.chargeBuilt(16L * out.size());
        return out;
    }

    /** The items of {@code s} with every array replaced by its members, flattened in turn, without recursion. */
    private static void flatten(Sequence s, List<Item> out, Ctx c) {
        java.util.ArrayDeque<Object> stack = new java.util.ArrayDeque<>();
        stack.push(s.iterate());
        while (!stack.isEmpty()) {
            Object top = stack.peek();
            if (top instanceof SequenceIterator it) {
                Item x = it.next();
                if (x == null) {
                    stack.pop();
                    continue;
                }
                c.run.tick();
                if (x instanceof ArrayItem arr) stack.push(arr.members());
                else out.add(x);
            } else {
                @SuppressWarnings("unchecked")
                Iterator<Sequence> m = (Iterator<Sequence>) top;
                if (m.hasNext()) stack.push(m.next().iterate());
                else stack.pop();
            }
        }
    }

    /** The 0-based index of position {@code p}, from 1; FOAY0001 outside the array (its end allowed when {@code end}). */
    private static long index(ArrayItem a, Sequence p, int at, boolean end) {
        IntegerValue i = (IntegerValue) p.first();
        long max = end ? a.size() + 1 : a.size();
        if (!i.isLong() || i.longValue() < 1 || i.longValue() > max) {
            throw Errors.dynamic("FOAY0001", "array index " + i.stringValue() + " is outside 1 to " + max, at);
        }
        return i.longValue() - 1;
    }

    private static long start(ArrayItem a, Sequence p, int at) {
        IntegerValue i = (IntegerValue) p.first();
        if (!i.isLong() || i.longValue() < 1 || i.longValue() > a.size() + 1) {
            throw Errors.dynamic("FOAY0001", "array index " + i.stringValue() + " is outside 1 to " + (a.size() + 1), at);
        }
        return i.longValue() - 1;
    }

    private static ArrayItem slice(ArrayItem a, long from, long n, int at, Ctx c) {
        if (from + n > a.size()) throw Errors.dynamic("FOAY0001", "the subarray passes the end of the array", at);
        c.run.charge(1 + n / 16);
        return a.slice(from, from + n);
    }

    static Sequence sortArray(ArrayItem a, FunctionItem key, Collation k, Ctx c, int at) {
        List<Sequence> m = members(a, c);
        List<Sequence> keys = new ArrayList<>(m.size());
        for (Sequence s : m) keys.add(c.hold(Values.atomize((key == null ? s : call(key, c, at, s)).iterate(), at)));
        Integer[] order = new Integer[m.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        int zone = c.env.implicitZone();
        java.util.Arrays.sort(order, (x, y) -> compareKeys(keys.get(x), keys.get(y), zone, k, at));
        List<Sequence> out = new ArrayList<>(order.length);
        for (Integer i : order) out.add(m.get(i));
        return ArrayItem.of(out);
    }
}
