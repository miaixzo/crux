package org.miaixz.maven.groom;

/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import org.miaixz.maven.groom.shade.ShadeArtifacts;

/**
 * Consolidates the active Native Image baselines from the selected runtime artifacts or a source tree. The goal stages
 * metadata and the configured JARs together before replacing existing outputs.
 *
 * @author Kimi Liu
 */
@Mojo(name = "native-image", defaultPhase = LifecyclePhase.PACKAGE, requiresDependencyResolution = ResolutionScope.RUNTIME, threadSafe = true)
public class NativeImageMojo extends AbstractGroomMojo {

    /**
     * The jar path segment that stores native-image metadata.
     */
    private static final String NATIVE_IMAGE_PATH = "META-INF/native-image";

    /**
     * The default vendor written to rewritten jar manifests.
     */
    private static final String DEFAULT_VENDOR = "miaixz.org";

    /**
     * Current Maven project.
     */
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    /**
     * Explicit directory input. Otherwise use the selected Shade dependencies or the project siblings.
     */
    @Parameter(property = "groom.nativeImage.projectRootDirectory")
    private File projectRootDirectory;

    /**
     * Project classes directory used as native-image metadata output base.
     */
    @Parameter(property = "groom.nativeImage.classesDirectory", defaultValue = "${project.build.outputDirectory}")
    private File classesDirectory;

    /**
     * Main jar file to rewrite.
     */
    @Parameter(property = "groom.nativeImage.jarFile", defaultValue = "${project.build.directory}/${project.build.finalName}.jar")
    private File jarFile;

    /**
     * Sources jar file to rewrite.
     */
    @Parameter(property = "groom.nativeImage.sourcesJarFile", defaultValue = "${project.build.directory}/${project.build.finalName}-sources.jar")
    private File sourcesJarFile;

    /**
     * Version used to select a compatible metadata baseline. Each input contributes its own compatible baseline to the
     * aggregate.
     */
    @Parameter(property = "groom.nativeImage.version", defaultValue = "${project.version}")
    private String nativeImageVersion;

    /**
     * Module directory names excluded from native-image metadata scans.
     */
    @Parameter(property = "groom.nativeImage.excludedModules")
    private List<String> excludedModules;

    /**
     * If {@code true}, the native-image goal will be skipped.
     */
    @Parameter(property = "groom.nativeImage.skip", defaultValue = "false")
    private boolean skipNativeImage;

    /**
     * If {@code true}, the main project jar will be rewritten.
     */
    @Parameter(property = "groom.nativeImage.rewriteJar", defaultValue = "true")
    private boolean rewriteJar;

    /**
     * If {@code true}, the sources jar will be rewritten when it exists.
     */
    @Parameter(property = "groom.nativeImage.rewriteSourcesJar", defaultValue = "true")
    private boolean rewriteSourcesJar;

    /**
     * Reproducible archive timestamp supplied as epoch seconds or an ISO-8601 instant.
     */
    @Parameter(property = "project.build.outputTimestamp", defaultValue = "${project.build.outputTimestamp}")
    private String outputTimestamp;

    /**
     * Vendor value written into rewritten jar manifests.
     */
    @Parameter(property = "groom.nativeImage.vendor", defaultValue = DEFAULT_VENDOR)
    private String vendor;

    /**
     * Constructs a new native-image goal.
     */
    public NativeImageMojo() {

        super();
    }

