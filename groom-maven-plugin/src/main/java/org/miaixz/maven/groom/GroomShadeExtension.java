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

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Installs Groom's SPI merger in the existing Shade executions of each Maven project.
 *
 * @author Kimi Liu
 */
@Named
@Singleton
public class GroomShadeExtension extends AbstractMavenLifecycleParticipant {

    /**
     * Maven coordinates used to locate the Shade plugin in the effective project model.
     */
    private static final String SHADE_PLUGIN = "org.apache.maven.plugins:maven-shade-plugin";

    /**
     * Transformer name resolved by Shade's plugin class loader.
     */
    private static final String GROOM_TRANSFORMER = "org.miaixz.maven.groom.shade.GroomServicesTransformer";

    /**
     * Shade's built-in transformer that can already handle all service descriptors.
     */
    private static final String SHADE_TRANSFORMER = "org.apache.maven.plugins.shade.resource.ServicesResourceTransformer";

    /**
     * Adds automatic SPI merging to lifecycle-bound Shade executions before Maven plans the build.
     *
     * @param session the Maven session containing the effective projects
     * @throws MavenExecutionException if the loaded Groom version cannot be resolved
     */
    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        for (MavenProject project : session.getProjects()) {
            Plugin shade = project.getPlugin(SHADE_PLUGIN);
            if (shade == null) {
                continue;
            }
            boolean needsGroom = false;
            for (PluginExecution execution : shade.getExecutions()) {
                if (execution.getGoals().contains("shade") && configureServices(execution)) {
                    needsGroom = true;
                }
            }
            if (needsGroom) {
                addPluginDependency(shade, project);
            }
        }
    }

    /**
     * Appends Groom's transformer after any project-defined transformers. Shade gives the first matching transformer
     * control of a resource.
     *
     * @param execution the existing Shade execution
     * @return whether the execution needs Groom's transformer in the plugin realm
     */
    private static boolean configureServices(PluginExecution execution) {
        Xpp3Dom configuration = (Xpp3Dom) execution.getConfiguration();
        if (configuration == null) {
            configuration = new Xpp3Dom("configuration");
            execution.setConfiguration(configuration);
        }
        Xpp3Dom transformers = configuration.getChild("transformers");
        if (transformers == null) {
            transformers = new Xpp3Dom("transformers");
            configuration.addChild(transformers);
        }
        for (Xpp3Dom transformer : transformers.getChildren("transformer")) {
            String implementation = transformer.getAttribute("implementation");
            if (SHADE_TRANSFORMER.equals(implementation)) {
                return false;
            }
            if (GROOM_TRANSFORMER.equals(implementation)) {
                return true;
            }
        }
        Xpp3Dom transformer = new Xpp3Dom("transformer");
        transformer.setAttribute("implementation", GROOM_TRANSFORMER);
        transformers.addChild(transformer);
        return true;
    }

    /**
     * Makes the transformer available in the Shade plugin realm using the same Groom version as the core extension.
     *
     * @param shade the existing Shade plugin
     * @param project the project that owns the Shade execution
     * @throws MavenExecutionException if Groom is unavailable or a conflicting version is configured
     */
    private static void addPluginDependency(Plugin shade, MavenProject project) throws MavenExecutionException {
        String version;
        try {
            version = GroomVersion.resolveGroomVersion();
        } catch (MojoExecutionException e) {
            throw new MavenExecutionException(e.getMessage(), e);
        }
        for (Dependency dependency : shade.getDependencies()) {
            if ("org.miaixz.maven".equals(dependency.getGroupId())
                    && "groom-maven-plugin".equals(dependency.getArtifactId())) {
                if (!version.equals(dependency.getVersion())) {
                    throw new MavenExecutionException("Shade in " + project.getId() + " already uses Groom "
                            + dependency.getVersion() + ", but the loaded extension is " + version, project.getFile());
                }
                return;
            }
        }
        Dependency dependency = new Dependency();
        dependency.setGroupId("org.miaixz.maven");
        dependency.setArtifactId("groom-maven-plugin");
        dependency.setVersion(version);
        shade.addDependency(dependency);
    }

}
