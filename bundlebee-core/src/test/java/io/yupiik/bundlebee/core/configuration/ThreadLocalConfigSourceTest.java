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
package io.yupiik.bundlebee.core.configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class ThreadLocalConfigSourceTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void defaultsFollowBeanSourcesBuiltInsAndLegacyAliases() {
        final var key = "bundlebee.test.manifest.sourceOrdering";
        final var legacy = "bundlebee.maven.http.connectTimeout";
        final var previous = System.setProperty(key, "system");
        final var previousLegacy = System.setProperty(legacy, "1234");
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class,
                                ConfigurationSource.class,
                                () -> Map.of("bundlebee.test.manifest.bean", "bean")::get))
                        .start();
                final var configuration = container.lookup(Configuration.class);
                final var context = container.lookup(ThreadLocalConfigSource.class)) {
            final var config = configuration.instance();
            context.instance()
                    .withContext(
                            Map.of(
                                    key,
                                    "manifest",
                                    "bundlebee.test.manifest.bean",
                                    "manifest",
                                    "bundlebee.maven.http.timeout",
                                    "manifest",
                                    "bundlebee.test.manifest.fallback",
                                    "manifest"),
                            () -> {
                                assertEquals("system", config.get(key).orElseThrow());
                                assertEquals(
                                        "bean",
                                        config.get("bundlebee.test.manifest.bean")
                                                .orElseThrow());
                                assertEquals(
                                        "1234",
                                        config.get("bundlebee.maven.http.timeout")
                                                .orElseThrow());
                                assertEquals(
                                        "manifest",
                                        config.get("bundlebee.test.manifest.fallback")
                                                .orElseThrow());
                                return null;
                            });
            assertTrue(config.get("bundlebee.test.manifest.fallback").isEmpty());
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
            if (previousLegacy == null) {
                System.clearProperty(legacy);
            } else {
                System.setProperty(legacy, previousLegacy);
            }
        }
    }

    @Test
    void environmentOverridesManifestDefaults() {
        final var path = System.getenv("PATH");
        assumeTrue(path != null && System.getProperty("PATH") == null);
        try (final var container = ConfiguringContainer.of().start();
                final var configuration = container.lookup(Configuration.class);
                final var context = container.lookup(ThreadLocalConfigSource.class)) {
            context.instance().withContext(Map.of("PATH", "manifest"), () -> {
                assertEquals(path, configuration.instance().get("PATH").orElseThrow());
                return null;
            });
        }
    }

    @Test
    void nestedContextsAreRestoredAfterFailure() {
        try (final var container = ConfiguringContainer.of().start();
                final var configuration = container.lookup(Configuration.class);
                final var context = container.lookup(ThreadLocalConfigSource.class)) {
            final var key = "bundlebee.test.manifest.nested";
            context.instance().withContext(Map.of(key, "parent"), () -> {
                assertThrows(
                        IllegalStateException.class,
                        () -> context.instance().withContext(Map.of(key, "child"), () -> {
                            assertEquals(
                                    "child", configuration.instance().get(key).orElseThrow());
                            throw new IllegalStateException("test");
                        }));
                assertEquals("parent", configuration.instance().get(key).orElseThrow());
                return null;
            });
            assertTrue(configuration.instance().get(key).isEmpty());
        }
    }
}
