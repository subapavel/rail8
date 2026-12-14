package dev.rail8.xslt.xdm;

/** What an axis step selects among the nodes of its axis: nodes by name, or nodes of a kind. */
public sealed interface NodeTest permits NodeTest.NameTest, ItemType.KindTest {

    /**
     * Nodes of the axis's principal kind by name: {@code uri} null for any namespace, {@code local} null for any local
     * name; both null for {@code *}.
     */
    record NameTest(String uri, String local) implements NodeTest {

        @Override
        public String toString() {
            if (uri == null) return local == null ? "*" : "*:" + local;
            return "Q{" + uri + "}" + (local == null ? "*" : local);
        }
    }
}
