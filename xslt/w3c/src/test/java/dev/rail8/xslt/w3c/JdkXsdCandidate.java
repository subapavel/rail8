package dev.rail8.xslt.w3c;

import org.w3c.dom.Element;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;

/**
 * The XSD suite's baseline: the JDK's XSD 1.0 validator, the one the platform's {@code xsd} step validates with today.
 * Saxon-HE has no validator. Schemas and instances are read from the suite's files only; a document they name elsewhere is
 * an error, as the run reads nothing from the network.
 */
public final class JdkXsdCandidate implements Candidate {

    @Override public String name() { return "JDK " + Runtime.version() + " XSD 1.0 validator"; }

    @Override public Outcome xpath(Catalog.Case c) throws NotRun { throw new NotRun("the JDK's validator evaluates no XPath case"); }

    @Override public Outcome xslt(Catalog.Case c) throws NotRun { throw new NotRun("the JDK's validator runs no stylesheet case"); }

    @Override
    public Outcome xsd(Catalog.Case c) throws NotRun {
        Errors errors = new Errors();
        Schema schema;
        try {
            schema = schema(c, errors);
        } catch (SAXException e) {
            errors.note(e);
            schema = null;
        }
        if (c.element().getLocalName().equals("schemaTest")) return errors.validity();
        if (schema == null || errors.first != null) return new Outcome.Raised("schema", "the group's schema is not valid: " + errors.first);
        List<Path> instance = Catalog.documents(c.element(), c.setFile());
        if (instance.size() != 1) throw new NotRun("an instance test with " + instance.size() + " instance documents");
        Validator validator = schema.newValidator();
        try {
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file");
            validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "file");
            validator.setErrorHandler(errors);
            validator.validate(new StreamSource(instance.getFirst().toFile()));
        } catch (SAXException e) {
            errors.note(e);
        } catch (IOException e) {
            return new Outcome.Raised("io", e.toString());
        }
        return errors.validity();
    }

    /** The schema of the case: its own documents for a schema test, its group's schema test's for an instance test. */
    private static Schema schema(Catalog.Case c, Errors errors) throws SAXException {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "file");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "file");
        factory.setErrorHandler(errors);
        Element test = c.element();
        if (!test.getLocalName().equals("schemaTest")) {
            test = Catalog.child((Element) test.getParentNode(), "schemaTest").orElse(null);
            if (test == null) return factory.newSchema();   // the instance's own schema hints
        }
        List<Path> documents = Catalog.documents(test, c.setFile());
        Source[] sources = new Source[documents.size()];
        for (int i = 0; i < sources.length; i++) sources[i] = new StreamSource(documents.get(i).toFile());
        return factory.newSchema(sources);
    }

    /** The first error the validator reported; warnings are not errors. */
    private static final class Errors implements ErrorHandler {
        String first;

        void note(Exception e) {
            if (first == null) first = String.valueOf(e.getMessage());
        }

        Outcome validity() {
            return new Outcome.Validity(first == null, first);
        }

        @Override public void warning(SAXParseException e) { }

        @Override public void error(SAXParseException e) { note(e); }

        @Override public void fatalError(SAXParseException e) throws SAXException {
            note(e);
            throw e;
        }
    }
}