    /**
     * Executes native-image metadata consolidation and artifact rewriting.
     *
     * @throws MojoExecutionException when the goal cannot complete
     */
    @Override
    public void execute() throws MojoExecutionException {
        if (shouldSkip()) {
            getLog().info("Native-image grooming skipped.");
            return;
        }
        try (var inputs = new ShadeArtifacts()) {
            var excluded = effectiveNativeImageExcludedModules();
            var resources = projectRootDirectory == null ? inputs.resources(project, excluded) : null;
            Path root = projectRootDirectory == null ? absolute(project.getBasedir()).getParent()
                    : absolute(projectRootDirectory);
            if (root.equals(absolute(project.getBasedir()).getParent())) {
                excluded.add(project.getBasedir().getName());
            }
            Map<Path, Path> outputs = new LinkedHashMap<>();
            try {
                Path metadata = stage(nativeImageDirectory().resolve(project.getGroupId()), outputs);
                new NativeImageMerger(root, metadata.resolve(project.getArtifactId()), moduleIdentifier(), excluded,
                        resources, project.getResources(), getLog()).execute(nativeImageVersion);
                Files.createDirectories(metadata);
                var rewriter = new NativeImageJarRewriter(project.getGroupId(), project.getArtifactId(),
                        project.getVersion(), vendor, outputTimestamp);
                if (rewriteJar && Files.exists(absolute(jarFile))) {
                    Path jar = absolute(jarFile);
                    rewriter.rewrite(jar, metadata, stage(jar, outputs), null);
                }
                if (rewriteSourcesJar && Files.exists(absolute(sourcesJarFile))) {
                    Path jar = absolute(sourcesJarFile);
                    rewriter.rewrite(
                            jar,
                            metadata,
                            stage(jar, outputs),
                            Path.of(project.getBuild().getSourceDirectory()));
                }
                replace(outputs);
            } finally {
                for (Path directory : outputs.values()) {
                    if (!Files.exists(directory.resolve("previous"))) {
                        try {
                            deleteDirectory(directory);
                        } catch (IOException cleanup) {
                            getLog().warn("Could not clean staging directory " + directory, cleanup);
                        }
                    }
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new MojoExecutionException("Could not groom native-image metadata", e);
        }
    }

    /**
     * Reserves a sibling directory so each replacement stays on its destination file system.
     *
     * @param target  final output
     * @param outputs destinations and their private staging directories
     * @return path for the new file or directory
     * @throws IOException if staging fails or targets overlap
     */
    private Path stage(Path target, Map<Path, Path> outputs) throws IOException {
        for (Path previous : outputs.keySet()) {
            if (target.startsWith(previous) || previous.startsWith(target)) {
                throw new IOException("Overlapping native outputs " + previous + " and " + target);
            }
        }
        Files.createDirectories(target.getParent());
        Path directory = Files.createTempDirectory(target.getParent(), ".groom-");
        outputs.put(target, directory);
        return directory.resolve("next");
    }

    /**
     * Installs the complete set, restoring earlier outputs in reverse order on failure. Retains the backup path for
     * manual recovery if the file system refuses a rollback.
     *
     * @param outputs staged destinations in installation order
     * @throws IOException if an output cannot be installed
     */
    private void replace(Map<Path, Path> outputs) throws IOException {
        var changed = new LinkedHashSet<Path>();
        try {
            for (var entry : outputs.entrySet()) {
                Path target = entry.getKey();
                Path directory = entry.getValue();
                if (Files.exists(target))
                    Files.move(target, directory.resolve("previous"));
                changed.add(target);
                Files.move(directory.resolve("next"), target);
            }
        } catch (IOException | RuntimeException failure) {
            for (Path target : changed.reversed()) {
                Path backup = outputs.get(target).resolve("previous");
                try {
                    if (!Files.exists(outputs.get(target).resolve("next")))
                        deleteDirectory(target);
                    if (Files.exists(backup))
                        Files.move(backup, target);
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(new IOException("Check retained native output " + backup, rollback));
                }
            }
            throw failure;
        }
        for (Path directory : outputs.values()) {
            try {
                deleteDirectory(directory.resolve("previous"));
            } catch (IOException cleanup) {
                getLog().warn("Could not remove previous native output in " + directory, cleanup);
            }
        }
    }

    /**
     * Tests whether the native-image goal should be skipped.
     *
     * @return {@code true} when the goal-specific skip flag is enabled
     */
    @Override
    protected boolean shouldSkipGoal() {
        return skipNativeImage;
    }

    /**
     * Resolves the native-image metadata directory under project classes.
     *
     * @return the native-image metadata directory
     */
    private Path nativeImageDirectory() {
        return absolute(classesDirectory).resolve(NATIVE_IMAGE_PATH);
    }

    /**
     * Returns the Maven module identifier.
     *
     * @return the Maven module identifier
     */
    private String moduleIdentifier() {
        return project.getGroupId() + ":" + project.getArtifactId();
    }

    /**
     * Resolves the effective native-image module exclusions.
     *
     * @return the effective native-image module exclusions
     */
    private LinkedHashSet<String> effectiveNativeImageExcludedModules() {
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        if (excludedModules != null) {
            addModuleNames(modules, excludedModules);
        }
        return modules;
    }

    /**
     * Adds normalized module names to the target set.
     *
     * @param target the target module name set
     * @param source the source module names
     */
    private void addModuleNames(Set<String> target, Collection<String> source) {
        for (String module : source) {
            if (module == null) {
                continue;
            }
            String name = module.trim();
            if (!name.isEmpty()) {
                target.add(name);
            }
        }
    }

    /**
     * Resolves a file to an absolute normalized path.
     *
     * @param file the file to resolve
     * @return the absolute normalized path
     */
    private Path absolute(File file) {
        return file.toPath().toAbsolutePath().normalize();
    }

    /**
     * Deletes a directory recursively when it exists.
     *
     * @param directory the directory to delete
     * @throws IOException when deletion fails
     */
    private void deleteDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

}
