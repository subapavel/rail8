package dev.rail8.jq.query.run;

/** A path format for tests of passes that never run one: each method throws. */
public final class InertPaths implements PathFormat {
  /** A new format, an identity of its own. */
  public InertPaths() {}

  @Override
  public Object value(RunState s, Path p) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public FilterException invalid(RunState s, Object result) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Edit modify(RunState s, Object root) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Edit assign(RunState s, Object root) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Object enter(RunState s, Owner o, Object level, boolean inPlaceAbove) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Object put(RunState s, Owner o, Object entered, Object key, Object v) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Object keep(RunState s, Object deletes, Path p) {
    throw new AssertionError("a pass ran the format");
  }

  @Override
  public Object end(RunState s, Owner o, Object root, Object deletes) {
    throw new AssertionError("a pass ran the format");
  }
}
