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

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import org.miaixz.maven.groom.verify.ArtifactVerifier;

/**
 * Checks installed and staged artifacts in one offline batch, including projects outside the reactor. Invoke explicitly
 * after installation with the build inventory and its expected revision.
 *
 * @author Kimi Liu
 */
@Mojo(name = "verify", requiresProject = false, threadSafe = true)
public final class VerifyMojo extends AbstractMojo {

    /**
     * Creates the batch verification goal for Maven.
     */
    public VerifyMojo() {
        // No initialization required.
    }

    /**
     * XML inventory from the archive scanner covering the requested modules and their prerequisites.
     */
    @Parameter(property = "groom.verify.plan", required = true)
    private File plan;

    /**
     * Independently selected build revision.
     */
    @Parameter(property = "revision", required = true)
    private String revision;

    /**
     * Validates every submitted module before reporting success.
     *
     * @throws MojoExecutionException if any project is invalid or the inventory is incomplete
     */
    @Override
    public void execute() throws MojoExecutionException {
        try {
            getLog().info("Groom verified " + ArtifactVerifier.verify(plan.toPath(), revision) + " modules");
        } catch (Exception error) {
            throw new MojoExecutionException("Artifact verification failed: " + error.getMessage(), error);
        }
    }

}
