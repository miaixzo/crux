package org.miaixz.maven.groom;

import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Provides the {@code normalize} goal as an alias for {@link GroomMojo}. Both goals generate the publication model
 * using the same element and dependency policies.
 *
 * @author Kimi Liu
 */
@Mojo(name = "normalize", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, requiresDependencyCollection = ResolutionScope.RUNTIME, threadSafe = true)
public class NormalizeMojo extends GroomMojo {

    /**
     * Creates a new normalize goal.
     */
    public NormalizeMojo() {
        super();
    }

}
