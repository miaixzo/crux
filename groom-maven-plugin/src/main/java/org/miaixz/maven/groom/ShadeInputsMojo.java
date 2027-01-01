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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import org.miaixz.maven.groom.shade.ShadeArtifacts;

/**
 * Exports the selected runtime JAR coordinates from a fresh Maven resolution for archive verification. The first line
 * records the expected number of entries, prefixed with verified: when archive checks were requested. Each following
 * line contains the group, artifact, version and optional classifier separated by colons.
 *
 * @author Kimi Liu
 */
@Mojo(name = "shade-inputs", requiresDependencyResolution = ResolutionScope.RUNTIME, threadSafe = true)
public final class ShadeInputsMojo extends AbstractMojo {

    /**
     * Creates the runtime input inventory goal for Maven.
     */
    public ShadeInputsMojo() {
        // No initialization required.
    }

    /**
     * Project whose effective Shade configuration determines runtime inputs.
     */
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    /**
     * Private inventory file supplied by the release verifier.
     */
    @Parameter(property = "groom.shade.output", required = true)
    private File output;

    /**
     * Requests a verified inventory after packaging. Plain resolution keeps its original wire format.
     */
    @Parameter(property = "groom.shade.verify", defaultValue = "false")
    private boolean verify;

    /**
     * Exports resolved coordinates without running the packaging lifecycle.
     *
     * @throws MojoExecutionException if the input set is missing or cannot be written
     */
    @Override
    public void execute() throws MojoExecutionException {
        try {
            var selected = ShadeArtifacts.select(project);
            if (selected == null)
                throw new IOException("No active Shade execution for " + project.getId());
            var inventory = new StringBuilder(verify ? "verified:" : "").append(selected.size()).append('\n');
            for (var artifact : selected) {
                inventory.append(artifact.getGroupId()).append(':').append(artifact.getArtifactId()).append(':')
                        .append(artifact.getVersion()).append(':')
                        .append(artifact.hasClassifier() ? artifact.getClassifier() : "").append('\n');
            }
            if (verify)
                ShadeArtifacts.verifyDescriptors(project, selected);
            Files.writeString(output.toPath(), inventory);
        } catch (Exception error) {
            throw new MojoExecutionException("Cannot export Shade inputs: " + error.getMessage(), error);
        }
    }

}
