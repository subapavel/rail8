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

XSLT 3.0 cases that fail for it: `copy-1201`, `copy-1202`, `include-0101` and `whitespace-011`, whose stylesheet modules
use entities declared in an external DTD subset or an external parameter entity; and `number-4501`, whose source document
declares its ID attribute in an external DTD subset, so that `id()` in the `count` pattern of `xsl:number` finds nothing.

### A reference to an external general entity is an error

XML 1.0 section 4.4.3, "Included If Validating", lets a processor that does not validate leave an external parsed entity
unread, as long as it tells the application. The engine never reads one, and a reference to it in content is an error,
so that no content is dropped without one: `INPUT` in a source document, XTSE0165 in a stylesheet module. XSLT 3.0 cases
that fail for it: `copy-1301` and `copy-1401` (in the source document) and `use-when-0136` (in a stylesheet module).

## Evaluation

### A run limit ends the run, with an error of its own

A run has finite limits of fuel, time, blocked input and output, call depth, built bytes, output bytes and output
parts. A run that reaches one ends with a `LIMIT` error whose code, in the namespace `urn:rail8:xslt`, names the limit
(`LIMIT-FUEL`, `LIMIT-TIME`, `LIMIT-IO`, `LIMIT-FRAMES`, `LIMIT-BUILT`, `LIMIT-OUTPUT`, `LIMIT-PARTS`). It is not one of the error codes of XPath 3.1, not even `XPDY0130` where that code would
fit, and `xsl:catch` cannot catch it: a limit protects the node that runs the transformation, and a stylesheet that could
catch it could run on past it.
A regular expression past one of the bounds of the engine's regex package (its length, nesting, program size, the steps
and stack of a pattern only the backtracking matcher can run) ends the run the same way with `LIMIT-REGEX`, or the build
when the pattern is a constant.

### The result of `fn:analyze-string` is untyped

F&O 3.1 gives the elements and attributes that `fn:analyze-string` returns the types of its schema for the result, in a
processor that is schema-aware. The engine builds no typed tree yet: the result is untyped, as in a processor that is not
schema-aware, and its `nr` attributes are `xs:untypedAtomic`.

Conformance cases that cannot pass yet: `fn-analyze-string/analyzeString-020` and `analyzeString-021`, which ask for the
types.

### `fn:parse-xml` and `fn:parse-xml-fragment` read no external entity

F&O 3.1 sections 14.6.1 and 14.6.2 leave it to the processor whether the text's DTD and external entities are read. The
engine reads the text it is given and nothing else, as it does for every document: a reference to an external entity is
`FODC0006`, as the text is not well-formed without it.

Conformance case that cannot pass: `fn-parse-xml/parse-xml-010`, whose entity is a file next to the test.

### The collations of the Unicode Collation Algorithm are not recognized

XSLT 3.0 section 13.4 and F&O 3.1 section 5.3.3 make every processor recognize the collation URIs of the Unicode
Collation Algorithm, though not support every tailoring. The engine has two collations, the Unicode codepoint collation
and the HTML ASCII case-insensitive collation, and no UCA yet: a UCA URI is one it does not recognize, and gets the error
the Recommendations give for that (`XTDE1035` on `xsl:sort`, `XTDE1110` on `xsl:for-each-group`, `XTSE1210` on
`xsl:key`, `XTSE0125` in `default-collation`, `FOCH0002` in a function), whatever its `fallback` parameter says: no
string is ever put in another order than the one its collation names. XSLT 3.0 cases that cannot run for it: those of
`collations` whose environment declares a UCA collation.

### `case-order` leaves the order of `xsl:sort` as it is

XSLT 3.0 section 13.1.3 says that a collation chosen for `case-order="upper-first"` (or `lower-first`), with no
`collation` attribute, should put upper-case (or lower-case) letters first where two strings differ only in case. The
engine has no such collation: the attribute is checked and the strings are compared by the default collation. Where
section 13.1.3 lets a processor choose (no `collation`, `lang` or `case-order`), the engine also uses the default
collation in scope; and for `lang`, which names a language the engine has no collation for, it does what the section
allows for a language a processor does not support, as if the attribute were omitted.

### Numbering in a language the engine has no words for is in English

