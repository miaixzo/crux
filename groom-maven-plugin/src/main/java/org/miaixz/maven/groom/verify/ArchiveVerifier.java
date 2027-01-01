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
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.module.ModuleDescriptor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptorBuilder;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Checks archive manifests, embedded Maven coordinates and JPMS descriptors against the build outputs. Uses the
 * compiled module exports to assess missing documentation and the compiler path to resolve SPI providers.
 *
 * @author Kimi Liu
 */
public final class ArchiveVerifier {

    /**
     * Matches the standard doclet's declaration heading, including nested markup on generic types.
     */
    private static final Pattern HEADING = Pattern.compile("(?is)<h1\\b[^>]*>(.*?)</h1>");

    /**
     * Captures the declared type name inside the standard doclet signature, excluding member signatures.
     */
    private static final Pattern DECLARATION = Pattern.compile(
            "(?is)<div\\s+class=[\"']type-signature[\"'][^>]*>(?:(?!</div>).)*?"
                    + "<span\\s+class=[\"']element-name(?:\\s+[^\"']*)?[\"'][^>]*>\\s*([^<&\\s]+)");

    /**
     * Prevents instantiation of this stateless verification utility.
     */
    private ArchiveVerifier() {
        // No initialization required.
    }

    /**
     * Opens each archive once and shares its central directory across checks.
     *
     * @param project selected module inventory
     * @param title   implementation title from the validated POM
     * @param version expected version
     * @throws Exception if a required entry is missing or inconsistent
     */
    static void verify(VerificationPlan.Module project, String title, String version) throws Exception {
        String file = project.binary().toString();
        String prefix = file.substring(0, file.length() - 4);
        String[] coordinates = project.identity().split(":");
        String base = "META-INF/maven/" + coordinates[0] + "/" + coordinates[1] + "/";
        for (String suffix : List.of(".jar", "-sources.jar", "-javadoc.jar")) {
            if (suffix.equals("-javadoc.jar") && !project.docs())
                continue;
            try (var archive = new ZipFile(prefix + suffix)) {
                if (suffix.equals(".jar")) {
                    manifest(archive, title, version, project.implementation());
                    if (project.classes().isEmpty()
                            && archive.stream().anyMatch(entry -> entry.getName().endsWith(".class"))) {
                        throw new IllegalArgumentException("Missing compiler evidence for " + file);
                    }
                    modules(archive, project, version);
                }
                for (String name : List.of(base + "pom.xml", base + "pom.properties")) {
                    var entry = archive.getEntry(name);
                    if (entry == null)
                        continue;
                    descriptor(archive, name, project.identity(), version);
                }
            }
        }
        providers(project);
    }

    /**
     * Reads a properties document using the caller’s character encoding. Duplicate keys are rejected after decoding
     * escapes, before a later value can replace the first declaration.
     *
     * @param reader decoded character input owned by the caller
     * @param source diagnostic label for this document
     * @return the properties with unique decoded names
     * @throws IOException              if the document cannot be read
     * @throws IllegalArgumentException if a key is repeated or an escape is malformed
     */
    public static Properties properties(Reader reader, String source) throws IOException {
        var result = new Properties() {

            /**
             * Checks the decoded key before recording its value.
             *
             * @param key   decoded property name
             * @param value decoded property value
             * @return the previous value, always null
             */
            @Override
            public synchronized Object put(Object key, Object value) {
                if (containsKey(key))
                    throw new IllegalArgumentException("Duplicate " + key + " in " + source);
                return super.put(key, value);
            }

        };
        result.load(reader);
        return result;
    }

    /**
     * Checks one embedded Maven descriptor against the coordinates of its owning input.
     *
     * @param archive  archive containing the descriptor
     * @param name     path of the descriptor inside the archive
     * @param identity group, artifact and packaging separated by colons
     * @param version  resolved artifact version
     * @throws Exception if the descriptor is malformed or disagrees with the resolved artifact
     */
    public static void descriptor(ZipFile archive, String name, String identity, String version) throws Exception {
        try (var stream = archive.getInputStream(archive.getEntry(name))) {
            if (name.endsWith(".xml")) {
                PomVerifier.read(stream, identity, version, false);
            } else {
                var props = properties(new InputStreamReader(stream, StandardCharsets.ISO_8859_1), name);
                String actual = props.getProperty("groupId") + ":" + props.getProperty("artifactId");
                if (!identity.substring(0, identity.lastIndexOf(':')).equals(actual)
                        || !version.equals(props.getProperty("version"))) {
                    throw new IllegalArgumentException("Mismatched " + name + " in " + archive.getName());
                }
            }
        }
    }

