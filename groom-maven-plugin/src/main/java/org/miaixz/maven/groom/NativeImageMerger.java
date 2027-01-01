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
package org.miaixz.maven.groom;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.maven.model.Resource;
import org.apache.maven.plugin.logging.Log;
import org.codehaus.plexus.util.DirectoryScanner;

import org.miaixz.maven.groom.verify.ArchiveVerifier;

/**
 * Selects a compatible Native Image baseline for each input coordinate. Merges registrations and options in dependency
 * order and limits the published version claims to releases tested by all participating indexes.
 *
 * @author Kimi Liu
 */
final class NativeImageMerger {

    /**
     * The GraalVM serialization configuration file name.
     */
    private static final String SERIALIZATION_CONFIG = "serialization-config.json";

    /**
     * The GraalVM 25 unified reachability metadata file name.
     */
    private static final String REACHABILITY_METADATA_CONFIG = "reachability-metadata.json";

    /**
     * The native-image build arguments configuration file name.
     */
    private static final String NATIVE_IMAGE_PROPERTIES_CONFIG = "native-image.properties";

    /**
     * The GraalVM 25 reachability metadata serialization section name.
     */
    private static final String REACHABILITY_SERIALIZATION_SECTION = "serialization";

    /**
     * Ordered top-level sections used by GraalVM serialization configuration metadata.
     */
    private static final List<String> SERIALIZATION_SECTIONS = List.of("types", "lambdaCapturingTypes", "proxies");

    /**
     * Ordered top-level array sections used by GraalVM 25 reachability metadata.
     */
    private static final List<String> REACHABILITY_ARRAY_SECTIONS = List.of("reflection", "resources");

    /**
     * Ordered foreign function metadata sections used by GraalVM 25 reachability metadata.
     */
    private static final List<String> FOREIGN_SECTIONS = List.of("downcalls", "upcalls", "directUpcalls");

    /**
     * Root directory that contains the module directories to scan.
     */
    private final Path projectRootDirectory;

    /**
     * Project-owned files indexed once for version selection, merging and index generation.
     */
    private final List<Path> resources;

    /**
     * Base output directory for consolidated native-image configurations.
     */
    private final Path outputBaseDirectory;

    /**
     * Project group identifier used to select module-owned native-image metadata.
     */
    private final String groupId;

    /**
     * Module directory names excluded from the consolidation scan.
     */
    private final Set<String> excludedModules;

    /**
     * Maven logger used for status output.
     */
    private final Log log;

    /**
     * Constructs a new native-image configuration merger.
     *
     * @param projectRootDirectory the root directory that contains module directories
     * @param outputBaseDirectory  the output directory for the consolidated native-image metadata
     * @param moduleIdentifier     the consolidated module identifier
     * @param excludedModules      the module directory names excluded from scans
     * @param resources            archive entries or null to index the configured directory
     * @param local                original Maven resource roots of the consuming module
     * @param log                  the Maven logger used for status output
     * @throws IOException if the directory input cannot be indexed
     */
    NativeImageMerger(Path projectRootDirectory, Path outputBaseDirectory, String moduleIdentifier,
            Set<String> excludedModules, List<Path> resources, List<Resource> local, Log log) throws IOException {
        this.projectRootDirectory = projectRootDirectory;
        this.outputBaseDirectory = outputBaseDirectory;
        this.groupId = moduleIdentifier.split(":", 2)[0];
        this.excludedModules = new LinkedHashSet<>(excludedModules);
        this.log = log;
        Set<Path> inputs = new LinkedHashSet<>();
        if (resources != null) {
            resources.stream().filter(path -> metadataOwner(path) >= 0).forEach(inputs::add);
        } else {
            try (var paths = Files.walk(projectRootDirectory)) {
                paths.filter(Files::isRegularFile).filter(this::isSourceNativeImageResource)
                        .filter(path -> !shouldExcludeModule(path)).filter(path -> metadataOwner(path) >= 0).sorted()
                        .forEach(inputs::add);
            }
        }
        for (Resource resource : local) {
            collectLocal(resource, inputs);
        }
        this.resources = List.copyOf(inputs);
    }

    /**
     * Reads authored resources without feeding a previous aggregate back into the next build. Maven includes and
     * excludes apply before a file can contribute to the group index.
     *
     * @param resource one configured resource root
     * @param inputs   ordered input paths shared with dependency discovery
     * @throws IOException if a transformed input cannot be reproduced from its source
     */
    private void collectLocal(Resource resource, Set<Path> inputs) throws IOException {
        Path root = Path.of(resource.getDirectory()).toAbsolutePath().normalize();
        Path group = root.resolve("META-INF/native-image").resolve(groupId);
        if (!Files.isDirectory(group))
            return;
        DirectoryScanner scanner = new DirectoryScanner();
        scanner.setBasedir(root.toFile());
        if (!resource.getIncludes().isEmpty())
            scanner.setIncludes(resource.getIncludes().toArray(String[]::new));
        scanner.setExcludes(resource.getExcludes().toArray(String[]::new));
        scanner.addDefaultExcludes();
        scanner.scan();
        for (String name : new TreeSet<>(Arrays.asList(scanner.getIncludedFiles()))) {
            Path file = root.resolve(name);
            if (!file.startsWith(group))
                continue;
            if (resource.isFiltering() || resource.getTargetPath() != null && !resource.getTargetPath().isBlank()) {
                throw new IOException("Cannot merge filtered or relocated Native Image resource " + file);
            }
            inputs.add(file);
        }
    }

    /**
     * Consolidates each owner at the baseline it declares for the requested release. Only versions tested by every
     * selected owner may appear in the aggregate index.
     *
     * @param targetVersion project version, or null to retain all unindexed legacy directories
     * @throws IOException if an owner is ambiguous, unsupported or unreadable
     */
    void execute(String targetVersion) throws IOException {
        Map<Path, List<Path>> owners = new LinkedHashMap<>();
        for (Path path : resources) {
            Path parent = path.getParent();
            Path owner = metadataVersion(path).isPresent() ? parent.getParent() : parent;
            owners.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(path);
        }
        if (owners.isEmpty())
            return;
        String target = targetVersion == null ? null : targetVersion.replaceFirst("[-+].*$", "");
        if (target != null)
            checkVersion(target);
        int[] targetLine = majorMinor(target);
        List<Path> selected = new ArrayList<>();
        Set<String> versions = new LinkedHashSet<>();
        Set<String> tested = null;
        Set<String> packages = new TreeSet<>();
        Set<String> selectors = new TreeSet<>();
        for (var owner : owners.entrySet()) {
            Path index = owner.getKey().resolve("index.json");
            Map<String, List<Path>> directories = new LinkedHashMap<>();
            for (Path path : owner.getValue()) {
                if (isSupportedNativeImageConfigurationFile(path)) {
                    String base = metadataVersion(path).orElse("");
                    directories.computeIfAbsent(base, ignored -> new ArrayList<>()).add(path);
                }
            }
            if (!owner.getValue().contains(index)) {
                selected.addAll(directories.getOrDefault("", List.of()));
                directories.remove("");
                if (target == null) {
                    versions.addAll(directories.keySet());
                    continue;
                }
                if (directories.isEmpty())
                    continue;
                if (directories.values().stream().flatMap(Collection::stream).anyMatch(
                        path -> Set.of(REACHABILITY_METADATA_CONFIG, NATIVE_IMAGE_PROPERTIES_CONFIG)
                                .contains(path.getFileName().toString()))) {
                    throw new IOException("Missing metadata index " + index);
                }
                String base = directories.keySet().stream()
                        .filter(v -> hasSameMajorMinor(v, targetLine) && compareVersions(v, target) <= 0)
                        .max(this::compareVersions)
                        .orElseThrow(() -> new IOException("No compatible metadata in " + owner.getKey()));
                selected.addAll(directories.get(base));
                versions.add(base);
                continue;
            }
            Baseline row = baseline(index, directories.keySet(), target);
            for (var directory : directories.entrySet()) {
                if (directory.getKey().equals(row.version())) {
                    selected.addAll(directory.getValue());
                    continue;
                }
                for (Path file : directory.getValue()) {
                    String name = file.getFileName().toString();
                    if (REACHABILITY_METADATA_CONFIG.equals(name) || NATIVE_IMAGE_PROPERTIES_CONFIG.equals(name)) {
                        consolidateConfigurationFiles(List.of(file), name);
                    }
                }
            }
            versions.add(row.version());
            if (tested == null)
                tested = new TreeSet<>(row.tested());
            else
                tested.retainAll(row.tested());
            packages.addAll(row.packages());
            if (row.selector() != null)
                selectors.add(row.selector());
        }
        if (target == null && tested == null) {
            for (String base : versions) {
                processVersion(
                        base,
                        resources.stream().filter(this::isSupportedNativeImageConfigurationFile)
                                .filter(path -> metadataVersion(path).filter(base::equals).isPresent()).toList());
            }
            if (!versions.isEmpty())
                generateTopIndex(
                        versions.stream().max(this::compareVersions).orElseThrow(),
                        versions,
                        packages,
                        selectors);
            return;
        }
        if (selected.isEmpty())
            return;
        String output = versions.size() == 1 ? versions.iterator().next() : target;
        if (output == null || !output.matches("[0-9]+(?:\\.[0-9]+)*")) {
            throw new IOException("Missing or invalid output baseline " + output);
        }
        if (tested == null)
            tested = Set.of(output);
        if (!tested.contains(output))
            throw new IOException("No shared tested metadata for " + output);
        processVersion(output, selected);
        generateTopIndex(output, tested, packages, selectors);
    }