XSLT 3.0 section 12.4 leaves the languages of `xsl:number` to the processor, and so does F&O 3.1 for
`fn:format-integer`. The engine has words and ordinals in English, German, French and Italian, picked by the language's
primary subtag (`de-AT` is German, as the section allows by removing suffixes); any other language is written as if
`lang` were omitted, in English. Saxon-HE writes English in every language, so in German, French and Italian the two
differ; both conform. For example, `format-integer(3, 'w', 'de')` is `drei` in the engine, as the W3C XSLT 3.0 cases
`number-0802`, `number-0812` and `number-2506` expect, and `three` in Saxon-HE; `format-integer(1, '1;o', 'de')` is `1.`
in the engine and `1st` in Saxon-HE.

### A numbering token of another character one counts on by Unicode names

F&O 3.1 section 4.6.1 lets a processor choose how a format token that is neither a decimal digit nor a letter it
knows numbers: for a character whose numeric value is one, the engine writes the characters whose Unicode names count
on from it (`Ⅰ` gives `Ⅰ Ⅱ Ⅲ` to `Ⅻ`, COPTIC EPACT DIGIT ONE gives the Coptic epact digits), as the W3C XSLT 3.0
cases expect, and decimal digits past the last such character. Saxon-HE counts only a short list of sequences, such as
the circled numbers, and writes decimal digits for every other one; both conform. For example,
`format-integer(3, 'Ⅰ')` is `Ⅲ` in the engine and `3` in Saxon-HE. The engine reads the JDK's Unicode names as it
compiles a stylesheet whose picture may need them.

### Upper-case Greek numbering has 24 letters

F&O 3.1 section 4.6.1 numbers by the token `Α` with the upper-case Greek alphabet, which has 24 letters. The engine
writes `Α` to `Ω` for 1 to 24, then `ΑΑ` for 25. Saxon-HE counts U+03A2, a code point with no character between `Ρ`
and `Σ`, as the eighteenth letter: `format-integer(18, 'Α')` is `Σ` in the engine and U+03A2 in Saxon-HE. The
lower-case alphabet, where U+03C2 is the final sigma `ς`, agrees in both.

## Serializer

Where Serialization 3.1 leaves the layout to the implementation (line breaks and indentation, the order of a map's
entries, how the adaptive method writes a value), the engine writes what Saxon-HE 12.5, the processor of today's `xslt`
step, writes. The differences from Saxon below are the cases where the engine follows the Recommendation and Saxon does
not, or where the Recommendation leaves the choice open and the engine chose otherwise.

### `fn:serialize` does not indent html and xhtml by default

F&O 3.1 gives `indent` the default false in `fn:serialize`, for every method. Saxon indents the html and xhtml methods
when the parameters do not name `indent`; the engine does not.

### A map's entries are written in the engine's order

The json and adaptive methods write a map's entries in the order the engine's maps keep them, which is not Saxon's.
Both orders are implementation-dependent.

### `standalone` without the XML declaration is an error

With `standalone` set to yes or no and `omit-xml-declaration` true, the engine raises SEPM0009, as Serialization 3.1
says. Saxon writes no declaration and raises nothing.

### Version 1.1 with a `doctype-system` needs the XML declaration

With `version` 1.1, `doctype-system` set and `omit-xml-declaration` true, the engine raises SEPM0009, as Serialization
3.1 says. Saxon writes the document without the declaration.

### An unknown output method is SEPM0016

An output method the engine does not know, a name with no prefix outside the six methods or a name in a namespace, is
SEPM0016 in `fn:serialize`. Saxon raises its own code, SXCH0004.

### The method may be an xs:QName

F&O 3.1 types the `method` entry of the parameter map as `xs:string` or `xs:QName`. The engine takes both; Saxon takes
only a string and raises XPTY0004 for a QName.

### An empty `item-separator` is absent

F&O 3.1 types `item-separator` as `xs:string?`, and an empty sequence is the parameter left absent. Saxon raises
XPTY0004 for it.

### The html method writes C0 controls and DEL as character references

The characters U+0001 to U+001F other than tab, line feed and carriage return, and U+007F, cannot appear as themselves
in HTML. The html method writes them as hexadecimal character references; Saxon writes them as they are.

### JSON escapes U+001F

The json method escapes every character below U+0020, as RFC 8259 requires. Saxon writes U+001F as it is.
