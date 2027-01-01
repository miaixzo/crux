/*
 ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~
 ~                                                                           ~
 ~ Copyright (c) 2015-2026 miaixz.org and other contributors.                ~
 ~                                                                           ~
 ~ Licensed under the Apache License, Version 2.0 (the "License");           ~
 ~ you may not use this file except in compliance with the License.          ~
 ~ You may obtain a copy of the License at                                   ~
 ~                                                                           ~
 ~      https://www.apache.org/licenses/LICENSE-2.0                          ~
 ~                                                                           ~
 ~ Unless required by applicable law or agreed to in writing, software       ~
 ~ distributed under the License is distributed on an "AS IS" BASIS,         ~
 ~ WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  ~
 ~ See the License for the specific language governing permissions and       ~
 ~ limitations under the License.                                            ~
 ~                                                                           ~
 ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~ ~
*/
package org.miaixz.maven.groom.verify;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * A versioned handoff from an archive reader to the Maven and Java verifiers. Each selected or prerequisite project has
 * exactly one record. Checks are derived from its packaging, never enabled by a caller-supplied list of rules.
 *
 * @author Kimi Liu
 */
final class VerificationPlan {

    /**
     * Prevents instantiation of this stateless verification utility.
     */
    private VerificationPlan() {
        // No initialization required.
    }

    /**
     * Paths and facts collected during the existing ZIP and compiler output walk.
     *
     * @author Kimi Liu
     * @param root           module base directory
     * @param identity       Maven group, artifact and packaging
     * @param installed      installed POM
     * @param publication    normalized publication POM for a two-pass parent
     * @param binary         main archive or null for a POM
     * @param docs           whether documentation is present
     * @param implementation whether implementation attributes are mandatory
     * @param sources        production Java paths
     * @param ambiguous      sources requiring syntax analysis
     * @param classes        compiled entries
     * @param missing        public types absent from the doclet inventory
     * @param providers      service implementations absent from the binary
     */
    record Module(Path root, String identity, Path installed, Path publication, Path binary, boolean docs,
            boolean implementation, Set<String> sources, Set<String> ambiguous, Set<String> classes,
            Set<String> missing, Set<String> providers) {
    }

    /**
     * Streams complete modules to the verifier, rejecting trailing input and partial batches.
     *
     * @param input    UTF-8 verification plan
     * @param expected independently supplied revision
     * @param verify   callback for each complete module
     * @return verified module count
     * @throws XMLStreamException if the XML is malformed
     * @throws IOException        if a record is missing or inconsistent
     */
    static int read(InputStream input, String expected, Consumer<Module> verify)
            throws XMLStreamException, IOException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var xml = factory.createXMLStreamReader(input, "UTF-8");
        try {
            xml.nextTag();
            xml.require(XMLStreamConstants.START_ELEMENT, null, "verification");
            if (!"1".equals(attribute(xml, "format")))
                throw new IOException("Unknown verification format");
            if (!attribute(xml, "revision").equals(expected))
                throw new IOException("Verification revision mismatch");
            int count = Integer.parseInt(attribute(xml, "count"));
            Set<String> identities = new HashSet<>();
            Set<Path> roots = new HashSet<>();

            while (xml.nextTag() == XMLStreamConstants.START_ELEMENT) {
                xml.require(XMLStreamConstants.START_ELEMENT, null, "module");
                Path requested = path(xml, "root");
                Path root = requested.toRealPath();
                String identity = attribute(xml, "identity");
                if (!identities.add(identity) || !roots.add(root)
                        || !identity.matches("[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:(pom|jar)")) {
                    throw new IOException("Duplicate or invalid project " + identity);
                }
                Path installed = path(xml, "installed");
                Path publication = xml.getAttributeValue(null, "publication") == null ? null : path(xml, "publication");
                Path binary = identity.endsWith(":jar") ? path(xml, "binary") : null;
                if (binary == null && xml.getAttributeValue(null, "binary") != null) {
                    throw new IOException("Unexpected binary for " + identity);
                }
                if (binary != null && (!requested.resolve("target").equals(binary.getParent())
                        || !binary.getFileName().toString().endsWith(".jar")
                        || !root.resolve("target").equals(binary.toRealPath().getParent()))) {
                    throw new IOException("Invalid project binary " + binary);
                }
                boolean docs = flag(xml, "docs");
                boolean implementation = flag(xml, "implementation");
                var sources = entries(xml, "sources");
                var ambiguous = entries(xml, "ambiguous");
                var classes = entries(xml, "classes");
                var missing = entries(xml, "missing");
                var providers = entries(xml, "providers");
                if (xml.nextTag() != XMLStreamConstants.END_ELEMENT || !sources.containsAll(ambiguous)
                        || binary == null && (!sources.isEmpty() || !classes.isEmpty() || docs || implementation)
                        || !docs && !missing.isEmpty() || binary == null && !providers.isEmpty()) {
                    throw new IOException("Invalid module inventory " + identity);
                }
                verify.accept(
                        new Module(root, identity, installed, publication, binary, docs, implementation, sources,
                                ambiguous, classes, missing, providers));
            }
            if (count <= 0 || identities.size() != count || xml.next() != XMLStreamConstants.END_DOCUMENT) {
                throw new IOException("Incomplete verification plan");
            }
            return count;
        } finally {
            xml.close();
        }
    }

    /**
     * Reads the counted relative paths in a required inventory section.
     *
     * @param xml  plan reader
     * @param name section name
     * @return distinct entries
     * @throws XMLStreamException if a section is missing
     * @throws IOException        if a path or count is invalid
     */
    private static Set<String> entries(XMLStreamReader xml, String name) throws XMLStreamException, IOException {
        xml.nextTag();
        xml.require(XMLStreamConstants.START_ELEMENT, null, name);
        int count = Integer.parseInt(attribute(xml, "count"));
        Set<String> result = new HashSet<>();
        for (String entry : xml.getElementText().lines().toList()) {
            if (entry.isBlank() || entry.contains("\\") || Path.of(entry).isAbsolute()
                    || !Path.of(entry).normalize().toString().replace('\\', '/').equals(entry)
                    || Path.of(entry).startsWith("..") || !result.add(entry)) {
                throw new IOException("Invalid " + name + " entry " + entry);
            }
        }
        if (result.size() != count)
            throw new IOException("Incomplete " + name + " inventory");
        return result;
    }

    /**
     * Requires an explicit Boolean value even when a check is inapplicable.
     *
     * @param xml  plan reader
     * @param name attribute name
     * @return boolean value
     * @throws IOException for an absent or invalid value
     */
    private static boolean flag(XMLStreamReader xml, String name) throws IOException {
        return switch (attribute(xml, name)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IOException("Invalid " + name);
        };
    }

    /**
     * Resolves an absolute caller path independently of Maven's working directory.
     *
     * @param xml  plan reader
     * @param name attribute name
     * @return normalized path
     * @throws IOException for relative or empty paths
     */
    private static Path path(XMLStreamReader xml, String name) throws IOException {
        Path file = Path.of(attribute(xml, name));
        if (!file.isAbsolute())
            throw new IOException("Expected absolute path for " + name);
        return file.normalize();
    }

    /**
     * Reads a required attribute.
     *
     * @param xml  plan reader
     * @param name attribute name
     * @return nonblank value
     * @throws IOException when the attribute is missing
     */
    private static String attribute(XMLStreamReader xml, String name) throws IOException {
        String value = xml.getAttributeValue(null, name);
        if (value == null || value.isBlank())
            throw new IOException("Missing " + name);
        return value;
    }

}
