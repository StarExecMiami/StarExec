package org.starexec.util;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Source;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.logger.StarLogger;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.ls.LSInput;
import org.w3c.dom.ls.LSResourceResolver;
import org.xml.sax.SAXException;

/**
 * Contains functionality shared between JobUtil, BatchUtil, and JobToXMLer
 *
 * @author Eric
 */
public class XMLUtil {
    private static final StarLogger log = StarLogger.getLogger(XMLUtil.class);

    /**
     * Where the bundled schemas live on the classpath.
     *
     * <p>{@code src/main/resources/schemas} is packaged into {@code WEB-INF/classes/schemas},
     * which is the one location carrying every schema this application validates against.
     * {@code webapp/public} is a second, hand-maintained copy served over HTTP for authors to
     * read, and it had drifted: {@code runSolverOnUploadBatchJobSchema.xsd} was missing from
     * it entirely, so the URL {@code JobXmlType.SOLVER_UPLOAD} named returned 404.
     */
    private static final String SCHEMA_CLASSPATH_DIR = "/schemas/";

    /**
     * The namespace every exported document is written in, and the one the bundled schemas
     * declare as their {@code targetNamespace}.
     *
     * <p>A namespace is an identifier, not a location: nothing is fetched from it, and this
     * class resolves schemas from the bundled set by name. It therefore must not depend on
     * where an instance is deployed. It used to: the schemas carried the Ant-era token
     * {@code @Web.URL@public/...}, which no Maven property substitutes, while the producers
     * stamped the live deployment URL, so an export could never validate against the schema
     * it shipped with and no two instances could exchange documents.
     *
     * <p>This value is the one {@code docs/API_GUIDE.md} already documents, and the one the
     * Ant-era starexec.org instances substituted, so documents exported from there validate
     * against these schemas unchanged.
     */
    public static final String SCHEMA_NAMESPACE_ROOT = "https://www.starexec.org/starexec/public/";

    /** The namespace of a space-hierarchy document. */
    public static final String SPACE_SCHEMA_NAMESPACE = SCHEMA_NAMESPACE_ROOT + "batchSpaceSchema.xsd";

    /** The namespace of a job document. */
    public static final String JOB_SCHEMA_NAMESPACE = SCHEMA_NAMESPACE_ROOT + "batchJobSchema.xsd";

    /**
     * The {@code xsi:schemaLocation} hint for a document: its namespace, then the file name a
     * reader can fetch beside it. Built from the namespace so the two halves cannot disagree,
     * as they did when the job export concatenated a root ending in {@code /} with a location
     * beginning with {@code /} and produced {@code .../starexec//public/...}.
     *
     * @param namespace the document's namespace
     * @return the two-part schemaLocation hint
     */
    public static String schemaLocationHint(String namespace) {
        return namespace + " " + namespace.substring(namespace.lastIndexOf('/') + 1);
    }

    /**
     * The root element of an exported space-hierarchy document.
     *
     * @param doc the document being built
     * @return a {@code tns:Spaces} element in the namespace {@code batchSpaceSchema.xsd} declares
     */
    public static Element createSpacesRoot(Document doc) {
        return createSchemaRoot(doc, SPACE_SCHEMA_NAMESPACE, "tns:Spaces");
    }

    /**
     * The root element of an exported job document.
     *
     * @param doc the document being built
     * @return a {@code tns:Jobs} element in the namespace {@code batchJobSchema.xsd} declares
     */
    public static Element createJobsRoot(Document doc) {
        return createSchemaRoot(doc, JOB_SCHEMA_NAMESPACE, "tns:Jobs");
    }

    /**
     * Stamps an export's root element with the namespace and schema hint its readers need.
     *
     * <p>Both exporters build this element and then recurse straight into database lookups, so
     * the namespace decision is only reachable in a test if it lives apart from the traversal
     * that follows it. It lives here for that reason, and because two copies of it are two
     * chances to disagree -- which is how the job export came to emit a doubled slash that the
     * space export did not.
     */
    private static Element createSchemaRoot(Document doc, String namespace, String qualifiedName) {
        Element root = doc.createElementNS(namespace, qualifiedName);
        root.setAttribute("xmlns:xsi", XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI);
        root.setAttribute("xsi:schemaLocation", schemaLocationHint(namespace));
        return root;
    }

    /**
     * The only schema documents this application will resolve, by file name.
     *
     * <p>An allowlist rather than a path derived from the reference. Both references this
     * class sees are server-side today -- {@code JobXmlType} builds one from the deployment
     * URL, and the other is the {@code schemaLocation} written into a bundled schema -- but
     * the first is assembled from operator-set environment variables, and neither should be
     * able to name a document outside this set. A reference selects a member of it and is
     * never used to build a classpath or filesystem path.
     */
    private static final Set<String> BUNDLED_SCHEMAS;

