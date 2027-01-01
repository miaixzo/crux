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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import org.apache.maven.model.Model;
import org.codehaus.plexus.util.SelectorUtils;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import com.sun.source.tree.ClassTree;
import com.sun.source.util.JavacTask;

/**
 * Reconciles project sources and class files with the archive inventory and Maven compiler records. Additional source
 * roots and ambiguous declarations are checked against the project model and javac syntax tree.
 *
 * @author Kimi Liu
 */
final class CompilerVerifier {

    /**
     * Prevents instantiation of this stateless verification utility.
     */
    private CompilerVerifier() {
        // No initialization required.
    }

    /**
     * Reconcile the plan with the project tree even when the compiler status files are absent.
     *
     * @param directory project source or output directory
     * @param suffix    file suffix owned by this inventory
     * @param expected  relative paths supplied by the archive reader
     * @throws Exception when the project contains missing or unreported files
     */
    private static void inventory(Path directory, String suffix, Set<String> expected) throws Exception {
        var missing = new HashSet<>(expected);
        if (!Files.notExists(directory)) {
            try (var files = Files.find(
                    directory,
                    Integer.MAX_VALUE,
                    (path, attrs) -> !attrs.isDirectory() && path.toString().endsWith(suffix))) {
                for (Path file : files.toList()) {
                    String name = directory.relativize(file).toString().replace('\\', '/');
                    if (!missing.remove(name))
                        throw new IllegalArgumentException("Unreported file " + file);
                }
            }
        }
        if (!missing.isEmpty())
            throw new IllegalArgumentException("Missing files in " + directory + ": " + missing);
    }

    /**
     * Compares both directions of the compiler file lists. Parse only generated, nonstandard or potentially multi-type
     * sources with annotation processing disabled.
     *
     * @param project archive reader inventory
     * @param model   coordinate-checked project model
     * @throws Exception if the compiler or filesystem disagrees with the inventory
     */
    static void verify(VerificationPlan.Module project, Model model) throws Exception {
        Path module = project.root();
        Path source = module.resolve("src/main/java");
        inventory(source, ".java", project.sources());
        inventory(module.resolve("target/classes"), ".class", project.classes());
        verify(module, model, project.sources(), project.classes(), project.ambiguous());
    }

    /**
     * Reconciles a verified archive inventory with Maven compiler inputs and outputs.
     *
     * @param module    module directory used by Maven
     * @param model     source model declaring compilation filters
     * @param sources   Java source paths relative to the source root
     * @param classes   class paths relative to the output directory
     * @param ambiguous source paths requiring declaration analysis
     * @throws Exception if compilation and packaging disagree
     */
    static void verify(Path module, Model model, Set<String> sources, Set<String> classes, Set<String> ambiguous)
            throws Exception {
        Path source = module.resolve("src/main/java");
        Path status = module.resolve("target/maven-status/maven-compiler-plugin/compile");
        Set<String> inputs = new HashSet<>();
        Set<String> generated = new HashSet<>();
        Set<String> recorded = new HashSet<>();
        if (Files.isDirectory(status)) {
            try (var files = Files.walk(status)) {
                for (Path list : files.filter(Files::isRegularFile).toList()) {
                    if (list.endsWith("createdFiles.lst")) {
                        for (String name : Files.readAllLines(list)) {
                            if (name.endsWith(".class"))
                                recorded.add(name.replace('\\', '/'));
                        }
                    } else if (list.endsWith("inputFiles.lst")) {
                        var lines = Files.readAllLines(list).stream().filter(line -> !line.isEmpty()).toList();
                        if (lines.isEmpty())
                            throw new IllegalArgumentException("Empty compiler inventory " + list);
                        for (String name : lines) {
                            Path file = module.resolve(name).normalize();
                            if (!name.endsWith(".java") || !Files.isRegularFile(file)) {
                                throw new IllegalArgumentException("Invalid compiler input " + name);
                            }
                            if (!file.startsWith(source) && file.toRealPath().startsWith(source.toRealPath())) {
                                file = source.resolve(source.toRealPath().relativize(file.toRealPath()));
                            }
                            if (!file.startsWith(source)) {
                                generated.add(file.toString());
                                continue;
                            }
                            String relative = source.relativize(file).toString().replace('\\', '/');
                            if (!sources.contains(relative)) {
                                throw new IllegalArgumentException("Unknown compiler input " + relative);
                            }
                            inputs.add(relative);
                        }
                    }
                }
            }
        }
        if (!recorded.isEmpty() && inputs.isEmpty() && generated.isEmpty()) {
            throw new IllegalArgumentException("Missing compiler inputs for " + module);
        }
        if (!recorded.equals(classes)) {
            var missing = new HashSet<>(recorded);
            missing.removeAll(classes);
            var extra = new HashSet<>(classes);
            extra.removeAll(recorded);
            throw new IllegalArgumentException(
                    "Compiler output mismatch, missing " + missing + ", unrecorded " + extra);
        }
        var excluded = new HashSet<>(sources);
        excluded.removeAll(inputs);
        if (!excluded.isEmpty())
            omitted(model, excluded);
        if (!generated.isEmpty())
            additional(module, model, generated);
        for (String item : inputs) {
            if (ambiguous.contains(item) || (!Path.of(item).endsWith("package-info.java")
                    && !recorded.contains(item.substring(0, item.length() - 5) + ".class"))) {
                generated.add(source.resolve(item).toString());
            }
        }
        if (!generated.isEmpty())
            unmatched(module, generated);
    }

