package dev.rail8.xslt.w3c;

/**
 * The engine as a candidate. The engine evaluates nothing yet, so every applicable case is not run; each later step of
 * the build replaces this with runs through the engine's public contract.
 */
public final class EngineCandidate implements Candidate {

    @Override public String name() { return "rail8"; }

    @Override public Outcome xpath(Catalog.Case c) throws NotRun { throw new NotRun("the engine evaluates no XPath yet"); }

    @Override public Outcome xslt(Catalog.Case c) throws NotRun { throw new NotRun("the engine runs no stylesheet yet"); }

    @Override public Outcome xsd(Catalog.Case c) throws NotRun { throw new NotRun("the engine validates nothing yet"); }
}
