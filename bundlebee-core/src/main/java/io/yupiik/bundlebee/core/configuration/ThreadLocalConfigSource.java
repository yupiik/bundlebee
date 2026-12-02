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

import io.yupiik.fusion.framework.api.container.configuration.ConfigurationRegistration;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.event.OnEvent;
import io.yupiik.fusion.framework.build.api.order.Order;
import java.util.Map;
import java.util.function.Supplier;

@ApplicationScoped
public class ThreadLocalConfigSource {

    private final ThreadLocal<Map<String, String>> threadLocal = new ThreadLocal<>();

    public void register(@OnEvent @Order(Integer.MAX_VALUE) final ConfigurationRegistration registration) {
        // Manifest/dependency defaults follow explicit sources, built-ins and other fallback registrations.
        registration.addSource().accept(this::get);
    }

    public Map<String, String> getProperties() {
        final var current = threadLocal.get();
        if (current == null) {
            threadLocal.remove();
            return Map.of();
        }
        return current;
    }

    public String get(final String s) {
        return getProperties().get(s);
    }

    public String getName() {
        return "thread-local";
    }

    public <T> T withContext(final Map<String, String> placeholders, final Supplier<T> task) {
        final var old = threadLocal.get();
        threadLocal.set(placeholders);
        try {
            return task.get();
        } finally {
            if (old == null) {
                threadLocal.remove();
            } else {
                threadLocal.set(old);
            }
        }
    }
}
