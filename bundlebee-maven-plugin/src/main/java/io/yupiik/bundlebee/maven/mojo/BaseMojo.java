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
package io.yupiik.bundlebee.maven.mojo;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Map.entry;
import static java.util.Objects.requireNonNull;

import io.yupiik.bundlebee.maven.interpolation.MavenConfigSource;
import io.yupiik.fusion.framework.api.configuration.ConfigurationSource;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugins.annotations.Parameter;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.slf4j.bridge.SLF4JBridgeHandler;

/**
 * Enables to have some global extension points - to change the classloader for ex.
 */
public abstract class BaseMojo extends AbstractMojo {
    /**
     * If `true`, bundlebee lookup in maven context will be one level only which means `foo`
     * will be looked up as such in maven and not ``${foo}` which will work.
     */
    @Parameter(property = "bundlebee.skipMavenForcedFilteringForPlaceholders", defaultValue = "false")
    private boolean skipMavenForcedFilteringForPlaceholders;
    /**
     * Skip execution.
     */
    @Parameter(property = "bundlebee.skip", defaultValue = "false")
    private boolean skip;
    /**
     * If true, leave JUL configuration unchanged. Otherwise temporarily bridge
     * BundleBee and its JUL-using dependencies to Maven's SLF4J backend when needed.
     */
    @Parameter(property = "bundlebee.useDefaultLogging", defaultValue = "false")
    private boolean useDefaultLogging;
    /**
     * Skipped packaging types.
     */
    @Parameter(property = "bundlebee.skipPackaging", defaultValue = "pom")
    private List<String> skipPackaging;
    /**
     * Current module packaging.
     */
    @Parameter(defaultValue = "${project.packaging}")
    private String packaging;

    @Parameter(defaultValue = "${session}", readonly = true)
    private MavenSession session;

    @Parameter(defaultValue = "${mojoExecution}", readonly = true)
    private MojoExecution mojoExecution;

    /**
     * Executes with an invocation-local Maven configuration source.
     *
     * @param configuration lazy Maven expression lookup for this invocation
     */
    protected abstract void doExecute(final ConfigurationSource configuration);

    @Override
    public void execute() {
        if (skip || (skipPackaging != null && skipPackaging.contains(packaging))) {
            getLog().info(getClass().getName() + " execution skipped");
            return;
        }
        final ConfigurationSource source = session == null
                ? key -> null
                : new MavenConfigSource(
                        new PluginParameterExpressionEvaluator(session, mojoExecution),
                        !skipMavenForcedFilteringForPlaceholders);
        if (useDefaultLogging) {
            doExecute(source);
            return;
        }
        try (final var forwarding = JulLogging.register()) {
            doExecute(source);
        }
    }

    protected Stream<String> toArgs(final Map<String, String> placeholders) {
        return placeholders == null
                ? Stream.empty()
                : placeholders.entrySet().stream()
                        .flatMap(this::loadPlaceholders)
                        .flatMap(it -> Stream.of("--" + it.getKey(), it.getValue()));
    }

    private Stream<Map.Entry<String, String>> loadPlaceholders(final Map.Entry<String, String> entry) {
        return !entry.getKey().startsWith("bundlebee-placeholder-import")
                ? Stream.of(entry)
                : loadProperties(entry.getValue());
    }

    private Stream<Map.Entry<String, String>> loadProperties(final String value) {
        final var props = new Properties();
        try (var reader = resolveReader(value)) {
            props.load(reader);
        } catch (final IOException e) {
            throw new IllegalArgumentException(e);
        }
        final var base = props.stringPropertyNames().stream().map(k -> entry(k, props.getProperty(k)));
        if (session == null) {
            return base;
        }
        final var interpolator = new PluginParameterExpressionEvaluator(session, mojoExecution);
        return base.map(e -> entry(e.getKey(), interpolate(interpolator, e.getValue())));
    }

    private String interpolate(final PluginParameterExpressionEvaluator interpolator, final String value) {
        try {
            final var evaluate = interpolator.evaluate(value);
            return evaluate == null ? value : String.valueOf(evaluate);
        } catch (final ExpressionEvaluationException | RuntimeException e) {
            getLog().debug(e);
            return value;
        }
    }

    private Reader resolveReader(final String value) throws IOException {
        final var path = Path.of(value);
        if (Files.exists(path)) {
            return Files.newBufferedReader(path, UTF_8);
        }
        final var from = requireNonNull(
                Thread.currentThread().getContextClassLoader().getResourceAsStream(value),
                () -> "Can't find '" + value + "'");
        return new InputStreamReader(from, UTF_8);
    }

    private static final class JulLogging {
        // BundleBee and its JUL-using runtime dependencies. Never take over the root logger.
        private static final List<String> NAMESPACES =
                List.of("io.yupiik.bundlebee", "io.yupiik.fusion", "org.yaml.snakeyaml");

        private JulLogging() {
            // no-op
        }

        private static Registration register() {
            final var releases = new ArrayList<Runnable>();
            try {
                for (final var namespace : NAMESPACES) {
                    releases.add(acquire(Logger.getLogger(namespace)));
                }
            } catch (final RuntimeException | Error failure) {
                releases.forEach(Runnable::run);
                throw failure;
            }
            return () -> releases.forEach(Runnable::run);
        }

        @SuppressWarnings("unchecked")
        private static Runnable acquire(final Logger logger) {
            synchronized (logger) {
                for (final var handler : logger.getHandlers()) {
                    // Only JDK types cross isolated plugin realms.
                    if (handler.getClass().getName().equals(BridgeV1.class.getName())) {
                        if (!(handler instanceof Supplier<?>)) {
                            throw new IllegalStateException("Incompatible BundleBee JUL BridgeV1 protocol");
                        }
                        return ((Supplier<Runnable>) handler).get();
                    }
                }
                if (alreadyBridged(logger)) {
                    return () -> {};
                }
                final var bridge = new BridgeV1(logger);
                final var release = bridge.get();
                for (final var handler : bridge.previous) {
                    logger.removeHandler(handler);
                }
                logger.setUseParentHandlers(false);
                logger.addHandler(bridge);
                return release;
            }
        }

        private static boolean alreadyBridged(final Logger logger) {
            for (var current = logger; current != null; current = current.getParent()) {
                for (final var handler : current.getHandlers()) {
                    for (Class<?> type = handler.getClass(); type != null; type = type.getSuperclass()) {
                        if (type.getName().equals(SLF4JBridgeHandler.class.getName())) {
                            return true;
                        }
                    }
                }
                if (!current.getUseParentHandlers()) {
                    break;
                }
            }
            return false;
        }

        private interface Registration extends AutoCloseable {
            @Override
            void close();
        }

        private static final class BridgeV1 extends SLF4JBridgeHandler implements Supplier<Runnable> {
            private final Logger logger;
            private final Handler[] previous;
            private final boolean parents;
            private int references;

            private BridgeV1(final Logger logger) {
                this.logger = logger;
                previous = logger.getHandlers();
                parents = logger.getUseParentHandlers();
            }

            @Override
            public Runnable get() {
                synchronized (logger) {
                    references++;
                }
                final var closed = new AtomicBoolean();
                return () -> {
                    if (!closed.compareAndSet(false, true)) {
                        return;
                    }
                    synchronized (logger) {
                        if (--references == 0) {
                            logger.removeHandler(this);
                            for (final var handler : previous) {
                                logger.addHandler(handler);
                            }
                            logger.setUseParentHandlers(parents);
                        }
                    }
                };
            }
        }
    }
}