    /**
     * Check source files omitted by the compiler against explicit Maven compiler filters. An unrelated plugin's
     * excludes must never excuse a missing input.
     *
     * @param model module source POM
     * @param names omitted paths relative to the Java source root
     * @throws Exception if the POM is unreadable or an input is unexpectedly absent
     */
    private static void omitted(Model model, Collection<String> names) throws Exception {
        var build = model.getBuild();
        var plugin = build == null ? null
                : build.getPluginsAsMap().get("org.apache.maven.plugins:maven-compiler-plugin");
        var execution = plugin == null ? null : plugin.getExecutionsAsMap().get("default-compile");
        var config = plugin == null ? null : (Xpp3Dom) plugin.getConfiguration();
        if (execution != null && execution.getConfiguration() != null)
            config = Xpp3Dom.mergeXpp3Dom((Xpp3Dom) execution.getConfiguration(), config);
        var excludes = config == null ? null : config.getChild("excludes");
        var includes = config == null ? null : config.getChild("includes");
        for (String name : names) {
            if (excludes != null && matches(excludes, name))
                continue;
            if (includes != null && includes.getChildCount() > 0 && !matches(includes, name))
                continue;
            throw new IllegalArgumentException("Missing compiler input " + name + " in " + model.getArtifactId());
        }
    }

    /**
     * Match literal compiler selectors using Maven's own path matcher.
     *
     * @param filters include or exclude configuration
     * @param name    relative Java source path
     * @return whether a declared selector matches
     */
    private static boolean matches(Xpp3Dom filters, String name) {
        for (var filter : filters.getChildren()) {
            String pattern = filter.getValue();
            if (pattern == null || pattern.isBlank() || pattern.contains("${"))
                throw new IllegalArgumentException("Unresolved compiler selector in " + filters);
            if (SelectorUtils.matchPath(pattern.trim(), name))
                return true;
        }
        return false;
    }

    /**
     * Restrict additional compiler inputs to generated sources or declared production roots. Resolve real paths before
     * comparing them so a linked directory cannot change ownership.
     *
     * @param module module directory
     * @param model  module source POM
     * @param names  absolute paths from the compiler inventory
     * @throws Exception if a source is missing or outside the production roots
     */
    private static void additional(Path module, Model model, Collection<String> names) throws Exception {
        var roots = new ArrayList<Path>();
        roots.add(module.resolve("target/generated-sources"));
        var build = model.getBuild();
        if (build != null) {
            if (build.getSourceDirectory() != null)
                roots.add(Path.of(build.getSourceDirectory()));
            var helper = build.getPluginsAsMap().get("org.codehaus.mojo:build-helper-maven-plugin");
            if (helper != null)
                for (var execution : helper.getExecutions()) {
                    if (!execution.getGoals().contains("add-source") || "none".equals(execution.getPhase()))
                        continue;
                    var config = (Xpp3Dom) execution.getConfiguration();
                    var sources = config == null ? null : config.getChild("sources");
                    if (sources != null)
                        for (var source : sources.getChildren("source"))
                            roots.add(Path.of(source.getValue()));
                }
        }
        roots.replaceAll(
                root -> module.resolve(
                        root.toString().replace("${project.build.directory}", module.resolve("target").toString())
                                .replace("${project.basedir}", module.toString())
                                .replace("${basedir}", module.toString()))
                        .normalize());
        for (var name : names) {
            Path file = Path.of(name).toRealPath();
            if (roots.stream().noneMatch(file::startsWith))
                throw new IllegalArgumentException("Undeclared compiler input " + name);
        }
    }

    /**
     * Resolve all top-level declarations in ambiguous and generated compilation units. Parse only these exceptional
     * files, without running processors or generating bytecode.
     *
     * @param module module directory
     * @param names  absolute paths to parse
     * @throws Exception if a declared top-level type has no compiler output
     */
    private static void unmatched(Path module, Collection<String> names) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var sources = names.stream().map(module::resolve).toList();
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var task = (JavacTask) compiler.getTask(
                    null,
                    manager,
                    diagnostics,
                    List.of("-proc:none"),
                    null,
                    manager.getJavaFileObjectsFromPaths(sources));
            for (var unit : task.parse()) {
                Path dir = module.resolve("target/classes");
                if (unit.getPackageName() != null)
                    dir = dir.resolve(unit.getPackageName().toString().replace('.', '/'));
                for (var declaration : unit.getTypeDecls())
                    if (declaration instanceof ClassTree type
                            && !Files.isRegularFile(dir.resolve(type.getSimpleName() + ".class")))
                        throw new IllegalArgumentException(
                                "Missing compiled type " + type.getSimpleName() + " in " + module);
            }
            for (var diagnostic : diagnostics.getDiagnostics())
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    throw new IllegalArgumentException(diagnostic.toString());
        }
    }

}