    /**
     * Verifies a plugin before staging its Maven release. Each classifier must contain its own build outputs and each
     * declared goal must have an implementation and documentation.
     *
     * @param root     plugin checkout directory
     * @param group    Maven group identifier
     * @param artifact Maven artifact identifier
     * @param version  selected release version
     * @throws Exception if an output is missing, stale or belongs to another plugin
     */
    static void plugin(Path root, String group, String artifact, String version) throws Exception {
        root = root.toAbsolutePath().normalize();
        Path target = root.resolve("target");
        String base = artifact + "-" + version;
        String identity = group + ":" + artifact + ":maven-plugin";
        String prefix = "META-INF/maven/" + group + "/" + artifact + "/";
        try (var main = new ZipFile(target.resolve(base + ".jar").toFile());
                var sources = new ZipFile(target.resolve(base + "-sources.jar").toFile());
                var docs = new ZipFile(target.resolve(base + "-javadoc.jar").toFile())) {
            var classes = compareOutputs(main, target.resolve("classes"), ".class", prefix);
            var inputs = compareOutputs(sources, root.resolve("src/main/java"), ".java", prefix);
            Map<String, Goal> goals;
            var parameters = new HashMap<String, Map<String, Binding>>();
            compareOutputs(docs, target.resolve("reports/apidocs"), ".html", prefix);
            try (var input = Files.newInputStream(root.resolve("pom.xml"))) {
                var model = PomVerifier.read(input, identity, version, false);
                CompilerVerifier.verify(root, model, inputs, classes, Set.of());
                String title = model.getName() == null ? artifact : model.getName();
                for (var archive : List.of(main, sources, docs)) {
                    if (archive.getEntry("META-INF/MANIFEST.MF") == null) {
                        throw new IOException("Missing plugin manifest in " + archive.getName());
                    }
                    manifest(archive, title, version, false);
                }
                int release = Integer.parseInt(
                        model.getProperties().getProperty(
                                "maven.compiler.release",
                                model.getProperties().getProperty("maven.compiler.target")));
                goals = PluginBytecode.verifyClasses(main, classes, docs, release, parameters);
            }
            for (var archive : List.of(main, sources, docs)) {
                for (String file : List.of("pom.xml", "pom.properties")) {
                    if (archive == main || archive.getEntry(prefix + file) != null) {
                        descriptor(archive, prefix + file, identity, version);
                        compareEntry(
                                archive,
                                prefix + file,
                                file.equals("pom.xml") ? root.resolve(file)
                                        : target.resolve("maven-archiver").resolve(file));
                    }
                }
            }
            String plugin = "META-INF/maven/plugin.xml";
            Path descriptor = target.resolve("classes").resolve(plugin);
            try (var reader = Files.newBufferedReader(descriptor)) {
                var model = new PluginDescriptorBuilder().build(reader);
                if (!group.equals(model.getGroupId()) || !artifact.equals(model.getArtifactId())
                        || !version.equals(model.getVersion()) || model.getMojos().isEmpty()
                        || docs.getEntry("index.html") == null) {
                    throw new IllegalArgumentException("Invalid plugin descriptor or documentation for " + base);
                }
                verifyPage(docs, "index.html");
                for (var mojo : model.getMojos()) {
                    String type = mojo.getImplementation().replace('.', '/');
                    Goal goal = goals.remove(mojo.getGoal());
                    if (goal == null || !type.equals(goal.type()) || main.getEntry(type + ".class") == null
                            || sources.getEntry(type + ".java") == null || docs.getEntry(type + ".html") == null) {
                        throw new IllegalArgumentException("Invalid plugin goal " + mojo.getGoal() + " in " + base);
                    }
                    goal.verify(mojo);
                    verifyBindings(mojo, parameters.get(type));
                }
                if (!goals.isEmpty())
                    throw new IOException("Missing plugin goals " + goals.keySet());
            }
        }
    }