    /**
     * Selected index row and its explicitly tested releases.
     *
     * @author Kimi Liu
     * @param version  directory name
     * @param tested   releases claimed by this row
     * @param packages decoded allowed packages
     * @param selector decoded default selector, or null when absent
     */
    private record Baseline(String version, Set<String> tested, List<String> packages, String selector) {
    }

    /**
     * Checks a complete coordinate before using its active row. Do not silently fall back to a newer or unrelated
     * directory for a missing release.
     *
     * @param index       owner index
     * @param directories baselines that actually contain metadata
     * @param target      requested numeric release
     * @return the one current baseline
     * @throws IOException if index and files disagree
     */
    private Baseline baseline(Path index, Set<String> directories, String target) throws IOException {
        if (!(new Json(index).read() instanceof List<?> rows) || rows.isEmpty()) {
            throw new IOException("Invalid metadata index " + index);
        }
        Set<String> indexed = new HashSet<>();
        Set<String> assigned = new HashSet<>();
        Baseline current = null;
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?> fields) || !(fields.get("metadata-version") instanceof String version)
                    || fields.containsKey("latest") && !(fields.get("latest") instanceof Boolean)
                    || fields.containsKey("override") && !(fields.get("override") instanceof Boolean)
                    || fields.containsKey("default-for") && !text(fields.get("default-for"))
                    || fields.containsKey("allowed-packages") && !strings(fields.get("allowed-packages"))
                    || !strings(fields.get("tested-versions"))
                    || fields.values().stream().anyMatch(
                            value -> value instanceof Map || value instanceof List<?> list
                                    && !list.stream().allMatch(String.class::isInstance))) {
                throw new IOException("Invalid metadata index fields in " + index);
            }
            checkVersion(version);
            Set<String> tested = new LinkedHashSet<>();
            String previous = null;
            for (Object item : (List<?>) fields.get("tested-versions")) {
                String value = (String) item;
                checkVersion(value);
                if (!assigned.add(value) || previous != null && compareVersions(previous, value) >= 0) {
                    throw new IOException("Duplicate or unordered tested version " + value + " in " + index);
                }
                tested.add(value);
                previous = value;
            }
            if (!indexed.add(version) || !tested.contains(version)) {
                throw new IOException("Invalid metadata baseline " + version + " in " + index);
            }
            if (rows.size() == 1 || Boolean.TRUE.equals(fields.get("latest"))) {
                if (current != null)
                    throw new IOException("Ambiguous latest metadata in " + index);
                List<String> packages = fields.get("allowed-packages") instanceof List<?> names
                        ? names.stream().map(String.class::cast).toList()
                        : List.of();
                current = new Baseline(version, tested, packages, (String) fields.get("default-for"));
            }
        }
        if (!indexed.equals(directories) || current == null || target != null && !current.tested().contains(target)) {
            throw new IOException("Incomplete or unsupported metadata for " + target + " in " + index);
        }
        return current;
    }

    /**
     * Argument separators shared with the JavaScript audit, including Unicode spaces and the byte order mark.
     */
    private static final String SPACE = "[\\s\\p{Z}\\uFEFF]";

    /**
     * String literals in a metadata index, including JSON escapes.
     */
    private static final String JSON_STRING = "\"(?:[^\"\\\\\\x00-\\x1F]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\"";

    /**
     * Checks an identifier after decoding all JSON escapes.
     *
     * @param value candidate identifier
     * @return whether the value contains non-whitespace text
     */
    private static boolean text(Object value) {
        return value instanceof String name && !name.matches(SPACE + "*");
    }

    /**
     * Checks a list of names, including an empty method signature.
     *
     * @param value candidate array
     * @return whether every element is a nonblank string
     */
    private static boolean strings(Object value) {
        return value instanceof List<?> list && list.stream().allMatch(NativeImageMerger::text);
    }

    /**
     * Parses one complete index or registration document in the Maven plugin realm. Object names are decoded before
     * duplicate detection. Registration slices preserve the input formatting unless a legacy property needs conversion.
     *
     * @author Kimi Liu
     */
    private static final class Json {

        /**
         * Matches a scalar beginning at the current cursor, excluding surrounding whitespace.
         */
        private static final Pattern SCALAR = Pattern
                .compile(JSON_STRING + "|true|false|null|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?");

        /**
         * Validated JSON escape sequences.
         */
        private static final Pattern ESCAPE = Pattern.compile("\\\\(?:u([0-9a-fA-F]{4})|(.))");

        /**
         * Source used in diagnostics.
         */
        private final Path file;

        /**
         * UTF-8 input of the current document.
         */
        private final String input;

        /**
         * Original registration text indexed by object identity.
         */
        private final Map<Object, String> original = new IdentityHashMap<>();

        /**
         * First unconsumed character.
         */
        private int cursor;

        /**
         * Opens a single document.
         *
         * @param file source path
         * @throws IOException if reading or UTF-8 decoding fails
         */
        private Json(Path file) throws IOException {
            this.file = file;
            input = Files.readString(file);
        }

        /**
         * Parses the root and rejects trailing content.
         *
         * @return decoded document
         * @throws IOException if the input is malformed
         */
        private Object read() throws IOException {
            Object result = value(0);
            if (next() != -1)
                throw invalid();
            return result;
        }

        /**
         * Advances past JSON whitespace only.
         *
         * @return the next character or -1 at end of input
         */
        private int next() {
            while (cursor < input.length() && " \r\n\t".indexOf(input.charAt(cursor)) >= 0)
                cursor++;
            return cursor < input.length() ? input.charAt(cursor) : -1;
        }

        /**
         * Consumes an optional delimiter.
         *
         * @param delimiter expected character
         * @return whether the delimiter was consumed
         */
        private boolean take(char delimiter) {
            if (next() != delimiter)
                return false;
            cursor++;
            return true;
        }

        /**
         * Reads a bounded JSON value and rejects duplicate decoded keys at every depth.
         *
         * @param depth current nesting depth
         * @return decoded scalar, array or insertion-ordered object
         * @throws IOException if a token or delimiter is invalid
         */
        private Object value(int depth) throws IOException {
            if (depth > 128 || next() < 0)
                throw invalid();
            int start = cursor;
            if (take('{')) {
                Map<String, Object> fields = new LinkedHashMap<>();
                if (!take('}')) {
                    do {
                        if (next() != '"')
                            throw invalid();
                        String key = (String) value(depth + 1);
                        if (fields.containsKey(key) || !take(':'))
                            throw invalid();
                        fields.put(key, value(depth + 1));
                    } while (take(','));
                    if (!take('}'))
                        throw invalid();
                }
                if (depth == 2 || depth == 3)
                    original.put(fields, input.substring(start, cursor));
                return fields;
            }
            if (take('[')) {
                List<Object> array = new ArrayList<>();
                if (!take(']')) {
                    do {
                        array.add(value(depth + 1));
                    } while (take(','));
                    if (!take(']'))
                        throw invalid();
                }
                return array;
            }
            Matcher token = SCALAR.matcher(input).region(cursor, input.length());
            if (!token.lookingAt())
                throw invalid();
            cursor = token.end();
            String literal = token.group();
            return switch (literal.charAt(0)) {
                case '"' -> ESCAPE.matcher(literal.substring(1, literal.length() - 1)).replaceAll(match -> {
                    char ch = match.group(1) == null ? "\"\\/\b\f\n\r\t".charAt("\"\\/bfnrt".indexOf(match.group(2)))
                            : (char) Integer.parseInt(match.group(1), 16);
                    return Matcher.quoteReplacement(String.valueOf(ch));
                });
                case 't', 'f' -> Boolean.valueOf(literal);
                case 'n' -> null;
                default -> new BigDecimal(literal);
            };
        }

        /**
         * Identifies the failing input without logging its contents.
         *
         * @return failure with the source offset
         */
        private IOException invalid() {
            return new IOException("Invalid JSON in " + file + " at character " + cursor);
        }

        /**
         * Encodes decoded strings, including regex backslashes and control characters.
         *
         * @param value string to include in the generated index
         * @return escaped JSON string content without surrounding quotes
         */
        private static String escape(String value) {
            StringBuilder result = new StringBuilder();
            for (char ch : value.toCharArray()) {
                if (ch < 32 || Character.isSurrogate(ch))
                    result.append(String.format("\\u%04x", (int) ch));
                else {
                    if (ch == '"' || ch == '\\')
                        result.append('\\');
                    result.append(ch);
                }
            }
            return result.toString();
        }

    }

    /**
     * Writes configurations grouped by file type in stable input order.
     *
     * @param outputVersion aggregate baseline directory
     * @param selected      configuration files from active baselines
     * @throws IOException when metadata cannot be read or written
     */
    private void processVersion(String outputVersion, List<Path> selected) throws IOException {
        Path outputPath = outputBaseDirectory.resolve(outputVersion);
        Files.createDirectories(outputPath);
        Map<String, List<Path>> configurations = selected.stream().collect(
                Collectors.groupingBy(path -> path.getFileName().toString(), TreeMap::new, Collectors.toList()));
        for (var entry : configurations.entrySet()) {
            String type = entry.getKey();
            Files.writeString(outputPath.resolve(type), consolidateConfigurationFiles(entry.getValue(), type));
            log.info("Consolidated " + entry.getValue().size() + " " + type + " files");
        }
        displayConsolidationStatistics(outputVersion, outputPath, configurations.keySet());
    }

    /**
     * Tests whether a file name is supported for native-image consolidation.
     *
     * @param path the path to evaluate
     * @return true when the file should be consolidated
     */
    private boolean isSupportedNativeImageConfigurationFile(Path path) {
        String fileName = path.getFileName().toString();
        return (fileName.endsWith(".json") && !"index.json".equals(fileName))
                || NATIVE_IMAGE_PROPERTIES_CONFIG.equals(fileName);
    }

    /**
     * Locates the owning module under the innermost complete Native Image resource root. Directory inputs and ZIP
     * entries use their own file system's path segments.
     *
     * @param path resource file in an input directory or archive
     * @return index of the artifact identifier, or a negative value for a foreign or incomplete path
     */
    private int metadataOwner(Path path) {
        for (int i = path.getNameCount() - 5; i >= 0; i--) {
            if ("META-INF".equals(path.getName(i).toString())
                    && "native-image".equals(path.getName(i + 1).toString())) {
                return groupId.equals(path.getName(i + 2).toString()) ? i + 3 : -1;
            }
        }
        return -1;
    }

    /**
     * Extracts the baseline directory from a project resource.
     *
     * @param path resource file selected for this group
     * @return the version segment, or empty for a file directly under its owner
     */
    private Optional<String> metadataVersion(Path path) {
        int owner = metadataOwner(path);
        return owner >= 0 && owner + 2 < path.getNameCount() ? Optional.of(path.getName(owner + 1).toString())
                : Optional.empty();
    }

    /**
     * Determines if a module path should be excluded from processing. Excludes the current module and aggregated
     * modules to prevent circular dependencies.
     *
     * @param path the path to evaluate
     * @return true if the path should be excluded, false otherwise
     */
    private boolean shouldExcludeModule(Path path) {
        Path relativePath = projectRootDirectory.relativize(path.toAbsolutePath().normalize());
        if (relativePath.getNameCount() == 0) {
            return false;
        }
        String moduleName = relativePath.getName(0).toString();
        return excludedModules.contains(moduleName);
    }

    /**
     * Consolidates configuration files using appropriate merging strategy.
     *
     * @param files      list of configuration files to consolidate
     * @param configType the type/name of the configuration file
     * @return consolidated configuration content as a string
     */
    private String consolidateConfigurationFiles(List<Path> files, String configType) {
        if (NATIVE_IMAGE_PROPERTIES_CONFIG.equals(configType)) {
            return consolidateNativeImagePropertiesConfigurations(files);
        } else if (REACHABILITY_METADATA_CONFIG.equals(configType)) {
            return consolidateReachabilityMetadataConfigurations(files);
        } else if (configType.contains("resource-config")) {
            return consolidateResourceConfigurations(files);
        } else if (SERIALIZATION_CONFIG.equals(configType)) {
            return consolidateSerializationConfigurations(files);
        } else {
            // Default to array merging for most JSON configuration files
            return consolidateJsonArrayConfigurations(files);
        }
    }

    /**
     * Merges native properties without discarding JVM arguments or moving options across experimental scopes. The same
     * scalar may be repeated with the same value.
     *
     * @param files properties from active metadata baselines, in dependency order
     * @return stable Java properties text without a generated timestamp
     */
    private String consolidateNativeImagePropertiesConfigurations(List<Path> files) {
        Map<String, String> scalars = new TreeMap<>();
        Map<String, List<String>> values = new TreeMap<>();
        for (Path file : files) {
            Properties properties;
            try {
                String text = Files.readString(file);
                String last = text.replaceFirst(SPACE + "+\\z", "");
                if ((last.length() - last.replaceFirst("\\\\+$", "").length()) % 2 != 0) {
                    throw new IllegalArgumentException("Incomplete continuation in " + file);
                }
                properties = ArchiveVerifier.properties(new StringReader(text), file.toString());
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read metadata " + file, e);
            }
            for (String key : properties.stringPropertyNames()) {
                String value = properties.getProperty(key).replaceAll("^" + SPACE + "+|" + SPACE + "+\\z", "");
                if (value.isEmpty())
                    throw new IllegalArgumentException("Empty " + key + " in " + file);
                if (key.isEmpty())
                    throw new IllegalArgumentException("Empty property name in " + file);
                for (String reserved : List.of("Args", "JavaArgs", "ImageName")) {
                    if (reserved.equalsIgnoreCase(key) && !reserved.equals(key)) {
                        throw new IllegalArgumentException("Expected " + reserved + " in " + file);
                    }
                }
                if (key.equals("Args") || key.equals("JavaArgs")) {
                    boolean unlocked = false;
                    for (String word : value.split(SPACE + "+")) {
                        if (key.equals("Args") && word.matches("-H:[+-]UnlockExperimentalVMOptions")) {
                            if (unlocked == word.startsWith("-H:+")) {
                                throw new IllegalArgumentException("Unbalanced " + word + " in " + file);
                            }
                            unlocked = !unlocked;
                        } else {
                            option(scalars, word, key.equals("JavaArgs"));
                        }
                        values.computeIfAbsent(key, ignored -> new ArrayList<>()).add(word);
                    }
                    if (unlocked)
                        throw new IllegalArgumentException("Unclosed experimental option scope in " + file);
                } else {
                    if (key.equals("-H") || key.equals("-R") || !key.equals("ImageName") && ("=" + key + "=" + value)
                            .matches("(?s).*(?:" + SPACE + "|[:=])(?:-H:|-R:|--(?!" + SPACE + ").).*")) {
                        throw new IllegalArgumentException("Unexpected native options in " + key);
                    }
                    if (key.equals("ImageName") && value.matches("(?s).*" + SPACE + ".*")) {
                        throw new IllegalArgumentException("Invalid ImageName in " + file);
                    }
                    scalar(scalars, key.equals("ImageName") ? "-H:Name" : "property:" + key, value);
                    values.put(key, List.of(value));
                }
            }
        }
        StringBuilder output = new StringBuilder();
        values.forEach(
                (key, words) -> output.append(escapeProperty(key, true)).append(" = ").append(
                        words.stream().map(word -> escapeProperty(word, false)).collect(Collectors.joining(" \\\n  ")))
                        .append('\n'));
        return output.toString();
    }

    /**
     * Encodes one decoded property without the timestamp emitted by Properties.store.
     *
     * @param text property name or value
     * @param key  whether separators and comment markers must be escaped
     * @return text that round-trips through the properties reader
     */
    private String escapeProperty(String text, boolean key) {
        StringBuilder result = new StringBuilder();
        for (char ch : text.toCharArray()) {
            if (ch == '\\' || key && " :=#!".indexOf(ch) >= 0)
                result.append('\\');
            if (ch < 32 || Character.isSurrogate(ch))
                result.append(String.format("\\u%04x", (int) ch));
            else
                result.append(ch);
        }
        return result.toString();
    }

    /**
     * Compares scalar options across files and forwarding syntax. Repeatable compiler directives and feature
     * declarations keep their original order.
     *
     * @param seen scalar values already applied
     * @param word decoded argument
     * @param jvm  whether the argument was declared in JavaArgs
     */
    private void option(Map<String, String> seen, String word, boolean jvm) {
        if (jvm || word.startsWith("-J")) {
            String arg = jvm ? word : word.substring(2);
            if (arg.isEmpty())
                throw new IllegalArgumentException("Missing forwarded JVM argument");
            if (arg.matches("-XX:(CompileCommand|StartFlightRecording)=.*"))
                return;
            Matcher key = Pattern.compile("^(-Xm[sx]|-Xss|-D[^=]+|-XX:[+-]?[^=]+)").matcher(arg);
            if (key.find())
                scalar(seen, "jvm:" + key.group().replaceFirst("^-XX:[+-]", "-XX:"), arg);
        } else if (word.matches("-[HR]:[+-].+")) {
            scalar(seen, word.substring(0, 3) + word.substring(4), word.substring(3, 4));
        } else if (word.matches("-O([0-9]+|[bsz])")) {
            scalar(seen, "-H:Optimize", word.substring(2));
        } else if (word.matches("-D[^=].*")) {
            scalar(seen, word.split("=", 2)[0], word);
        } else {
            String[] parts = word.split("=", 2);
            if (parts[0].matches(
                    "-H:(Name|Class|Path|Optimize|CCompilerPath|NumberOfThreads)"
                            + "|--(target|libc|gc|march|parallelism)")
                    && parts.length == 2) {
                scalar(seen, parts[0], parts[1]);
            } else if (word.startsWith("--initialize-at-") || parts[0].equals("--features")) {
                if (parts.length != 2 || !parts[0].matches("--(initialize-at-(build|run)-time|features)")) {
                    throw new IllegalArgumentException("Invalid native option " + word);
                }
                for (String item : parts[1].split(",", -1)) {
                    if (item.isEmpty() || item.contains("="))
                        throw new IllegalArgumentException("Invalid " + word);
                    if (!parts[0].equals("--features"))
                        scalar(seen, "init:" + item, parts[0]);
                }
            }
        }
    }

    /**
     * Records one non-repeatable option and rejects incompatible assignments.
     *
     * @param seen  values by semantic option name
     * @param key   normalized option name
     * @param value effective value
     */
    private void scalar(Map<String, String> seen, String key, String value) {
        String previous = seen.putIfAbsent(key, value);
        if (value.isEmpty() || previous != null && !previous.equals(value)) {
            throw new IllegalArgumentException("Invalid or conflicting native option " + key);
        }
    }

    /**
     * Consolidates GraalVM 25 unified reachability metadata files.
     * <p>
     * Unlike the legacy {@code *-config.json} files, {@code reachability-metadata.json} is a single object whose
     * top-level fields contain arrays of metadata entries. Treating the whole file as an array entry produces invalid
     * nested metadata, so it needs a dedicated merge path.
     * </p>
     *
     * @param files list of reachability-metadata.json files to consolidate
     * @return consolidated reachability metadata content
     */
    private String consolidateReachabilityMetadataConfigurations(List<Path> files) {
        ReachabilityMetadata metadata = new ReachabilityMetadata();

        for (Path file : files) {
            try {
                Json json = new Json(file);
                if (!(json.read() instanceof Map<?, ?> document))
                    throw json.invalid();
                for (var entry : document.entrySet()) {
                    String section = (String) entry.getKey();
                    if ("comment".equals(section) && entry.getValue() instanceof String)
                        continue;
                    if ("foreign".equals(section) && entry.getValue() instanceof Map<?, ?> calls) {
                        for (var call : calls.entrySet()) {
                            if (!FOREIGN_SECTIONS.contains(call.getKey()))
                                throw json.invalid();
                            mergeRows(json, (String) call.getKey(), call.getValue(), metadata);
                        }
                    } else if (REACHABILITY_ARRAY_SECTIONS.contains(section)
                            || REACHABILITY_SERIALIZATION_SECTION.equals(section) || "jni".equals(section)) {
                        mergeRows(json, section, entry.getValue(), metadata);
                    } else {
                        throw json.invalid();
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read metadata " + file, e);
            }
        }
        return formatReachabilityMetadata(metadata);
    }

    /**
     * Boolean capabilities accepted on a unified reflection registration.
     */
    private static final Set<String> CLASS_FLAGS = Set.of(
            "unsafeAllocated",
            "serializable",
            "jniAccessible",
            "queryAllDeclaredMethods",
            "queryAllPublicMethods",
            "queryAllDeclaredConstructors",
            "queryAllPublicConstructors",
            "allDeclaredConstructors",
            "allPublicConstructors",
            "allDeclaredFields",
            "allPublicFields",
            "allDeclaredMethods",
            "allPublicMethods",
            "allDeclaredClasses",
            "allPublicClasses",
            "allRecordComponents",
            "allPermittedSubclasses",
            "allNestMembers",
            "allSigners");

    /**
     * Member lists have set semantics. Parameters, lambda interfaces and proxy interfaces retain their order.
     */
    private static final Set<String> MEMBERS = Set.of("fields", "methods", "queriedMethods");

    /**
     * Checks signatures before a member list is used as an unordered registration key.
     *
     * @param json   source document
     * @param fields normalized registration
     * @throws IOException if a member, flag or signature is invalid
     */
    private void validateMembers(Json json, Map<Object, Object> fields) throws IOException {
        for (var entry : fields.entrySet()) {
            Object key = entry.getKey();
            if (Set.of("type", "condition", "reason").contains(key))
                continue;
            if (CLASS_FLAGS.contains(key)) {
                if (!(entry.getValue() instanceof Boolean))
                    throw json.invalid();
                continue;
            }
            if (!MEMBERS.contains(key) || !(entry.getValue() instanceof List<?> members))
                throw json.invalid();
            boolean field = "fields".equals(key);
            var signatures = new HashSet<Object>();
            for (Object item : members) {
                if (!(item instanceof Map<?, ?> member) || !text(member.get("name")))
                    throw json.invalid();
                String name = (String) member.get("name");
                if (field) {
                    if (!signatures.add(name))
                        throw json.invalid();
                } else if (!strings(member.get("parameterTypes")) || name.matches("(?s).*[.;\\[/].*")
                        || !signatures.add(List.of(name, member.get("parameterTypes")))) {
                    throw json.invalid();
                }
                for (var property : member.entrySet()) {
                    Object attribute = property.getKey();
                    if ("name".equals(attribute) || !field && "parameterTypes".equals(attribute))
                        continue;
                    if (!(property.getValue() instanceof Boolean) || !("jniAccessible".equals(attribute)
                            || field && ("allowWrite".equals(attribute) || "allowUnsafeAccess".equals(attribute)))) {
                        throw json.invalid();
                    }
                }
            }
        }
    }

    /**
     * Checks the wildcard grammar shared with the aggregate resource matcher.
     *
     * @param glob nonblank resource path
     * @return whether each recursive wildcard occupies one complete, nonadjacent segment
     */
    private boolean validGlob(String glob) {
        boolean recursive = false;
        for (String part : glob.split("/", -1)) {
            if (part.isEmpty() || recursive && part.equals("**"))
                return false;
            recursive = part.equals("**");
            if (!recursive && part.replace("\\*", "x").contains("**"))
                return false;
        }
        return true;
    }

    /**
     * Checks the linker options supported by a foreign call direction.
     *
     * @param section call direction
     * @param row     registration with a validated parameter list for downcalls
     * @return whether the option structure and argument bounds are valid
     */
    private boolean validOptions(String section, Map<?, ?> row) {
        if (!row.containsKey("options"))
            return true;
        if (!(row.get("options") instanceof Map<?, ?> options))
            return false;
        for (var option : options.entrySet()) {
            if (!"downcalls".equals(section))
                return false;
            Object value = option.getValue();
            boolean valid = switch ((String) option.getKey()) {
                case "captureCallState" -> value instanceof Boolean;
                case "critical" -> value instanceof Map<?, ?> flags
                        && (flags.isEmpty() || flags.size() == 1 && flags.get("allowHeapAccess") instanceof Boolean);
                case "firstVariadicArg" -> value instanceof BigDecimal index && index.signum() >= 0
                        && index.stripTrailingZeros().scale() <= 0
                        && index.compareTo(BigDecimal.valueOf(((List<?>) row.get("parameterTypes")).size())) <= 0;
                default -> false;
            };
            if (!valid)
                return false;
        }
        return true;
    }

    /**
     * Validates each registration before merging. Legacy names are converted only at their declared locations, so
     * descriptions and string values retain their original meaning.
     *
     * @param json     source document
     * @param section  registration category or foreign call direction
     * @param rows     decoded registration array
     * @param metadata destination accumulator
     * @throws IOException if a registration is incomplete or ambiguous
     */
    private void mergeRows(Json json, String section, Object rows, ReachabilityMetadata metadata) throws IOException {
        if (!(rows instanceof List<?> registrations))
            throw json.invalid();
        for (Object item : registrations) {
            if (!(item instanceof Map<?, ?> row))
                throw json.invalid();
            Map<Object, Object> fields = new LinkedHashMap<>(row);
            Object reason = row.get("reason");
            if (row.containsKey("reason") && !(reason instanceof String)
                    && !(reason instanceof List<?> reasons && reasons.stream().allMatch(String.class::isInstance))) {
                throw json.invalid();
            }
            if (row.containsKey("condition")) {
                if (!(row.get("condition") instanceof Map<?, ?> condition) || condition.size() != 1
                        || !(text(condition.get("typeReached")) || text(condition.get("typeReachable")))) {
                    throw json.invalid();
                }
                if (condition.containsKey("typeReachable")) {
                    fields.put("condition", Map.of("typeReached", condition.get("typeReachable")));
                }
            }
            boolean foreign = FOREIGN_SECTIONS.contains(section);
            if (foreign) {
                boolean direct = section.equals("directUpcalls");
                if (!Set.of("reason", "condition", "parameterTypes", "returnType", "options", "class", "method")
                        .containsAll(row.keySet()) || !direct && (row.containsKey("class") || row.containsKey("method"))
                        || direct && !(text(row.get("class")) && text(row.get("method")))
                        || (!direct || row.containsKey("returnType")) && !text(row.get("returnType"))
                        || (!direct || row.containsKey("parameterTypes")) && !strings(row.get("parameterTypes"))
                        || !validOptions(section, row)) {
                    throw json.invalid();
                }
            } else if ("resources".equals(section)) {
                boolean bundle = row.containsKey("bundle");
                if (!Set.of("glob", "bundle", "condition", "locales", "module", "reason").containsAll(row.keySet())
                        || bundle == row.containsKey("glob") || !text(row.get(bundle ? "bundle" : "glob"))
                        || !bundle && !validGlob((String) row.get("glob"))
                        || row.containsKey("module") && !text(row.get("module"))
                        || row.containsKey("locales") && !(bundle && strings(row.get("locales"))))
                    throw json.invalid();
            } else {
                if (!section.equals("reflection") && !fields.containsKey("type"))
                    fields.put("type", fields.remove("name"));
                Object type = fields.get("type");
                if (!text(type) && !(type instanceof Map<?, ?> target && target.size() == 1
                        && (strings(target.get("proxy")) && !((List<?>) target.get("proxy")).isEmpty()
                                || target.get("lambda") instanceof Map<?, ?> lambda
                                        && text(lambda.get("declaringClass")) && strings(lambda.get("interfaces")))))
                    throw json.invalid();
                if (fields.containsKey("jniAccessibleType")) {
                    if (section.equals(REACHABILITY_SERIALIZATION_SECTION) || fields.containsKey("jniAccessible"))
                        throw json.invalid();
                    fields.put("jniAccessible", fields.remove("jniAccessibleType"));
                }
                validateMembers(json, fields);
                if (section.equals("jni"))
                    fields.put("jniAccessible", true);
                if (section.equals(REACHABILITY_SERIALIZATION_SECTION))
                    fields.put("serializable", true);
            }
            String object = fields.equals(row) ? json.original.get(row) : encode(fields);
            metadata.add(foreign || section.equals("resources") ? section : "reflection", fields, object);
        }
    }

    /**
     * Serializes a converted legacy entry while preserving nested arrays and escaped values.
     *
     * @param value decoded JSON value
     * @return complete JSON literal
     */
    private String encode(Object value) {
        if (value instanceof String text)
            return "\"" + Json.escape(text) + "\"";
        if (value instanceof Map<?, ?> fields)
            return fields.entrySet().stream().map(entry -> encode(entry.getKey()) + ":" + encode(entry.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
        if (value instanceof List<?> list)
            return list.stream().map(this::encode).collect(Collectors.joining(",", "[", "]"));
        return String.valueOf(value);
    }

    /**
     * Formats consolidated GraalVM 25 reachability metadata.
     *
     * @param metadata consolidated reachability metadata
     * @return formatted reachability-metadata.json content
     */
    private String formatReachabilityMetadata(ReachabilityMetadata metadata) {
        List<String> sections = new ArrayList<>();
        for (String section : REACHABILITY_ARRAY_SECTIONS) {
            List<String> entries = metadata.entries(section);
            if (!entries.isEmpty()) {
                sections.add(formatNamedJsonArray(section, entries, 2));
            }
        }
        if (metadata.hasForeignEntries()) {
            sections.add(formatForeignMetadata(metadata));
        }

        if (sections.isEmpty()) {
            return "{}";
        }
        return "{\n" + String.join(",\n", sections) + "\n}";
    }

    /**
     * Formats a named JSON array section.
     *
     * @param name    the section name
     * @param entries the JSON object entries
     * @param indent  the indentation width of the section name
     * @return formatted JSON array section
     */
    private String formatNamedJsonArray(String name, List<String> entries, int indent) {
        String sectionIndent = " ".repeat(indent);
        StringBuilder builder = new StringBuilder();
        builder.append(sectionIndent).append("\"").append(name).append("\": [\n");
        for (int i = 0; i < entries.size(); i++) {
            builder.append(indentJsonObject(entries.get(i), indent + 2));
            if (i < entries.size() - 1) {
                builder.append(",");
            }
            builder.append("\n");
        }
        builder.append(sectionIndent).append("]");
        return builder.toString();
    }

    /**
     * Formats nested foreign function metadata.
     *
     * @param metadata consolidated reachability metadata
     * @return formatted foreign metadata section
     */
    private String formatForeignMetadata(ReachabilityMetadata metadata) {
        List<String> sections = new ArrayList<>();
        for (String section : FOREIGN_SECTIONS) {
            List<String> entries = metadata.entries(section);
            if (!entries.isEmpty()) {
                sections.add(formatNamedJsonArray(section, entries, 4));
            }
        }
        return "  \"foreign\": {\n" + String.join(",\n", sections) + "\n  }";
    }

    /**
     * Consolidates GraalVM serialization configuration files while preserving the native-image agent object format.
     * <p>
     * Serialization metadata generated by the native-image agent is an object with {@code types},
     * {@code lambdaCapturingTypes}, and {@code proxies} arrays. Treating each full file object as a generic array entry
     * creates descriptors without a {@code name} attribute and makes GraalVM reject the final aggregate JAR.
     * </p>
     *
     * @param files list of serialization configuration files to consolidate
     * @return consolidated serialization configuration content
     */
    private String consolidateSerializationConfigurations(List<Path> files) {
        Map<String, List<String>> entries = new LinkedHashMap<>();
        Map<String, Set<String>> processedKeys = new LinkedHashMap<>();
        for (String section : SERIALIZATION_SECTIONS) {
            entries.put(section, new ArrayList<>());
            processedKeys.put(section, new LinkedHashSet<>());
        }

        for (Path file : files) {
            try {
                String content = Files.readString(file).trim();
                if (content.isEmpty()) {
                    continue;
                }
                if (content.startsWith("{")) {
                    mergeSerializationObject(content, entries, processedKeys);
                } else if (content.startsWith("[")) {
                    mergeSerializationArray(content, entries, processedKeys);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read metadata " + file, e);
            }
        }

        return formatSerializationConfiguration(entries);
    }

    /**
     * Merges a serialization configuration object into the section entry map.
     *
     * @param content       the object-form serialization configuration content
     * @param entries       section entries keyed by section name
     * @param processedKeys de-duplication keys keyed by section name
     */
    private void mergeSerializationObject(
            String content,
            Map<String, List<String>> entries,
            Map<String, Set<String>> processedKeys) {
        for (String section : SERIALIZATION_SECTIONS) {
            String arrayContent = extractNamedArrayContent(content, section);
            if (arrayContent != null) {
                addSerializationObjects(section, arrayContent, entries, processedKeys);
            }
        }
    }

    /**
     * Merges an array-form serialization configuration into the section entry map.
     *
     * @param content       the array-form serialization configuration content
     * @param entries       section entries keyed by section name
     * @param processedKeys de-duplication keys keyed by section name
     */
    private void mergeSerializationArray(
            String content,
            Map<String, List<String>> entries,
            Map<String, Set<String>> processedKeys) {
        String arrayContent = content.substring(1, content.length() - 1).trim();
        for (String object : extractJsonObjects(arrayContent)) {
            if (object.contains("\"types\"") || object.contains("\"lambdaCapturingTypes\"")
                    || object.contains("\"proxies\"")) {
                mergeSerializationObject(object, entries, processedKeys);
            } else if (object.contains("\"name\"")) {
                addSerializationObject("types", object, entries, processedKeys);
            }
        }
    }

    /**
     * Extracts the content of a named JSON array property.
     *
     * @param content   the JSON object content
     * @param arrayName the array property name
     * @return the inner array content, or {@code null} when the property is absent or malformed
     */
    private String extractNamedArrayContent(String content, String arrayName) {
        int nameStart = content.indexOf("\"" + arrayName + "\"");
        if (nameStart == -1) {
            return null;
        }
        int arrayStart = content.indexOf("[", nameStart);
        if (arrayStart == -1) {
            return null;
        }
        int arrayEnd = findMatchingBracket(content, arrayStart);
        if (arrayEnd == -1) {
            return null;
        }
        return content.substring(arrayStart + 1, arrayEnd).trim();
    }

    /**
     * Extracts the content of a named JSON object property.
     *
     * @param content    the JSON object content
     * @param objectName the object property name
     * @return the inner object content, or {@code null} when the property is absent or malformed
     */
    private String extractNamedObjectContent(String content, String objectName) {
        int nameStart = content.indexOf("\"" + objectName + "\"");
        if (nameStart == -1) {
            return null;
        }
        int objectStart = content.indexOf("{", nameStart);
        if (objectStart == -1) {
            return null;
        }
        int objectEnd = findMatchingBrace(content, objectStart);
        if (objectEnd == -1) {
            return null;
        }
        return content.substring(objectStart + 1, objectEnd).trim();
    }

    /**
     * Adds all JSON objects from a section array to the target map.
     *
     * @param section       the target serialization section
     * @param arrayContent  the inner array content
     * @param entries       section entries keyed by section name
     * @param processedKeys de-duplication keys keyed by section name
     */
    private void addSerializationObjects(
            String section,
            String arrayContent,
            Map<String, List<String>> entries,
            Map<String, Set<String>> processedKeys) {
        if (arrayContent.isEmpty()) {
            return;
        }
        for (String object : extractJsonObjects(arrayContent)) {
            addSerializationObject(section, object, entries, processedKeys);
        }
    }

    /**
     * Adds a JSON object to a serialization section if it has not already been added.
     *
     * @param section       the target serialization section
     * @param object        the JSON object content
     * @param entries       section entries keyed by section name
     * @param processedKeys de-duplication keys keyed by section name
     */
    private void addSerializationObject(
            String section,
            String object,
            Map<String, List<String>> entries,
            Map<String, Set<String>> processedKeys) {
        String trimmed = object.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return;
        }
        String key = normalizeJsonForComparison(trimmed);
        if (processedKeys.get(section).add(key)) {
            entries.get(section).add(trimmed);
        }
    }

    /**
     * Formats merged serialization metadata using the native-image agent object structure.
     *
     * @param entries section entries keyed by section name
     * @return formatted serialization configuration content
     */
    private String formatSerializationConfiguration(Map<String, List<String>> entries) {
        StringBuilder builder = new StringBuilder();
        builder.append("{\n");
        for (int sectionIndex = 0; sectionIndex < SERIALIZATION_SECTIONS.size(); sectionIndex++) {
            String section = SERIALIZATION_SECTIONS.get(sectionIndex);
            builder.append("  \"").append(section).append("\": [");
            List<String> objects = entries.get(section);
            if (!objects.isEmpty()) {
                builder.append("\n");
                for (int objectIndex = 0; objectIndex < objects.size(); objectIndex++) {
                    builder.append(indentJsonObject(objects.get(objectIndex), 4));
                    if (objectIndex < objects.size() - 1) {
                        builder.append(",");
                    }
                    builder.append("\n");
                }
                builder.append("  ");
            }
            builder.append("]");
            if (sectionIndex < SERIALIZATION_SECTIONS.size() - 1) {
                builder.append(",");
            }
            builder.append("\n");
        }
        builder.append("}");
        return builder.toString();
    }

    /**
     * Applies a consistent left indentation to a JSON object.
     *
     * @param object the JSON object content
     * @param spaces the number of spaces to prepend
     * @return the indented object content
     */
    private String indentJsonObject(String object, int spaces) {
        String prefix = " ".repeat(spaces);
        return Arrays.stream(object.strip().split("\\R")).map(String::strip).filter(line -> !line.isEmpty())
                .map(line -> prefix + line).collect(Collectors.joining("\n"));
    }

    /**
     * Consolidates JSON array configuration files with deduplication and structure preservation. Handles
     * reflect-config.json, proxy-config.json, and other array-based configurations.
     *
     * @param files list of JSON configuration files to consolidate
     * @return consolidated JSON array as a string
     */
    private String consolidateJsonArrayConfigurations(List<Path> files) {
        List<String> uniqueObjects = new ArrayList<>();
        Set<String> processedKeys = new HashSet<>();

        for (Path file : files) {
            try {
                String content = Files.readString(file).trim();

                // Remove outer array brackets if present
                if (content.startsWith("[") && content.endsWith("]")) {
                    content = content.substring(1, content.length() - 1).trim();
                }

                if (!content.isEmpty()) {
                    List<String> objects = extractJsonObjects(content);
                    for (String obj : objects) {
                        obj = obj.trim();
                        if (obj.startsWith("{") && obj.endsWith("}")) {
                            String key = normalizeJsonForComparison(obj);
                            if (!processedKeys.contains(key)) {
                                uniqueObjects.add(obj);
                                processedKeys.add(key);
                            }
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read metadata " + file, e);
            }
        }

        return formatJsonArray(uniqueObjects);
    }

    /**
     * Extracts individual JSON objects from a JSON string content.
     *
     * @param content the JSON content containing multiple objects
     * @return list of individual JSON object strings
     */
    private List<String> extractJsonObjects(String content) {
        List<String> objects = new ArrayList<>();
        StringBuilder currentObject = new StringBuilder();
        boolean escaped = false;
        boolean inObject = false;
        int braceDepth = 0;
        boolean inString = false;
        int index = 0;

        while (index < content.length()) {
            char character = content.charAt(index);

            if (character == '"' && !escaped)
                inString = !inString;
            escaped = character == '\\' && !escaped;

            // Detect object start
            if (character == '{' && !inString && !inObject) {
                inObject = true;
                braceDepth = 0;
                currentObject.setLength(0);
            }

            if (inObject) {
                currentObject.append(character);
                if (!inString) {
                    if (character == '{') {
                        braceDepth++;
                    } else if (character == '}') {
                        braceDepth--;
                    }
                }

                // Object completion detection
                if (braceDepth == 0 && character == '}') {
                    String objectStr = currentObject.toString().trim();
                    if (!objectStr.isEmpty()) {
                        objects.add(objectStr);
                    }
                    inObject = false;
                }
            }
            index++;
        }

        return objects;
    }

    /**
     * Normalizes JSON content for consistent comparison by removing formatting differences.
     *
     * @param jsonStr the JSON string to normalize
     * @return normalized JSON preserving case-sensitive identifiers
     */
    private String normalizeJsonForComparison(String jsonStr) {
        StringBuilder normalized = new StringBuilder();
        boolean inString = false;
        boolean escaped = false;

        for (int i = 0; i < jsonStr.length(); i++) {
            char character = jsonStr.charAt(i);

            if (escaped) {
                normalized.append(character);
                escaped = false;
                continue;
            }

            if (character == '\\') {
                normalized.append(character);
                escaped = true;
                continue;
            }

            if (character == '"') {
                inString = !inString;
                normalized.append(character);
                continue;
            }

            if (inString) {
                normalized.append(character);
            } else {
                // Skip whitespace outside of strings
                if (!Character.isWhitespace(character)) {
                    normalized.append(character);
                }
            }
        }

        return normalized.toString();
    }

    /**
     * Formats a list of JSON objects into a properly formatted JSON array string.
     *
     * @param objects list of JSON object strings
     * @return formatted JSON array string
     */
    private String formatJsonArray(List<String> objects) {
        StringBuilder jsonArray = new StringBuilder();
        jsonArray.append("[\n");

        for (int i = 0; i < objects.size(); i++) {
            jsonArray.append("  ").append(objects.get(i));
            if (i < objects.size() - 1) {
                jsonArray.append(",");
            }
            jsonArray.append("\n");
        }

        jsonArray.append("]");
        return jsonArray.toString();
    }

    /**
     * Tests whether a version shares the supplied major and minor components.
     *
     * @param version          the version to inspect
     * @param targetMajorMinor the target major and minor components
     * @return true when the version is compatible
     */
    private boolean hasSameMajorMinor(String version, int[] targetMajorMinor) {
        int[] candidateMajorMinor = majorMinor(version);
        return targetMajorMinor != null && candidateMajorMinor != null && candidateMajorMinor[0] == targetMajorMinor[0]
                && candidateMajorMinor[1] == targetMajorMinor[1];
    }

    /**
     * Extracts the major and minor numbers from a semantic version string.
     *
     * @param version the version string to parse
     * @return a two-element array containing major and minor numbers, or null when parsing fails
     */
    private int[] majorMinor(String version) {
        if (version == null) {
            return null;
        }
        String[] parts = version.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            return new int[] { Integer.parseInt(parts[0]), Integer.parseInt(parts[1]) };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Validates project metadata versions before sorting or resolving a baseline. Each numeric component must fit in a
     * signed Java integer and have canonical spelling.
     *
     * @param version unqualified project version
     * @throws IllegalArgumentException if a component is invalid or out of range
     */
    private static void checkVersion(String version) {
        if (!version.matches("(?:0|[1-9][0-9]{0,9})(?:\\.(?:0|[1-9][0-9]{0,9})){2}")) {
            throw new IllegalArgumentException("Invalid metadata version " + version);
        }
        for (String part : version.split("\\."))
            Integer.parseInt(part);
    }

    /**
     * Compares version strings numerically where possible.
     *
     * @param left  the left version
     * @param right the right version
     * @return negative, zero, or positive according to ascending version order
     */
    private int compareVersions(String left, String right) {
        String[] leftParts = left.split("\\.");
        String[] rightParts = right.split("\\.");
        int length = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < length; i++) {
            int leftValue = numericVersionPart(leftParts, i);
            int rightValue = numericVersionPart(rightParts, i);
            if (leftValue != rightValue) {
                return Integer.compare(leftValue, rightValue);
            }
        }
        return left.compareTo(right);
    }

    /**
     * Reads a numeric version segment.
     *
     * @param parts version segments
     * @param index segment index
     * @return numeric segment value, or zero for missing/non-numeric suffixes
     */
    private int numericVersionPart(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }
        Matcher matcher = Pattern.compile("^\\d+").matcher(parts[index]);
        if (!matcher.find()) {
            return 0;
        }
        return Integer.parseInt(matcher.group());
    }

    /**
     * Consolidates resource configuration files with adaptive structure preservation. Sorts resource patterns by Java
     * package alphabetical order.
     *
     * @param files list of resource-config.json files to consolidate
     * @return consolidated resource configuration as a string
     */
    private String consolidateResourceConfigurations(List<Path> files) {
        Set<String> allIncludes = new LinkedHashSet<>();
        Set<String> allBundles = new LinkedHashSet<>();
        boolean foundExistingIncludes = false;

        // Analyze all files for structure and content
        for (Path file : files) {
            try {
                String content = Files.readString(file);

                if (content.contains("\"includes\"")) {
                    foundExistingIncludes = true;
                    extractResourcePatterns(content, allIncludes);
                }

                if (content.contains("\"bundles\"")) {
                    extractBundles(content, allBundles);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read metadata " + file, e);
            }
        }

        if (foundExistingIncludes) {
            return mergeExistingResourceConfigurations(allIncludes, allBundles);
        } else {
            return createNewResourceConfiguration(allIncludes, allBundles);
        }
    }

    /**
     * Extracts resource patterns from configuration file content. Only extracts patterns from the "includes" array, not
     * from "bundles".
     *
     * @param content     the configuration file content
     * @param allIncludes set to store extracted patterns
     */
    private void extractResourcePatterns(String content, Set<String> allIncludes) {
        // Find the "includes" array
        int includesStart = content.indexOf("\"includes\"");
        if (includesStart == -1)
            return;

        int arrayStart = content.indexOf("[", includesStart);
        if (arrayStart == -1)
            return;

        int arrayEnd = findMatchingBracket(content, arrayStart);
        if (arrayEnd == -1)
            return;

        String includesArray = content.substring(arrayStart, arrayEnd + 1);

        // Extract pattern values from the includes array
        Pattern patternRegex = Pattern.compile("\"pattern\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = patternRegex.matcher(includesArray);

        while (matcher.find()) {
            String pattern = matcher.group(1);
            if (!pattern.isEmpty()) {
                allIncludes.add(pattern);
            }
        }
    }

    /**
     * Finds the matching closing bracket for an opening bracket.
     *
     * @param content the content to search
     * @param openPos position of the opening bracket
     * @return position of the matching closing bracket, or -1 if not found
     */
    private int findMatchingBracket(String content, int openPos) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = openPos; i < content.length(); i++) {
            char c = content.charAt(i);

            if (escaped) {
                escaped = false;
                continue;
            }

            if (c == '\\') {
                escaped = true;
                continue;
            }

            if (c == '"') {
                inString = !inString;
                continue;
            }

            if (!inString) {
                if (c == '[') {
                    depth++;
                } else if (c == ']') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }

        return -1;
    }

    /**
     * Finds the matching closing brace for an opening brace.
     *
     * @param content the content to search
     * @param openPos position of an opening brace
     * @return position of the matching closing brace, or -1 if not found
     */
    private int findMatchingBrace(String content, int openPos) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = openPos; i < content.length(); i++) {
            char c = content.charAt(i);

            if (escaped) {
                escaped = false;
                continue;
            }

            if (c == '\\') {
                escaped = true;
                continue;
            }

            if (c == '"') {
                inString = !inString;
                continue;
            }

            if (!inString) {
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
        }

        return -1;
    }

    /**
     * Extracts bundle objects from configuration file content.
     *
     * @param content    the configuration file content
     * @param allBundles set to store extracted bundle objects
     */
    private void extractBundles(String content, Set<String> allBundles) {
        // Find the "bundles" array
        int bundlesStart = content.indexOf("\"bundles\"");
        if (bundlesStart == -1)
            return;

        int arrayStart = content.indexOf("[", bundlesStart);
        if (arrayStart == -1)
            return;

        int arrayEnd = findMatchingBracket(content, arrayStart);
        if (arrayEnd == -1)
            return;

        String bundlesArray = content.substring(arrayStart + 1, arrayEnd).trim();
        if (bundlesArray.isEmpty())
            return;

        // Extract complete bundle objects (keep original indentation for now)
        List<String> bundleObjects = extractJsonObjects(bundlesArray);
        allBundles.addAll(bundleObjects);
    }

    /**
     * Merges existing resource-config.json files while preserving original structure. Currently simplified to use new
     * creation approach.
     *
     * @param allIncludes all discovered resource patterns
     * @param allBundles  all discovered bundle objects
     * @return merged resource configuration
     */
    private String mergeExistingResourceConfigurations(Set<String> allIncludes, Set<String> allBundles) {
        // Simplified approach: use new creation for now
        return createNewResourceConfiguration(allIncludes, allBundles);
    }

    /**
     * Creates a new resource-config.json file with standard structure.
     *
     * @param allIncludes resource patterns to include
     * @param allBundles  bundle objects to include
     * @return formatted resource configuration
     */
    private String createNewResourceConfiguration(Set<String> allIncludes, Set<String> allBundles) {
        List<String> sortedIncludes = new ArrayList<>(allIncludes);
        sortedIncludes.sort(this::compareByJavaPackage);

        StringBuilder configBuilder = new StringBuilder();
        configBuilder.append("{\n");
        configBuilder.append("  \"resources\": {\n");
        configBuilder.append("    \"includes\": [\n");

        for (int i = 0; i < sortedIncludes.size(); i++) {
            if (i > 0) {
                configBuilder.append(",\n");
            }
            configBuilder.append("      {\n");
            configBuilder.append("        \"pattern\": \"").append(sortedIncludes.get(i)).append("\"\n");
            configBuilder.append("      }");
        }

        configBuilder.append("\n    ]\n");
        configBuilder.append("  }");

        if (!allBundles.isEmpty()) {
            configBuilder.append(",\n  \"bundles\": [\n");
            int i = 0;
            for (String bundle : allBundles) {
                if (i > 0) {
                    configBuilder.append(",\n");
                }
                // Format bundle with standard 2-space indentation
                // Bundle object starts at 4 spaces (2 levels: bundles array + object)
                configBuilder.append(formatBundleObject(bundle));
                i++;
            }
            configBuilder.append("\n  ]");
        }

        configBuilder.append("\n}");
        return configBuilder.toString();
    }

    /**
     * Formats a bundle object with proper 2-space indentation. Ensures consistent formatting matching the rest of the
     * file.
     *
     * @param bundle the bundle JSON object to format
     * @return properly formatted bundle string
     */
    private String formatBundleObject(String bundle) {
        // Parse the bundle to extract name and locales
        String name = extractBundleName(bundle);
        List<String> locales = extractBundleLocales(bundle);

        StringBuilder result = new StringBuilder();
        result.append("    {\n"); // 4 spaces - bundle object start
        result.append("      \"name\": \"").append(name).append("\",\n"); // 6 spaces
        result.append("      \"locales\": [\n"); // 6 spaces

        for (int i = 0; i < locales.size(); i++) {
            result.append("        \"").append(locales.get(i)).append("\""); // 8 spaces
            if (i < locales.size() - 1) {
                result.append(",");
            }
            result.append("\n");
        }

        result.append("      ]\n"); // 6 spaces
        result.append("    }"); // 4 spaces - bundle object end

        return result.toString();
    }

    /**
     * Extracts the bundle name from a bundle JSON object.
     *
     * @param bundle the bundle JSON string
     * @return the bundle name
     */
    private String extractBundleName(String bundle) {
        Pattern pattern = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(bundle);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return "unknown";
    }

    /**
     * Extracts the locales array from a bundle JSON object.
     *
     * @param bundle the bundle JSON string
     * @return list of locale strings
     */
    private List<String> extractBundleLocales(String bundle) {
        List<String> locales = new ArrayList<>();

        // Find the locales array
        int localesStart = bundle.indexOf("\"locales\"");
        if (localesStart == -1)
            return locales;

        int arrayStart = bundle.indexOf("[", localesStart);
        if (arrayStart == -1)
            return locales;

        int arrayEnd = findMatchingBracket(bundle, arrayStart);
        if (arrayEnd == -1)
            return locales;

        String localesArray = bundle.substring(arrayStart + 1, arrayEnd);

        // Extract all quoted strings from the array
        Pattern pattern = Pattern.compile("\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(localesArray);

        while (matcher.find()) {
            locales.add(matcher.group(1));
        }

        return locales;
    }

    /**
     * Compares two resource paths by Java package alphabetical order.
     *
     * @param path1 the first resource path
     * @param path2 the second resource path
     * @return negative if the first path sorts before the second, zero if equal, positive otherwise
     */
    private int compareByJavaPackage(String path1, String path2) {
        String pkg1 = extractJavaPackageName(path1);
        String pkg2 = extractJavaPackageName(path2);

        int packageComparison = pkg1.compareTo(pkg2);
        if (packageComparison != 0) {
            return packageComparison;
        }

        return path1.compareTo(path2);
    }

    /**
     * Extracts Java package name from a resource path for sorting purposes.
     *
     * @param path the resource path
     * @return extracted package name
     */
    private String extractJavaPackageName(String path) {
        path = path.replaceFirst("^/", "");

        if (path.startsWith("META-INF/")) {
            return "META-INF";
        } else if (path.contains("/")) {
            String[] segments = path.split("/");
            if (segments.length >= 2) {
                return segments[0] + "." + segments[1];
            } else if (segments.length == 1) {
                return segments[0];
            }
        }

        return path;
    }

    /**
     * Generates the master metadata index file for the consolidated module.
     *
     * @param latestVersion     actual aggregate directory
     * @param allTestedVersions intersection of active rows
     * @param allowedPackages   packages from active rows
     * @param selectors         selectors from active rows
     * @throws IOException if file operations fail
     */
    private void generateTopIndex(
            String latestVersion,
            Set<String> allTestedVersions,
            Set<String> allowedPackages,
            Set<String> selectors) throws IOException {
        if (allowedPackages.isEmpty())
            allowedPackages.add(groupId);
        Optional<String> defaultForPattern = combineSelectors(selectors);
        StringBuilder metadataBuilder = new StringBuilder();
        metadataBuilder.append("[\n");
        metadataBuilder.append("  {\n");
        metadataBuilder.append("    \"latest\": true,\n");
        metadataBuilder.append("    \"override\": true,\n");
        metadataBuilder.append("    \"metadata-version\": \"").append(latestVersion).append("\",\n");
        if (defaultForPattern.isPresent()) {
            metadataBuilder.append("    \"default-for\": \"").append(Json.escape(defaultForPattern.get()))
                    .append("\",\n");
        }
        metadataBuilder.append("    \"tested-versions\": [\n");

        List<String> sortedVersions = allTestedVersions.stream().sorted(this::compareVersions).toList();

        for (int i = 0; i < sortedVersions.size(); i++) {
            metadataBuilder.append("      \"").append(sortedVersions.get(i)).append("\"");
            if (i < sortedVersions.size() - 1) {
                metadataBuilder.append(",");
            }
            metadataBuilder.append("\n");
        }

        metadataBuilder.append("    ],\n");
        metadataBuilder.append("    \"allowed-packages\": [\n");

        List<String> sortedPackages = allowedPackages.stream().sorted().toList();
        for (int i = 0; i < sortedPackages.size(); i++) {
            metadataBuilder.append("      \"").append(Json.escape(sortedPackages.get(i))).append("\"");
            if (i < sortedPackages.size() - 1) {
                metadataBuilder.append(",");
            }
            metadataBuilder.append("\n");
        }

        metadataBuilder.append("    ]\n");
        metadataBuilder.append("  }\n");
        metadataBuilder.append("]");

        Path metadataPath = outputBaseDirectory.resolve("index.json");
        Files.createDirectories(metadataPath.getParent());
        Files.writeString(metadataPath, metadataBuilder.toString());

        log.info("Latest version: " + latestVersion);
        log.info("All tested versions: " + String.join(", ", sortedVersions));
        log.info("Allowed packages: " + String.join(", ", sortedPackages));
        defaultForPattern.ifPresent(pattern -> log.info("Default-for: " + pattern));
    }

    /**
     * Combines distinct default-for selectors in a stable order.
     *
     * @param patterns selectors found in the dependency indexes
     * @return the combined selector, or empty if none were declared
     */
    private Optional<String> combineSelectors(Set<String> patterns) {
        if (patterns.isEmpty()) {
            return Optional.empty();
        }
        if (patterns.size() == 1) {
            return Optional.of(patterns.iterator().next());
        }
        List<String> sortedPatterns = patterns.stream().sorted().toList();
        log.warn(
                "Warning: Multiple default-for selectors found; merging them with regex alternation: "
                        + String.join(", ", sortedPatterns));
        return Optional
                .of(sortedPatterns.stream().map(pattern -> "(?:" + pattern + ")").collect(Collectors.joining("|")));
    }

    /**
     * Tests whether a path belongs to a module's authored native-image resources.
     *
     * @param path the path to evaluate
     * @return true for main source resources, excluding build outputs and test resources
     */
    private boolean isSourceNativeImageResource(Path path) {
        String pathText = path.toString().replace('\\', '/');
        return pathText.contains("/src/main/resources/META-INF/native-image/");
    }

    /**
     * Displays comprehensive consolidation statistics for a processed version.
     *
     * @param version            the version that was processed
     * @param outputPath         path to the generated configuration files
     * @param configurationTypes types of configuration files that were processed
     * @throws IOException if reading statistics fails
     */
    private void displayConsolidationStatistics(String version, Path outputPath, Set<String> configurationTypes)
            throws IOException {
        StringBuilder statistics = new StringBuilder();
        statistics.append("Version ").append(version).append(": ");

        for (String configType : configurationTypes) {
            Path configFile = outputPath.resolve(configType);
            if (Files.exists(configFile)) {
                String content = Files.readString(configFile);
                if (configType.contains("proxy-config")) {
                    statistics.append(countJsonArrayEntries(content)).append(" proxy configurations, ");
                } else if (configType.contains("reflect-config")) {
                    statistics.append(countJsonArrayEntries(content)).append(" reflection entries, ");
                } else if (configType.contains("resource-config")) {
                    statistics.append(countResourcePatterns(content)).append(" resource patterns, ");
                } else if (REACHABILITY_METADATA_CONFIG.equals(configType)) {
                    statistics.append(countReachabilityMetadataEntries(content))
                            .append(" reachability metadata entries, ");
                } else {
                    statistics.append(configType).append(" consolidated, ");
                }
            }
        }

        // Remove trailing comma and space
        if (statistics.length() > 2) {
            statistics.setLength(statistics.length() - 2);
        }

        log.info(statistics);
    }

    /**
     * Counts the number of entries in a JSON array.
     *
     * @param jsonContent the JSON array content
     * @return number of array entries
     */
    private int countJsonArrayEntries(String jsonContent) {
        return (int) jsonContent.chars().filter(ch -> ch == '{').count();
    }

    /**
     * Counts the number of resource patterns in resource-config.json.
     *
     * @param jsonContent the resource configuration content
     * @return number of resource patterns
     */
    private int countResourcePatterns(String jsonContent) {
        int includesIndex = jsonContent.indexOf("\"includes\"");
        if (includesIndex == -1)
            return 0;

        int arrayStart = jsonContent.indexOf("[", includesIndex);
        int arrayEnd = jsonContent.indexOf("]", arrayStart);
        if (arrayStart == -1 || arrayEnd == -1)
            return 0;

        String arrayContent = jsonContent.substring(arrayStart, arrayEnd + 1);
        return (int) arrayContent.chars().filter(ch -> ch == '"').count() / 2;
    }

    /**
     * Counts entries in GraalVM 25 reachability metadata.
     *
     * @param jsonContent reachability metadata content
     * @return number of metadata entries
     */
    private int countReachabilityMetadataEntries(String jsonContent) {
        int count = 0;
        for (String section : REACHABILITY_ARRAY_SECTIONS) {
            String arrayContent = extractNamedArrayContent(jsonContent, section);
            if (arrayContent != null) {
                count += extractJsonObjects(arrayContent).size();
            }
        }
        String foreignContent = extractNamedObjectContent(jsonContent, "foreign");
        if (foreignContent != null) {
            for (String section : FOREIGN_SECTIONS) {
                String arrayContent = extractNamedArrayContent(foreignContent, section);
                if (arrayContent != null) {
                    count += extractJsonObjects(arrayContent).size();
                }
            }
        }
        return count;
    }

    /**
     * Collects registrations by section in stable input order. Deduplication preserves case-sensitive type names,
     * activation conditions and member declarations.
     *
     * @author Kimi Liu
     */
    private static final class ReachabilityMetadata {

        /**
         * Maps each semantic registration to its first representation in input order.
         */
        private final Map<String, Map<Map<Object, Object>, String>> sections = new LinkedHashMap<>();

        /**
         * Uses structural map equality for JSON objects and set equality for validated member lists. Keeps the first
         * original registration, including explanatory text, for output.
         *
         * @param section normalized metadata section or call direction
         * @param fields  decoded and validated fields
         * @param object  original or converted JSON representation
         */
        private void add(String section, Map<Object, Object> fields, String object) {
            fields.remove("reason");
            for (String key : MEMBERS) {
                if (fields.get(key) instanceof List<?> members)
                    fields.put(key, new HashSet<>(members));
            }
            if (fields.get("options") instanceof Map<?, ?> options
                    && options.get("firstVariadicArg") instanceof BigDecimal index) {
                var normalized = new HashMap<Object, Object>(options);
                normalized.put("firstVariadicArg", index.stripTrailingZeros());
                fields.put("options", normalized);
            }
            sections.computeIfAbsent(section, ignored -> new LinkedHashMap<>()).putIfAbsent(fields, object);
        }

        /**
         * Returns top-level entries for a section.
         *
         * @param section the section name
         * @return section entries
         */
        private List<String> entries(String section) {
            return List.copyOf(sections.getOrDefault(section, Map.of()).values());
        }

        /**
         * Tests whether any foreign metadata entries have been accumulated.
         *
         * @return true if the foreign object should be written
         */
        private boolean hasForeignEntries() {
            return FOREIGN_SECTIONS.stream().anyMatch(sections::containsKey);
        }

    }

}
