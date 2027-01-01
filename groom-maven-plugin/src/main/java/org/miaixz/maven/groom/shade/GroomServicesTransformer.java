package org.miaixz.maven.groom.shade;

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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.apache.maven.plugins.shade.relocation.Relocator;
import org.apache.maven.plugins.shade.resource.ReproducibleResourceTransformer;

/**
 * Merges the Java SPI descriptors passed to Groom by the Shade plugin.
 *
 * @author Kimi Liu
 */
public class GroomServicesTransformer implements ReproducibleResourceTransformer {

    /**
     * Directory containing Java service loader descriptors.
     */
    private static final String SERVICES = "META-INF/services/";

    /**
     * Providers in the order in which Shade supplied their descriptors.
     */
    private final Map<String, Set<String>> services = new LinkedHashMap<>();

    /**
     * Latest timestamp of the inputs for the current archive.
     */
    private long lastModified;

    /**
     * Constructs a transformer for Shade.
     */
    public GroomServicesTransformer() {
        // No initialization required.
    }

    /**
     * Determines whether the entry is a service descriptor.
     *
     * @param resource the input entry name
     * @return whether the entry is a direct child of the services directory
     */
    @Override
    public boolean canTransformResource(String resource) {
        return resource.startsWith(SERVICES) && resource.length() > SERVICES.length()
                && resource.indexOf('/', SERVICES.length()) < 0;
    }

    /**
     * Reads a descriptor when the caller does not pass an input timestamp.
     *
     * @param resource   the input entry name
     * @param input      the descriptor stream owned by Shade
     * @param relocators the configured class relocators
     * @throws IOException if the descriptor cannot be read
     */
    @Override
    public void processResource(String resource, InputStream input, List<Relocator> relocators) throws IOException {
        processResource(resource, input, relocators, 0);
    }

    /**
     * Reads services as UTF-8 and collects each relocated provider name once per service.
     *
     * @param resource   the input entry name
     * @param input      the descriptor stream owned by Shade
     * @param relocators the configured class relocators
     * @param time       the timestamp supplied by Shade
     * @throws IOException if the descriptor cannot be read
     */
    @Override
    public void processResource(String resource, InputStream input, List<Relocator> relocators, long time)
            throws IOException {
        String service = relocate(resource.substring(SERVICES.length()), relocators);
        Set<String> providers = services.computeIfAbsent(service, key -> new LinkedHashSet<>());
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            int comment = line.indexOf('#');
            String name = (comment < 0 ? line : line.substring(0, comment)).trim();
            if (!name.isEmpty()) {
                providers.add(relocate(name, relocators));
            }
        }
        lastModified = Math.max(time, lastModified);
    }

    /**
     * Applies the first matching Shade relocation to a binary class name.
     *
     * @param name       the service or provider name
     * @param relocators the configured relocators in Shade order
     * @return the name used in the shaded artifact
     */
    private static String relocate(String name, List<Relocator> relocators) {
        for (Relocator relocator : relocators) {
            if (relocator.canRelocateClass(name)) {
                return relocator.relocateClass(name);
            }
        }
        return name;
    }

    /**
     * Reports whether any descriptors need to be written for the current archive.
     *
     * @return whether Shade supplied one or more service descriptors
     */
    @Override
    public boolean hasTransformedResource() {
        return !services.isEmpty();
    }

    /**
     * Writes the merged descriptors and clears the state before Shade processes another archive.
     *
     * @param output the archive stream owned by Shade
     * @throws IOException if an entry cannot be written
     */
    @Override
    public void modifyOutputStream(JarOutputStream output) throws IOException {
        for (Map.Entry<String, Set<String>> service : services.entrySet()) {
            JarEntry entry = new JarEntry(SERVICES + service.getKey());
            entry.setTime(lastModified);
            output.putNextEntry(entry);
            for (String provider : service.getValue()) {
                output.write((provider + "\n").getBytes(StandardCharsets.UTF_8));
            }
            output.closeEntry();
        }
        services.clear();
        lastModified = 0;
    }

}