    /**
     * Stores the execution requirements encoded in a compiled Maven goal.
     *
     * @param type         internal implementation class name
     * @param requirements explicitly selected phase and dependency scopes in descriptor notation
     * @author Kimi Liu
     */
    private record Goal(String type, Map<String, String> requirements) {

        /**
         * Checks the defaults Maven applies when a consumer binds the goal without an explicit phase.
         *
         * @param mojo packaged goal descriptor
         * @throws IOException if project requirements, phase or dependency scope differ from the compiled declaration
         */
        void verify(MojoDescriptor mojo) throws IOException {
            if (mojo.isProjectRequired() != Boolean
                    .parseBoolean(requirements.getOrDefault("requiresProject", "true"))) {
                throw new IOException("Inconsistent requiresProject for " + mojo.getGoal());
            }
            if (!Objects.equals(requirements.get("defaultPhase"), mojo.getPhase()) || !Objects
                    .equals(requirements.get("requiresDependencyResolution"), mojo.getDependencyResolutionRequired())
                    || !Objects.equals(
                            requirements.get("requiresDependencyCollection"),
                            mojo.getDependencyCollectionRequired())) {
                throw new IOException("Inconsistent phase or dependency scope for " + mojo.getGoal());
            }
        }

    }

    /**
     * Captures the erased Java type and parameter attributes from the compiled field. Omitted annotation attributes
     * retain their Maven defaults.
     *
     * @param type       declared field type
     * @param attributes explicit values from the parameter annotation
     * @author Kimi Liu
     */
    private record Binding(String type, Map<String, Object> attributes) {
    }

    /**
     * Checks inherited parameters and the expressions Maven will inject into a goal. A parameter without a property or
     * default needs no configuration element.
     *
     * @param mojo     goal read from the packaged plugin descriptor
     * @param bindings annotated fields visible to this goal
     * @throws IOException if a declaration or its injection configuration differs from the bytecode
     */
    private static void verifyBindings(MojoDescriptor mojo, Map<String, Binding> bindings) throws IOException {
        var declared = mojo.getParameterMap();
        if (!declared.keySet().equals(bindings.keySet()) || declared.size() != mojo.getParameters().size()) {
            throw new IOException("Unexpected parameter inventory for " + mojo.getGoal());
        }
        var configuration = mojo.getMojoConfiguration();
        if (configuration == null)
            throw new IOException("Missing configuration for " + mojo.getGoal());
        int configured = 0;
        for (var entry : bindings.entrySet()) {
            String name = entry.getKey();
            var parameter = declared.get(name);
            var binding = entry.getValue();
            var attributes = binding.attributes();
            boolean editable = !Boolean.TRUE.equals(attributes.get("readonly"));
            String label = mojo.getGoal() + "." + name;
            if (!binding.type().equals(parameter.getType())
                    || parameter.isRequired() != Boolean.TRUE.equals(attributes.get("required"))
                    || parameter.isEditable() != editable) {
                throw new IOException("Invalid parameter declaration for " + label);
            }
            String property = (String) attributes.getOrDefault("property", "");
            String fallback = (String) attributes.getOrDefault("defaultValue", "");
            if (property.isEmpty() && fallback.isEmpty())
                continue;
            var nodes = configuration.getChildren(name);
            String expression = property.isEmpty() ? "" : "${" + property + "}";
            if (nodes.length != 1 || nodes[0].getChildCount() != 0
                    || !binding.type().equals(nodes[0].getAttribute("implementation"))
                    || !fallback.equals(nodes[0].getAttribute("default-value", ""))
                    || !expression.equals(nodes[0].getValue(""))) {
                throw new IOException("Invalid parameter binding for " + label);
            }
            configured++;
        }
        if (configured != configuration.getChildCount()) {
            throw new IOException("Unexpected configuration for " + mojo.getGoal());
        }
    }

