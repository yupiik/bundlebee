/*
 * Copyright (c) 2021 - present - Yupiik SAS - https://www.yupiik.com
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.bundlebee.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;

// regression test for HelmChart2Bundlebee.normalize(): it must only rewrite genuine Helm
// metadata.labels blocks and pass CRD OpenAPI schema 'labels' branches through untouched.
class HelmChart2BundlebeeTest {

    @Test
    void crdSchemaLabelsAreLeftUntouched() throws Exception {
        final var crd = List.of(
                "apiVersion: apiextensions.k8s.io/v1",
                "kind: CustomResourceDefinition",
                "  spec:",
                "        properties:",
                "          labels:",
                "            additionalProperties:",
                "              type: string",
                "            type: object",
                "          other:",
                "            type: string");
        final var expected = String.join("\n", crd);
        assertEquals(expected, normalize(crd));
    }

    @Test
    void helmMetadataLabelsAreRewritten() throws Exception {
        final var helm = List.of(
                "metadata:",
                "  name: my-chart",
                "  labels:",
                "    helm.sh/chart: my-chart-1.0",
                "    app.kubernetes.io/version: \"1.0\"",
                "    app.kubernetes.io/instance: my-chart",
                "    app.kubernetes.io/managed-by: Helm",
                "    heritage: Helm",
                "spec:",
                "  data: {}");
        final var normalized = normalize(helm);
        assertTrue(normalized.contains("labels:"));
        assertTrue(normalized.contains("app.kubernetes.io/managed-by: \"bundlebee\""));
        assertTrue(normalized.contains("deploy.by: \"{{user.name:-unknown}}\""));
        assertTrue(normalized.contains("project.version: \"{{project.version}}\""));
        // useful app.kubernetes.io labels are kept
        assertTrue(normalized.contains("app.kubernetes.io/version: \"1.0\""));
        assertTrue(normalized.contains("app.kubernetes.io/instance: my-chart"));
        // Helm-owned labels are dropped
        assertFalse(normalized.contains("helm.sh/chart"));
        assertFalse(normalized.contains("app.kubernetes.io/managed-by: Helm"));
        assertFalse(normalized.contains("heritage:"));
    }

    private static String normalize(final List<String> lines) throws Exception {
        final Method method = HelmChart2Bundlebee.class.getDeclaredMethod("normalize", List.class);
        method.setAccessible(true);
        try {
            return (String) method.invoke(null, lines);
        } catch (final InvocationTargetException e) {
            final var cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }
}
