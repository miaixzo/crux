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

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.maven.model.Model;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelProblem;
import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.interpolation.DefaultModelVersionProcessor;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.validation.DefaultModelValidator;

/**
 * Parses and validates installed and staged POMs without executing project plugins. The same coordinate checks bind the
 * source model and embedded descriptors to the requested revision.
 *
 * @author Kimi Liu
 */
final class PomVerifier {

    /**
     * Prevents instantiation of this stateless verification utility.
     */
    private PomVerifier() {
        // No initialization required.
    }

    /**
     * Applies the Maven validator and resolves the expected implementation title.
     *
     * @param path     installed model or preserved publication model
     * @param identity module coordinates including packaging
     * @param version  expected build version
     * @param checkout whether this installed file is the unchanged build input
     * @return implementation title
     * @throws Exception if the model or its identity is invalid
     */
    static String verify(Path path, String identity, String version, boolean checkout) throws Exception {
        var validator = new DefaultModelValidator(new DefaultModelVersionProcessor());
        var request = new DefaultModelBuildingRequest().setProcessPlugins(false)
                .setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MAVEN_3_1);
        ModelProblemCollector problems = problem -> {
            if (problem.getSeverity() != ModelProblem.Severity.WARNING)
                throw new IllegalArgumentException(problem.getMessage());
        };
        try (var stream = Files.newInputStream(path)) {
            Model model = read(stream, identity, version, checkout);
            validator.validateRawModel(model, request, problems);
            if (model.getParent() == null)
                validator.validateEffectiveModel(model, request, problems);
            if (!"4.0.0".equals(model.getModelVersion()))
                throw new IllegalArgumentException("Unexpected model version");
            String name = model.getName();
            return name == null ? model.getArtifactId()
                    : name.replace("${project.artifactId}", model.getArtifactId())
                            .replace("${project.version}", version);
        } catch (Exception error) {
            throw new IllegalStateException("Invalid POM at " + path + ": " + error, error);
        }
    }

    /**
     * Checks effective coordinates including the Maven CI-friendly revision placeholder.
     *
     * @param input         model bytes from a file or embedded descriptor
     * @param identity      expected coordinates
     * @param version       expected revision
     * @param buildRevision whether the build supplied the revision for the checkout model
     * @return parsed Maven model
     * @throws Exception if coordinates are inconsistent
     */
    static Model read(InputStream input, String identity, String version, boolean buildRevision) throws Exception {
        Model model = new MavenXpp3Reader().read(input, true);
        String group = model.getGroupId();
        String revision = model.getVersion();
        var parent = model.getParent();
        if (parent != null) {
            if (group == null)
                group = parent.getGroupId();
            if (revision == null)
                revision = parent.getVersion();
        }
        String actual = group + ":" + model.getArtifactId() + ":" + model.getPackaging();
        if ("${revision}".equals(revision)) {
            revision = buildRevision ? version : model.getProperties().getProperty("revision");
        }
        if (!identity.equals(actual) || !version.equals(revision)) {
            throw new IllegalArgumentException("Unexpected coordinates " + actual + " version " + revision);
        }
        return model;
    }

}