    /**
     * Checks the document boundaries even when the generated file and its archived copy agree.
     *
     * @param docs documentation archive
     * @param name required HTML page
     * @throws IOException if the page is absent, empty or documents a different type
     */
    private static void verifyPage(ZipFile docs, String name) throws IOException {
        var entry = docs.getEntry(name);
        if (entry == null)
            throw new IOException("Missing Javadoc page " + name);
        try (var stream = docs.getInputStream(entry)) {
            String page = new String(stream.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?s)<!--.*?-->", "")
                    .strip();
            if (!page.matches(
                    "(?is)(?:<!doctype\\s+html[^>]*>\\s*)?<html(?:\\s+[^>]*)?>.*?"
                            + "<body(?:\\s+[^>]*)?>\\s*+\\S.*</body>\\s*</html>")) {
                throw new IOException("Invalid Javadoc page " + name);
            }
            if (!"index.html".equals(name)) {
                String type = name.substring(name.lastIndexOf('/') + 1, name.length() - ".html".length());
                var heading = HEADING.matcher(page);
                String title = heading.find() ? heading.group(1).replaceAll("<[^>]*>", "").split("&lt;", 2)[0].strip()
                        : "";
                var declaration = DECLARATION.matcher(page);
                if ((!title.equals(type) && !title.endsWith(" " + type)) || !declaration.find()
                        || !type.equals(declaration.group(1))) {
                    throw new IOException("Mismatched Javadoc type page " + name);
                }
            }
        }
    }