    static {
        Set<String> schemas = new HashSet<>();
        schemas.add("batchJobSchema.xsd");
        schemas.add("batchSpaceSchema.xsd");
        schemas.add("jobSchemaTypes.xsd");
        schemas.add("runSolverOnUploadBatchJobSchema.xsd");
        BUNDLED_SCHEMAS = Collections.unmodifiableSet(schemas);
    }

    /**
     * Resolves schema imports from the bundled copies and refuses everything else.
     *
     * <p>The shipped schemas used to declare their imports with an absolute
     * {@code schemaLocation} built from a deployment URL, which made validation fetch a schema
     * over HTTP from the running server -- and fail outright when that URL was never
     * substituted. Those locations are now relative file names, and this resolver satisfies
     * them from the packaged copies, so neither the network nor any substitution is involved.
     * Resolving by name does not change any document's namespace.
     *
     * <p>An unknown reference throws rather than returning null. JAXP defines a null result as
     * "resolve this the normal way", so returning null would hand the reference back to the
     * processor's own resolution -- which is the opposite of denying it. An exception from the
     * resolver aborts schema construction, which is the fail-closed answer.
     *
     * <p>That distinction is not academic: the external-access properties are the other half
     * of the control, and only {@link #validateAgainstSchema} verifies they took effect. This
     * resolver has to hold on its own for anything they do not cover -- notably an unexpected
     * {@code <xs:import>} added to a bundled schema, which is trusted input that no
     * instance-document test would exercise.
     */
    static final class BundledSchemaResolver implements LSResourceResolver {
        @Override
        public LSInput resolveResource(
                String type, String namespaceURI, String publicId, String systemId, String baseURI) {
            String name = bundledNameFor(systemId);
            if (name == null) {
                throw new UnresolvableSchemaReference(systemId, namespaceURI);
            }
            return new BundledSchemaInput(name, publicId, systemId, baseURI);
        }
    }

