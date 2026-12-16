# Deviations of the XSLT engine

Behaviours where the engine differs on purpose from what a W3C Recommendation says, each with its reason and the
conformance cases that show it. A difference not listed here is a bug.

## XML parser

### Declarations after a skipped parameter-entity reference are used

XML 1.0 section 5.1 tells a processor that does not read an external parameter entity not to use the ENTITY and ATTLIST
declarations that follow a reference to it, unless the document is `standalone="yes"`. The engine never reads an
external parameter entity: the reference is skipped, and the declarations after it are read and used as if it were
absent. The XML step of the platform has always behaved so, and documents that rely on it keep their defaults and
entities.

### A reference to an undeclared entity is an error

XML 1.0 section 4.1, "Entity Declared", makes a reference to an undeclared general entity a validity error only, which a
processor that does not validate passes over, in a document that has an external DTD subset or a parameter-entity
reference and is not `standalone="yes"`. The engine rejects every such reference (`NOT_WELL_FORMED`, rule
`ENTITY_DECLARED`): in content, in an attribute value and in an attribute default, whatever `standalone` says and
whatever was skipped before it. Passing over the reference would drop content without an error.

Conformance cases, rejected by the engine and so in the pass list: `eduni/rmt-e3e-13`, `sun/not-sa03`.

### The external DTD subset is not read

XML 1.0 and 1.1 section 5.1 let a processor that does not validate leave the external DTD subset unread. The engine never
reads it, so an error inside it is not seen.

Conformance case that cannot pass: `ibm/ibm-1-1-not-wf-P77-ibm77n14.xml`, whose only error is in its external DTD.

## Evaluation

### A run limit ends the run, with an error of its own

A run has finite limits of fuel, time, blocked input, call depth and built bytes. A run that reaches one ends with a
`LIMIT` error whose code, in the namespace `urn:rail8:xslt`, names the limit (`LIMIT-FUEL`, `LIMIT-TIME`, `LIMIT-IO`,
`LIMIT-FRAMES`, `LIMIT-BUILT`). It is not one of the error codes of XPath 3.1, not even `XPDY0130` where that code would
fit, and `xsl:catch` cannot catch it: a limit protects the node that runs the transformation, and a stylesheet that could
catch it could run on past it.
