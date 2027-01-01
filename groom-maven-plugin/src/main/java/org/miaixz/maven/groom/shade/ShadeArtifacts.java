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
package org.miaixz.maven.groom.shade;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.SelectorUtils;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import org.miaixz.maven.groom.verify.ArchiveVerifier;

/**
 * Opens the owned metadata of the runtime JARs selected by a Shade execution. Only the coordinate directory belonging
 * to each dependency participates in the merge. Unrelated third-party resources stay in the shaded archive.
 *
 * @author Kimi Liu
 */
public final class ShadeArtifacts implements AutoCloseable {

    /**
     * Maven coordinates of the plugin that owns the effective artifact selection.
     */
    public static final String PLUGIN = "org.apache.maven.plugins:maven-shade-plugin";

    /**
     * ZIP file systems backing the paths until the merger has consumed them.
     */
    private final List<FileSystem> archives = new ArrayList<>();

    /**
     * Creates an empty scope for a single packaging operation.
     */
    public ShadeArtifacts() {
        // No initialization required.
    }

    /**
     * Applies the effective Shade filters to the final archives. Each retained dependency descriptor must match both
     * its Maven coordinates and its original bytes.
     *
     * @param project  project owning the shaded archives
     * @param selected resolved runtime inputs from the active Shade execution
     * @throws Exception if a descriptor is excluded, unowned, modified or ambiguous
     */
    public static void verifyDescriptors(MavenProject project, List<Artifact> selected) throws Exception {
        var plugin = project.getPlugin(PLUGIN);
        var config = (Xpp3Dom) executions(plugin).getFirst().getConfiguration();
        var filters = config == null ? null : config.getChild("filters");
        if (filters == null && plugin.getConfiguration() instanceof Xpp3Dom defaults) {
            filters = defaults.getChild("filters");
        }
        var build = project.getBuild();
        for (String suffix : List.of(".jar", "-sources.jar")) {
            var file = Path.of(build.getDirectory(), build.getFinalName() + suffix);
            try (var archive = new ZipFile(file.toFile())) {
                var entries = archive.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith("META-INF/maven/"))
                        continue;
                    String[] parts = name.split("/", -1);
                    if (parts.length != 5 || !List.of("pom.xml", "pom.properties").contains(parts[4])) {
                        throw new IOException("Unexpected Maven descriptor " + name);
                    }
                    boolean own = parts[2].equals(project.getGroupId()) && parts[3].equals(project.getArtifactId());
                    Artifact owner = project.getArtifact();
                    if (!own) {
                        var candidates = selected.stream()
                                .filter(a -> parts[2].equals(a.getGroupId()) && parts[3].equals(a.getArtifactId()))
                                .toList();
                        if (candidates.size() != 1)
                            throw new IOException("Unknown or ambiguous descriptor " + name);
                        owner = candidates.getFirst();
                    }
                    if (filters != null)
                        checkFilters(filters, owner, name);
                    ArchiveVerifier.descriptor(archive, name, parts[2] + ":" + parts[3] + ":jar", owner.getVersion());
                    if (!own)
                        compare(archive, name, owner, suffix);
                }
            }
        }
    }

    /**
     * Applies every matching filter, including implicit exclusions from include lists.
     *
     * @param filters effective filter configuration
     * @param owner   artifact matched by the selector
     * @param name    descriptor path within the output
     * @throws IOException if a filter is invalid or excludes the descriptor
     */
    private static void checkFilters(Xpp3Dom filters, Artifact owner, String name) throws IOException {
        for (var filter : filters.getChildren("filter")) {
            var selector = filter.getChild("artifact");
            if (selector == null || selector.getValue() == null || selector.getValue().isBlank()
                    || selector.getValue().contains("${")) {
                throw new IOException("Invalid Shade filter selector");
            }
            if (!matches(List.of(selector.getValue().trim()), owner))
                continue;
            var includes = patterns(filter, "includes");
            var implicit = filter.getChild("excludeDefaults");
            boolean restrict = implicit == null || !"false".equalsIgnoreCase(implicit.getValue());
            if ((restrict && !includes.isEmpty() && includes.stream().noneMatch(p -> SelectorUtils.matchPath(p, name)))
                    || patterns(filter, "excludes").stream().anyMatch(p -> SelectorUtils.matchPath(p, name))) {
                throw new IOException("Excluded Maven descriptor " + name);
            }
        }
    }

    /**
     * Compares a retained descriptor with the corresponding main or sources JAR.
     *
     * @param archive shaded output containing the descriptor
     * @param name    descriptor path shared by both archives
     * @param owner   resolved input artifact
     * @param suffix  archive suffix identifying the main or sources JAR
     * @throws IOException if the descriptor is absent from the input or its bytes changed
     */
    private static void compare(ZipFile archive, String name, Artifact owner, String suffix) throws IOException {
        Path input = owner.getFile().toPath();
        if (suffix.startsWith("-sources")) {
            input = input.resolveSibling(owner.getArtifactId() + "-" + owner.getVersion() + suffix);
        }
        try (var source = new ZipFile(input.toFile())) {
            var original = source.getEntry(name);
            if (original == null)
                throw new IOException("Unrecorded descriptor " + name);
            try (var left = source.getInputStream(original);
                    var right = archive.getInputStream(archive.getEntry(name))) {
                if (!Arrays.equals(left.readAllBytes(), right.readAllBytes())) {
                    throw new IOException("Modified Maven descriptor " + name);
                }
            }
        }
    }

    /**
     * Finds the active Shade executions shared by the SPI extension and the archive reader.
     *
     * @param plugin effective Shade plugin, or null if absent
     * @return active packaging executions in declaration order
     */
    public static List<PluginExecution> executions(Plugin plugin) {
        if (plugin == null)
            return List.of();
        return plugin.getExecutions().stream()
                .filter(e -> e.getGoals().contains("shade") && !"none".equals(e.getPhase())).toList();
    }

    /**
     * Resolves the runtime JARs shared by aggregation and independent release checks.
     *
     * @param project project with resolved runtime dependencies
     * @return selected dependencies, or null when Shade is absent
     * @throws IOException if the selection is ambiguous or a selected archive cannot be read
     */
    public static List<Artifact> select(MavenProject project) throws IOException {
        var plugin = project.getPlugin(PLUGIN);
        var executions = executions(plugin);
        if (executions.isEmpty())
            return null;
        if (executions.size() != 1)
            throw new IOException("Ambiguous Shade execution for " + project.getId());
        var config = (Xpp3Dom) executions.getFirst().getConfiguration();
        var selection = config == null ? null : config.getChild("artifactSet");
        if (selection == null && plugin.getConfiguration() instanceof Xpp3Dom defaults) {
            selection = defaults.getChild("artifactSet");
        }
        var includes = patterns(selection, "includes");
        var excludes = patterns(selection, "excludes");
        List<Artifact> selected = new ArrayList<>();
        for (Artifact artifact : project.getArtifacts()) {
            if ("jar".equals(artifact.getType()) && (includes.isEmpty() || matches(includes, artifact))
                    && !matches(excludes, artifact)) {
                if (artifact.getFile() == null || !artifact.getFile().isFile()) {
                    throw new IOException("Unresolved Shade input " + artifact);
                }
                selected.add(artifact);
            }
        }
        if (selected.isEmpty())
            throw new IOException("No resolved Shade inputs for " + project.getId());
        return selected;
    }

    /**
     * Opens indexed metadata only for dependencies in the project group. Shade keeps third-party resources in their
     * original locations without requiring a project index.
     *
     * @param project  project with resolved dependencies
     * @param excluded identifiers explicitly excluded from metadata consolidation
     * @return owned resource paths, or null to use directory discovery
     * @throws IOException if resolution fails or an owner is ambiguous
     */
    public List<Path> resources(MavenProject project, Set<String> excluded) throws IOException {
        var selected = select(project);
        if (selected == null)
            return null;
        Set<String> owners = new HashSet<>();
        List<Path> resources = new ArrayList<>();
        for (Artifact artifact : selected) {
            if (!project.getGroupId().equals(artifact.getGroupId()) || excluded.contains(artifact.getArtifactId()))
                continue;
            String owner = artifact.getGroupId() + "/" + artifact.getArtifactId();
            FileSystem archive = FileSystems.newFileSystem(artifact.getFile().toPath());
            archives.add(archive);
            Path root = archive.getPath("/META-INF/native-image/" + owner);
            if (!Files.exists(root))
                continue;
            if (!Files.isRegularFile(root.resolve("index.json")) || !owners.add(owner)) {
                throw new IOException("Missing index or duplicate native metadata for " + owner);
            }
            try (var files = Files.walk(root)) {
                files.filter(Files::isRegularFile).sorted().forEach(resources::add);
            }
        }
        return resources;
    }

    /**
     * Extracts selectors from the configured artifact set.
     *
     * @param selection optional artifact set
     * @param field     selector list name
     * @return selectors in declaration order
     */
    private static List<String> patterns(Xpp3Dom selection, String field) {
        var list = selection == null ? null : selection.getChild(field);
        if (list == null)
            return List.of();
        List<String> values = new ArrayList<>();
        for (var child : list.getChildren()) {
            String pattern = child.getValue();
            if (pattern == null || pattern.isBlank() || pattern.contains("${")) {
                throw new IllegalArgumentException("Invalid Shade selector in " + field);
            }
            values.add(pattern.trim());
        }
        return values;
    }

    /**
     * Matches Shade's group, artifact, optional type and classifier syntax. In the three-part form the last component
     * is the classifier.
     *
     * @param patterns configured selectors
     * @param artifact resolved runtime artifact
     * @return whether any selector matches
     */
    private static boolean matches(List<String> patterns, Artifact artifact) {
        for (String pattern : patterns) {
            String[] parts = pattern.split(":", -1);
            String classifier = artifact.hasClassifier() ? artifact.getClassifier() : "";
            if (parts.length > 4)
                throw new IllegalArgumentException("Invalid Shade selector " + pattern);
            if (SelectorUtils.match(parts[0], artifact.getGroupId())
                    && (parts.length < 2 || SelectorUtils.match(parts[1], artifact.getArtifactId()))
                    && (parts.length < 4 || SelectorUtils.match(parts[2], artifact.getType()))
                    && (parts.length < 3 || SelectorUtils.match(parts[parts.length - 1], classifier)))
                return true;
        }
        return false;
    }

    /**
     * Closes all inputs even if an earlier ZIP failed to close.
     *
     * @throws IOException if a file system could not be closed
     */
    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (FileSystem archive : archives) {
            try {
                archive.close();
            } catch (IOException error) {
                if (failure == null)
                    failure = error;
                else
                    failure.addSuppressed(error);
            }
        }
        archives.clear();
        if (failure != null)
            throw failure;
    }

}