    /**
     * A schema reference outside the bundled set. Unchecked because {@link LSResourceResolver}
     * cannot declare one; {@link #validateAgainstSchema} catches it and turns it into a status.
     */
    static final class UnresolvableSchemaReference extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private UnresolvableSchemaReference(String systemId, String namespaceURI) {
            super("Refusing to resolve a schema resource outside the bundled set: systemId=" + systemId + " namespace="
                    + namespaceURI);
        }
    }

    /** An {@link LSInput} backed by a bundled classpath schema. */
    private static final class BundledSchemaInput implements LSInput {
        private final String name;
        private String publicId;
        private String systemId;
        private String baseURI;
        private String encoding = "UTF-8";
        private boolean certifiedText;

        private BundledSchemaInput(String name, String publicId, String systemId, String baseURI) {
            this.name = name;
            this.publicId = publicId;
            this.systemId = systemId;
            this.baseURI = baseURI;
        }

        @Override
        public InputStream getByteStream() {
            return XMLUtil.class.getResourceAsStream(SCHEMA_CLASSPATH_DIR + name);
        }

        @Override
        public Reader getCharacterStream() {
            return null;
        }

        @Override
        public void setCharacterStream(Reader characterStream) {}

        @Override
        public void setByteStream(InputStream byteStream) {}

        @Override
        public String getStringData() {
            return null;
        }

        @Override
        public void setStringData(String stringData) {}

        @Override
        public String getSystemId() {
            return systemId;
        }

        @Override
        public void setSystemId(String systemId) {
            this.systemId = systemId;
        }

        @Override
        public String getPublicId() {
            return publicId;
        }

        @Override
        public void setPublicId(String publicId) {
            this.publicId = publicId;
        }

        @Override
        public String getBaseURI() {
            return baseURI;
        }

        @Override
        public void setBaseURI(String baseURI) {
            this.baseURI = baseURI;
        }

        @Override
        public String getEncoding() {
            return encoding;
        }

        @Override
        public void setEncoding(String encoding) {
            this.encoding = encoding;
        }

        @Override
        public boolean getCertifiedText() {
            return certifiedText;
        }

        @Override
        public void setCertifiedText(boolean certifiedText) {
            this.certifiedText = certifiedText;
        }
    }

    /**
     * Denies every protocol for one external-access property, and fails if the provider will
     * not accept the restriction.
     *
     * <p>The empty string is JAXP's "no protocol is permitted". JAXP 1.5 requires an
     * implementation to support both properties, so a provider that rejects one is not a
     * provider this method may quietly continue with: warning and carrying on would leave the
     * restriction unenforced while the log implies otherwise. {@link #validateAgainstSchema}
     * therefore refuses to validate rather than validating unrestricted.
     *
     * <p>This is why the factory comes from {@link SchemaFactory#newDefaultInstance()}.
     * Service-provider lookup selects whatever JAXP provider is on the classpath. When
     * {@code xerces:xercesImpl} 2.12.2 arrived transitively (through AntiSamy, since removed),
     * its {@code SchemaFactory} and {@code Validator} recognised neither property -- so under
     * that lookup all four calls were measured to be inert. Any future provider could do the same.
     *
     * <p>{@code SchemaFactory} and {@code Validator} are configured independently, and
     * restricting one leaves the other open.
     */
    private static void denyExternalAccess(String property, PropertySetter setter) throws SAXException {
        setter.set(property, "");
    }

    /** {@code SchemaFactory} and {@code Validator} share this signature but no supertype. */
    @FunctionalInterface
    private interface PropertySetter {
        void set(String name, Object value) throws SAXException;
    }

    /**
     * The bundled schema a reference names, or null if it names anything else.
     *
     * <p>Only the final path segment is considered, and only as a lookup key into
     * {@link #BUNDLED_SCHEMAS}. Nothing from the reference reaches a file or classpath path.
     */
    private static String bundledNameFor(String reference) {
        if (reference == null) {
            return null;
        }
        String trimmed = reference.trim();
        int lastSlash = trimmed.lastIndexOf('/');
        if (lastSlash >= 0) {
            trimmed = trimmed.substring(lastSlash + 1);
        }
        return BUNDLED_SCHEMAS.contains(trimmed) ? trimmed : null;
    }

    /**
     * Validates an XML document using a schema
     *
     * @param file The XML file
     * @param schemaLoc The absolute path to the schema
     * @return A ValidatorStatusCode containing true if the validation was successful and false plus an
     * error message otherwise
     * @throws ParserConfigurationException
     * @throws IOException
     */
    public static ValidatorStatusCode validateAgainstSchema(File file, String schemaLoc)
            throws ParserConfigurationException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setValidating(false); // This is true for DTD, but not W3C XML Schema that we're using
        factory.setNamespaceAware(true);

        // SECURITY: Disable XXE (XML External Entity) attacks
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
        } catch (ParserConfigurationException e) {
            log.error("Failed to configure XXE protection", e);
            throw e;
        }

        // The schema is selected by name from the bundled set, never fetched from schemaLoc.
        // schemaLoc has always been a deployment URL or an absolute path, so honouring it
        // made validation depend on the network -- and on a build-time substitution that no
        // longer happens, which is why every job XML upload failed. Resolving locally fixes
        // that without altering any document's namespace.
        String rootSchema = bundledNameFor(schemaLoc);
        if (rootSchema == null) {
            final String message = "No bundled schema is available for '" + schemaLoc + "'";
            log.error("validateAgainstSchema - " + message);
            return new ValidatorStatusCode(false, message);
        }

        // The JDK's own implementation, not whichever provider happens to be on the classpath.
        // Service-provider lookup could pick up a classpath provider that silently ignores both
        // restrictions below, as Xerces 2.12.2 did while AntiSamy brought it in.
        SchemaFactory schemaFactory = SchemaFactory.newDefaultInstance();

        try {
            // Deny arbitrary external schema/DTD resolution. Combined with the resolver below,
            // nothing outside the bundled set can be fetched or read.
            denyExternalAccess(XMLConstants.ACCESS_EXTERNAL_DTD, schemaFactory::setProperty);
            denyExternalAccess(XMLConstants.ACCESS_EXTERNAL_SCHEMA, schemaFactory::setProperty);
        } catch (SAXException e) {
            final String message = "The XML schema provider will not accept the external-access"
                    + " restrictions this application requires";
            log.error("validateAgainstSchema - " + message, e);
            return new ValidatorStatusCode(false, message);
        }
        schemaFactory.setResourceResolver(new BundledSchemaResolver());

        try (InputStream rootStream = XMLUtil.class.getResourceAsStream(SCHEMA_CLASSPATH_DIR + rootSchema)) {
            if (rootStream == null) {
                final String message = "Bundled schema '" + rootSchema + "' is missing from the deployment";
                log.error("validateAgainstSchema - " + message);
                return new ValidatorStatusCode(false, message);
            }

            StreamSource rootSource = new StreamSource(rootStream);
            // A stable systemId so relative imports have a base to resolve against; the
            // resolver keys on the file name, so this never becomes a fetchable location.
            rootSource.setSystemId(SCHEMA_CLASSPATH_DIR + rootSchema);

            factory.setSchema(schemaFactory.newSchema(new Source[] {rootSource}));
            Schema schema = factory.getSchema();
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(file);
            Validator validator = schema.newValidator();
            // The same restrictions again: newSchema() and validate() are separately
            // configurable, so restricting one would leave the other open.
            denyExternalAccess(XMLConstants.ACCESS_EXTERNAL_DTD, validator::setProperty);
            denyExternalAccess(XMLConstants.ACCESS_EXTERNAL_SCHEMA, validator::setProperty);
            validator.setResourceResolver(new BundledSchemaResolver());
            DOMSource source = new DOMSource(document);
            validator.validate(source);
            log.debug("XML File has been validated against the schema.");
            return new ValidatorStatusCode(true);
        } catch (UnresolvableSchemaReference ex) {
            // A bundled schema named something outside the bundled set. Trusted input got it
            // wrong, so this is a deployment fault, not the uploader's.
            log.error("validateAgainstSchema - " + ex.getMessage());
            return new ValidatorStatusCode(
                    false, "This deployment's XML schemas are inconsistent" + " and could not be loaded");
        } catch (SAXException ex) {
            final String message = "File '" + file.getName() + "' is not valid because: \"" + ex.getMessage() + "\"";
            log.warn(message);
            return new ValidatorStatusCode(false, message);
        }
    }

    /**
     * Parses a value against the XML Schema {@code xs:boolean} lexical space, or null if the
     * value is not in it.
     *
     * <p>That space is {@code true}, {@code false}, {@code 1} and {@code 0} -- all four, and
     * nothing else. {@code Boolean.parseBoolean} and {@code Boolean.valueOf} accept only
     * "true", case-insensitively, and answer false for everything else, so against a
     * schema-typed attribute they read a valid {@code "1"} as false and cannot distinguish a
     * malformed value from {@code "false"}. Returning null keeps that distinction with the
     * caller, which knows whether the attribute was present and what to report.
     *
     * <p>The schema collapses whitespace before the lexical check, so it is trimmed here too.
     */
    public static Boolean parseXsdBoolean(String value) {
        if (value == null) {
            return null;
        }
        switch (value.trim()) {
            case "true":
            case "1":
                return Boolean.TRUE;
            case "false":
            case "0":
                return Boolean.FALSE;
            default:
                return null;
        }
    }

    /**
     * Generates a new, empty XML Document object
     *
     * @return The new Document
     * @throws ParserConfigurationException
     */
    public static Document generateNewDocument() throws ParserConfigurationException {
        DocumentBuilderFactory docFactory = DocumentBuilderFactory.newInstance();

        // SECURITY: Disable XXE (XML External Entity) attacks
        try {
            docFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            docFactory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            docFactory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            docFactory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            docFactory.setXIncludeAware(false);
            docFactory.setExpandEntityReferences(false);
        } catch (ParserConfigurationException e) {
            log.error("Failed to configure XXE protection", e);
            throw e;
        }

        DocumentBuilder docBuilder = docFactory.newDocumentBuilder();

        return docBuilder.newDocument();
    }

    /**
     * Writes XML Document object out to a file and returns that file
     *
     * @param directory The directory to write the file into, such as a private temporary directory.
     * @param fileName The name of the file. Any spaces will be removed from the name
     * @param doc
     * @return The File where the XML document was saved
     * @throws Exception
     */
    public static File writeDocumentToFile(File directory, String fileName, Document doc) throws Exception {
        // no spaces are permitted at the top level
        fileName = fileName.replaceAll("\\s+", "");
        // write the content into xml file
        TransformerFactory transformerFactory = TransformerFactory.newInstance();
        Transformer transformer = transformerFactory.newTransformer();
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        DOMSource source = new DOMSource(doc);

        // we can't let the top level have spaces in the name
        File file = fileIn(directory, fileName);
        log.debug(file.getAbsolutePath());
        StreamResult result = new StreamResult(file);
        transformer.transform(source, result);
        return file;
    }

    /**
     * The file called {@code fileName} directly inside {@code directory}. Export files are named after a space or
     * job, so a name with a path separator, or one that resolves anywhere but {@code directory}, is refused rather
     * than written elsewhere. The backslash is refused too: archive tools on Windows read it as a separator.
     *
     * @param directory the directory the file must be in
     * @param fileName the file's name
     * @return the file inside directory
     * @throws IOException if the name would leave the directory
     */
    public static File fileIn(File directory, String fileName) throws IOException {
        File file = new File(directory, fileName);
        if (fileName.contains("/")
                || fileName.contains("\\")
                || !directory.getCanonicalFile().equals(file.getCanonicalFile().getParentFile())) {
            throw new IOException("Refusing an export file name that leaves its directory: " + fileName);
        }
        return file;
    }
}