    /**
     * Requires a nonempty, one-to-one correspondence between the archive and its output tree. Source attachments
     * include Java inputs only. The Maven archiver adds its own descriptors.
     *
     * @param archive   plugin archive
     * @param directory input tree for this classifier
     * @param suffix    expected file extension
     * @param prefix    exact Maven descriptor directory for this plugin
     * @return checked entries of the requested type
     * @throws IOException if the inventory is inconsistent or unreadable
     */
    private static Set<String> compareOutputs(ZipFile archive, Path directory, String suffix, String prefix)
            throws IOException {
        var names = new HashSet<String>();
        var entries = archive.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (!names.add(name) || (!suffix.equals(".class") && name.endsWith(".class"))) {
                throw new IOException("Unexpected entry " + name + " in " + archive.getName());
            }
        }
        var checked = new HashSet<String>();
        try (var files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = directory.relativize(file).toString().replace('\\', '/');
                if (suffix.equals(".java") && !name.endsWith(suffix))
                    continue;
                compareEntry(archive, name, file);
                names.remove(name);
                if (name.endsWith(suffix))
                    checked.add(name);
            }
        }
        names.removeIf(
                name -> name.endsWith("/") || name.equals("META-INF/MANIFEST.MF") || name.equals(prefix + "pom.xml")
                        || name.equals(prefix + "pom.properties"));
        if (!names.isEmpty())
            throw new IOException("Unmatched entries in " + archive.getName() + " " + names);
        if (checked.isEmpty())
            throw new IOException("Missing " + suffix + " files in " + archive.getName());
        return checked;
    }

    /**
     * Isolates ASM from the Maven plugin realm. Only the external release verifier runs with Maven's full library
     * classpath. Native metadata merging also uses this outer class to read properties and must work without bytecode
     * libraries.
     *
     * @author Kimi Liu
     */
    private static final class PluginBytecode {

        /**
         * Collects parameter annotations during the class scan, retaining the original ASM visitor.
         *
         * @param visitor downstream bytecode visitor
         * @param type    internal name of the declaring class
         * @param field   declared Java field name
         * @param desc    erased JVM field descriptor
         * @param fields  collection of parameter bindings indexed by declaring class
         * @return visitor for this field's annotations
         */
        private static FieldVisitor parameter(
                FieldVisitor visitor,
                String type,
                String field,
                String desc,
                Map<String, Map<String, Binding>> fields) {
            return new FieldVisitor(Opcodes.ASM9, visitor) {

                /**
                 * Records the field name unless the annotation supplies an explicit parameter name.
                 */
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    var delegate = super.visitAnnotation(descriptor, visible);
                    if (!"Lorg/apache/maven/plugins/annotations/Parameter;".equals(descriptor))
                        return delegate;
                    var attributes = new HashMap<String, Object>();
                    return new AnnotationVisitor(Opcodes.ASM9, delegate) {

                        /**
                         * Retains explicitly supplied annotation attributes.
                         */
                        @Override
                        public void visit(String key, Object attribute) {
                            attributes.put(key, attribute);
                            super.visit(key, attribute);
                        }

                        /**
                         * Associates the completed binding with its declaring class.
                         */
                        @Override
                        public void visitEnd() {
                            String key = (String) attributes.getOrDefault("name", field);
                            var binding = new Binding(Type.getType(desc).getClassName(), attributes);
                            var declared = fields.computeIfAbsent(type, ignored -> new HashMap<>());
                            if (declared.putIfAbsent(key, binding) != null) {
                                throw new IllegalArgumentException("Duplicate parameter " + key);
                            }
                            super.visitEnd();
                        }

                    };
                }

            };
        }

        /**
         * Parses plugin bytecode without loading plugin classes. Public types must have generated pages when their
         * enclosing types are also part of the documented API.
         *
         * @param archive    main plugin JAR
         * @param classes    verified compiler outputs
         * @param docs       verified documentation archive
         * @param release    Java target from the plugin POM
         * @param parameters destination for compiled goal parameters, including inherited fields
         * @return annotated goals with their implementations and execution requirements
         * @throws IOException if the class identity, version or documentation is inconsistent
         */
        private static Map<String, Goal> verifyClasses(
                ZipFile archive,
                Set<String> classes,
                ZipFile docs,
                int release,
                Map<String, Map<String, Binding>> parameters) throws IOException {
            var api = new HashSet<String>();
            var goals = new HashMap<String, Goal>();
            var parents = new HashMap<String, List<String>>();
            var fields = new HashMap<String, Map<String, Binding>>();
            var constructible = new HashSet<String>();
            for (String name : classes) {
                try (var input = archive.getInputStream(archive.getEntry(name))) {
                    var reader = new ClassReader(input);
                    if (reader.readInt(0) != 0xCAFEBABE || reader.readUnsignedShort(4) != 0
                            || reader.readUnsignedShort(6) != release + 44
                            || !name.equals(reader.getClassName() + ".class")) {
                        throw new IOException("Unexpected plugin class " + name);
                    }
                    String type = reader.getClassName();
                    var ancestors = new ArrayList<>(Arrays.asList(reader.getInterfaces()));
                    if (reader.getSuperName() != null)
                        ancestors.add(reader.getSuperName());
                    parents.put(type, ancestors);
                    reader.accept(new ClassVisitor(Opcodes.ASM9, new ClassWriter(0)) {

                        /**
                         * Collects class-retained Maven goal declarations without executing plugin code.
                         */
                        @Override
                        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            var visitor = super.visitAnnotation(descriptor, visible);
                            if (!"Lorg/apache/maven/plugins/annotations/Mojo;".equals(descriptor))
                                return visitor;
                            var requirements = new HashMap<String, String>();
                            return new AnnotationVisitor(Opcodes.ASM9, visitor) {

                                /**
                                 * Translates Maven enum constants to lifecycle and scope names. Both omitted values and
                                 * explicit NONE leave the descriptor element absent.
                                 *
                                 * @param key      annotation attribute
                                 * @param enumType JVM descriptor of the enum
                                 * @param value    declared constant name
                                 */
                                @Override
                                public void visitEnum(String key, String enumType, String value) {
                                    if (!"NONE".equals(value)
                                            && ("defaultPhase".equals(key) || "requiresDependencyResolution".equals(key)
                                                    || "requiresDependencyCollection".equals(key))) {
                                        requirements.put(
                                                key,
                                                value.toLowerCase(Locale.ROOT).replace("_plus_", "+")
                                                        .replace('_', '-'));
                                    }
                                    super.visitEnum(key, enumType, value);
                                }

                                /**
                                 * Records the goal name and any explicit project requirement.
                                 *
                                 * @param key   annotation attribute
                                 * @param value compiled attribute value
                                 */
                                @Override
                                public void visit(String key, Object value) {
                                    if ("requiresProject".equals(key))
                                        requirements.put(key, value.toString());
                                    if ("name".equals(key) && (!(value instanceof String name) || name.isBlank()
                                            || goals.putIfAbsent(name, new Goal(type, requirements)) != null)) {
                                        throw new IllegalArgumentException("Invalid or duplicate goal " + value);
                                    }
                                    super.visit(key, value);
                                }

                            };
                        }

                        /**
                         * Reads Maven parameter metadata without loading implementation dependencies.
                         *
                         * @return the field visitor used during the existing class scan
                         */
                        @Override
                        public FieldVisitor visitField(
                                int access,
                                String field,
                                String desc,
                                String signature,
                                Object value) {
                            var visitor = super.visitField(access, field, desc, signature, value);
                            return parameter(visitor, type, field, desc, fields);
                        }

                        /**
                         * Identifies concrete public implementations with an accessible default constructor.
                         */
                        @Override
                        public MethodVisitor visitMethod(
                                int access,
                                String method,
                                String descriptor,
                                String signature,
                                String[] exceptions) {
                            if ("<init>".equals(method) && "()V".equals(descriptor)
                                    && (access & Opcodes.ACC_PUBLIC) != 0 && (reader.getAccess()
                                            & (Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT)) == Opcodes.ACC_PUBLIC) {
                                constructible.add(type);
                            }
                            return super.visitMethod(access, method, descriptor, signature, exceptions);
                        }

                    }, 0);
                    if ((reader.getAccess() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC)) == Opcodes.ACC_PUBLIC) {
                        api.add(reader.getClassName());
                    }
                } catch (RuntimeException error) {
                    throw new IOException("Malformed plugin class " + name, error);
                }
            }
            for (String type : api) {
                String owner = type;
                while (owner.contains("$") && api.contains(owner))
                    owner = owner.substring(0, owner.lastIndexOf('$'));
                if (api.contains(owner))
                    verifyPage(docs, type.replace('$', '.') + ".html");
            }
            for (Goal goal : goals.values()) {
                String type = goal.type();
                var queue = new ArrayDeque<>(List.of(type));
                var seen = new HashSet<String>();
                while (!queue.isEmpty()) {
                    String next = queue.removeFirst();
                    if (seen.add(next))
                        queue.addAll(parents.getOrDefault(next, List.of()));
                }
                var inherited = new HashMap<String, Binding>();
                for (String owner : seen) {
                    for (var field : fields.getOrDefault(owner, Map.of()).entrySet()) {
                        if (inherited.putIfAbsent(field.getKey(), field.getValue()) != null) {
                            throw new IOException("Ambiguous parameter " + field.getKey() + " in " + type);
                        }
                    }
                }
                parameters.put(type, inherited);
                if (!constructible.contains(type) || !(seen.contains("org/apache/maven/plugin/AbstractMojo")
                        || seen.contains("org/apache/maven/plugin/Mojo"))) {
                    throw new IOException("Invalid Mojo implementation " + type);
                }
            }
            return goals;
        }

    }

    /**
     * Compares one packaged file with its original bytes.
     *
     * @param archive plugin archive
     * @param name    expected entry path
     * @param file    corresponding local file
     * @throws IOException if the file is absent or different
     */
    private static void compareEntry(ZipFile archive, String name, Path file) throws IOException {
        var entry = archive.getEntry(name);
        if (entry == null || entry.getSize() == 0 || entry.getSize() != Files.size(file)) {
            throw new IOException("Missing or incomplete " + name + " in " + archive.getName());
        }
        try (var input = archive.getInputStream(entry)) {
            if (!Arrays.equals(input.readAllBytes(), Files.readAllBytes(file))) {
                throw new IOException("Different " + name + " in " + archive.getName());
            }
        }
    }

    /**
     * Validate main attributes with the JDK parser, including folded lines and named sections.
     *
     * @param archive  Main JAR of the selected module.
     * @param title    Project name from the checked Maven model.
     * @param version  Expected project revision.
     * @param required Whether the JAR plugin enables default implementation entries.
     * @throws Exception If the manifest is missing or identifies a different project.
     */
    private static void manifest(ZipFile archive, String title, String version, boolean required) throws Exception {
        String path = archive.getName();
        var entry = archive.getEntry("META-INF/MANIFEST.MF");
        if (entry == null) {
            if (required)
                throw new IllegalArgumentException("Missing manifest in " + path);
            return;
        }
        try (var stream = archive.getInputStream(entry)) {
            var attributes = new Manifest(stream).getMainAttributes();
            if (!"1.0".equals(attributes.getValue(Attributes.Name.MANIFEST_VERSION))) {
                throw new IOException("Invalid manifest version in " + path);
            }
            var actualTitle = attributes.getValue(Attributes.Name.IMPLEMENTATION_TITLE);
            var actualVersion = attributes.getValue(Attributes.Name.IMPLEMENTATION_VERSION);
            if ((required || actualTitle != null) && !title.equals(actualTitle))
                throw new IllegalArgumentException("Invalid Implementation-Title in " + path);
            if ((required || actualVersion != null) && !version.equals(actualVersion))
                throw new IllegalArgumentException("Invalid Implementation-Version in " + path);
        }
    }

    /**
     * Checks all module descriptors and requires pages for unconditionally exported types.
     *
     * @param archive main JAR
     * @param project compiler and documentation inventories
     * @param version expected module revision
     * @throws Exception if a directive changed or public documentation is missing
     */
    private static void modules(ZipFile archive, VerificationPlan.Module project, String version) throws Exception {
        ModuleDescriptor descriptor = null;
        for (String entry : project.classes()) {
            if (!entry.equals("module-info.class") && !entry.endsWith("/module-info.class"))
                continue;
            Path path = project.root().resolve("target/classes").resolve(entry);
            try (var compiled = Files.newInputStream(path);
                    var packaged = archive.getInputStream(archive.getEntry(entry))) {
                var expected = ModuleDescriptor.read(compiled);
                var actual = ModuleDescriptor.read(packaged);
                if (!expected.name().equals(actual.name()) || !expected.modifiers().equals(actual.modifiers())
                        || !expected.requires().equals(actual.requires())
                        || !expected.exports().equals(actual.exports()) || !expected.opens().equals(actual.opens())
                        || !expected.uses().equals(actual.uses()) || !expected.provides().equals(actual.provides())
                        || !actual.packages().containsAll(expected.packages())
                        || (expected.mainClass().isPresent() && !expected.mainClass().equals(actual.mainClass()))
                        || (expected.rawVersion().isPresent() && !expected.rawVersion().equals(actual.rawVersion()))
                        || !actual.rawVersion().orElse(version).equals(version))
                    throw new IllegalStateException("Module descriptor mismatch");
                if (entry.equals("module-info.class"))
                    descriptor = expected;
            }
        }
        for (String page : project.missing()) {
            String pkg = page.substring(0, Math.max(0, page.lastIndexOf('/'))).replace('/', '.');
            if (descriptor == null
                    || descriptor.exports().stream().anyMatch(e -> !e.isQualified() && e.source().equals(pkg))) {
                throw new IllegalArgumentException("Undocumented public type " + page);
            }
        }
    }

    /**
     * Searches the compiler class path once for all externally supplied providers.
     *
     * @param project module with unresolved SPI entries
     * @throws Exception if any provider cannot be resolved
     */
    private static void providers(VerificationPlan.Module project) throws Exception {
        if (project.providers().isEmpty())
            return;
        var missing = new HashSet<>(project.providers());
        Path list = project.root()
                .resolve("target/maven-status/maven-compiler-plugin/compile/default-compile/dependencies.lst");
        for (String line : Files.readAllLines(list)) {
            String file = line.split("\t", 2)[0].replaceFirst("^(modulepath|classpath):", "");
            if (!file.endsWith(".jar") || !Files.isRegularFile(Path.of(file)))
                continue;
            try (var dependency = new ZipFile(file)) {
                missing.removeIf(name -> {
                    var entry = dependency.getEntry(name);
                    return entry != null && entry.getSize() > 0;
                });
                if (missing.isEmpty())
                    return;
            }
        }
        throw new IllegalStateException("Missing SPI providers " + missing);
    }

}
