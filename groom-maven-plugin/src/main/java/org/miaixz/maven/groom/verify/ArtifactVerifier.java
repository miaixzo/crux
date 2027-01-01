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

/**
 * Verifies installed and staged artifacts for a counted batch of Maven projects. The Maven goal and standalone runner
 * use the same project, compiler and archive checks. A successful result requires the complete input stream to pass
 * validation.
 *
 * @author Kimi Liu
 */
public final class ArtifactVerifier {

    /**
     * Prevents instantiation of the stateless verifier.
     */
    private ArtifactVerifier() {
        // No initialization required.
    }

    /**
     * Verifies the plan against an independently supplied version.
     *
     * @param file     counted XML verification plan
     * @param revision expected version
     * @return number of verified projects
     * @throws Exception if any inventory, model or archive fails validation
     */
    public static int verify(Path file, String revision) throws Exception {
        try (var input = Files.newInputStream(file)) {
            return verify(input, revision);
        }
    }

    /**
     * Processes modules as the scanner finishes each archive, without retaining a full batch.
     *
     * @param input    XML file or standard input
     * @param revision expected project version
     * @return checked module count after the entire document has been validated
     * @throws Exception if the plan or an artifact is invalid
     */
    private static int verify(InputStream input, String revision) throws Exception {
        return VerificationPlan.read(input, revision, project -> {
            try {
                Model model;
                try (var pom = Files.newInputStream(project.root().resolve("pom.xml"))) {
                    model = PomVerifier.read(pom, project.identity(), revision, true);
                }
                boolean checkout = Files.mismatch(project.root().resolve("pom.xml"), project.installed()) == -1;
                String title = PomVerifier.verify(project.installed(), project.identity(), revision, checkout);
                if (project.publication() != null)
                    PomVerifier.verify(project.publication(), project.identity(), revision, false);
                if (project.binary() != null) {
                    CompilerVerifier.verify(project, model);
                    ArchiveVerifier.verify(project, title, revision);
                }
            } catch (Exception error) {
                throw new IllegalStateException(project.identity() + ": " + error.getMessage(), error);
            }
        });
    }

    /**
     * Runs a batch with Maven model libraries on the class path and emits a completion receipt.
     *
     * @param args plan path (or a dash for standard input) and build revision, or {@code --plugin} followed by the
     *             module directory, group, artifact and version
     * @throws Exception if the invocation or any submitted project is invalid
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 5 && "--plugin".equals(args[0])) {
            ArchiveVerifier.plugin(Path.of(args[1]), args[2], args[3], args[4]);
            return;
        }
        if (args.length != 2)
            throw new IllegalArgumentException("Expected plan path and revision");
        int count = "-".equals(args[0]) ? verify(System.in, args[1]) : verify(Path.of(args[0]), args[1]);
        System.out.println("Groom verified " + count + " modules");
    }

}
