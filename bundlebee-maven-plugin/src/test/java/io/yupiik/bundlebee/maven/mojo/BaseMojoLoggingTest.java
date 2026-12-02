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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.bundlebee.core.BundleBee;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.ListResourceBundle;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.maven.plugin.AbstractMojo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.slf4j.bridge.SLF4JBridgeHandler;

@ResourceLock("bundlebee-jul")
@ResourceLock(Resources.SYSTEM_ERR)
class BaseMojoLoggingTest {
    @Test
    void bridgesDependencyNamespacesAndWorkerThreadsWithOriginalLoggerNames() throws Exception {
        try (final var logs = new LoggingState();
                final var unrelated = new JulState("org.example.unrelated")) {
            final var worker = Executors.newSingleThreadExecutor();
            try {
                new LoggingMojo(() -> {
                            for (final var state : logs.namespaces) {
                                final var logger = state.logger;
                                logger.info("caller-" + state.logger.getName());
                                get(worker.submit(() -> logger.warning("worker-" + state.logger.getName())));
                            }
                            unrelated.logger.info("unrelated");
                        })
                        .execute();
                for (final var state : logs.namespaces) {
                    logs.assertOnce("INFO " + state.logger.getName() + " - caller-" + state.logger.getName());
                    logs.assertOnce("WARN " + state.logger.getName() + " - worker-" + state.logger.getName());
                    assertEquals(List.of(), state.messages);
                    state.assertRestored();
                }
                assertEquals(List.of("unrelated"), unrelated.messages);
                assertFalse(logs.text().contains("unrelated"));
                logs.namespaces.get(0).logger.info("after-close");
                assertEquals(List.of("after-close"), logs.namespaces.get(0).messages);
                assertFalse(logs.text().contains("after-close"));
            } finally {
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void preservesJulFormattingLevelsExceptionsAndDescendantHandlers() {
        try (final var logs = new LoggingState();
                final var descendant = new JulState("io.yupiik.bundlebee.logging-test")) {
            descendant.logger.setUseParentHandlers(true);
            new LoggingMojo(() -> {
                        descendant.logger.log(Level.INFO, "hello {0}", "Maven");
                        final var record = new LogRecord(Level.WARNING, "warning");
                        record.setLoggerName(descendant.logger.getName());
                        record.setResourceBundle(new ListResourceBundle() {
                            @Override
                            protected Object[][] getContents() {
                                return new Object[][] {{"warning", "localized {0}"}};
                            }
                        });
                        record.setParameters(new Object[] {"warning"});
                        record.setThrown(new IllegalStateException("expected-failure"));
                        descendant.logger.log(record);
                        descendant.logger.severe("error");
                        descendant.logger.setLevel(Level.SEVERE);
                        descendant.logger.info("filtered-by-jul");
                    })
                    .execute();
            logs.assertOnce("INFO io.yupiik.bundlebee.logging-test - hello Maven");
            logs.assertOnce("WARN io.yupiik.bundlebee.logging-test - localized warning");
            logs.assertOnce("ERROR io.yupiik.bundlebee.logging-test - error");
            assertTrue(logs.text().contains("IllegalStateException: expected-failure"));
            assertFalse(logs.text().contains("filtered-by-jul"));
            assertEquals(List.of("hello {0}", "warning", "error"), descendant.messages);
            assertEquals(Level.SEVERE, descendant.logger.getLevel());
            assertArrayEquals(new Handler[] {descendant.observer}, descendant.logger.getHandlers());
            logs.namespaces.forEach(JulState::assertRestored);
        }
    }

    @Test
    void nestedRegistrationsAndRepeatedReleaseKeepBridgeUntilLastExit() {
        try (final var logs = new LoggingState()) {
            final var logger = logs.namespaces.get(0).logger;
            new LoggingMojo(() -> {
                        final var bridge = logger.getHandlers()[0];
                        @SuppressWarnings("unchecked")
                        final var release = ((Supplier<Runnable>) bridge).get();
                        release.run();
                        release.run();
                        new LoggingMojo(() -> {
                                    assertSame(bridge, logger.getHandlers()[0]);
                                    logger.info("nested");
                                })
                                .execute();
                        assertSame(bridge, logger.getHandlers()[0]);
                        logger.info("outer");
                    })
                    .execute();
            logs.assertOnce(" - nested");
            logs.assertOnce(" - outer");
            logs.namespaces.forEach(JulState::assertRestored);
        }
    }

    @Test
    void isolatedRealmsShareBridgeAcrossOverlappingGoalsAndFailures() throws Exception {
        for (final var firstExitsFirst : List.of(false, true)) {
            for (final var fail : List.of(false, true)) {
                try (final var logs = new LoggingState();
                        final var one = new Realm();
                        final var two = new Realm()) {
                    final var a = one.loadClass(LoggingMojo.class.getName());
                    final var b = two.loadClass(LoggingMojo.class.getName());
                    assertNotSame(a.getSuperclass(), b.getSuperclass());
                    final var enteredA = new CountDownLatch(1);
                    final var enteredB = new CountDownLatch(1);
                    final var releaseA = new CountDownLatch(1);
                    final var releaseB = new CountDownLatch(1);
                    final var mojoA = (AbstractMojo)
                            a.getConstructor(Runnable.class).newInstance(body("A", enteredA, releaseA, fail));
                    final var mojoB = (AbstractMojo)
                            b.getConstructor(Runnable.class).newInstance(body("B", enteredB, releaseB, fail));
                    final var executor = Executors.newFixedThreadPool(2);
                    try {
                        final var first = executor.submit(() -> execute(mojoA));
                        await(enteredA);
                        final var handlers = logs.namespaces.stream()
                                .map(it -> it.logger.getHandlers()[0])
                                .toList();
                        final var second = executor.submit(() -> execute(mojoB));
                        await(enteredB);
                        (firstExitsFirst ? releaseA : releaseB).countDown();
                        completed(firstExitsFirst ? first : second, fail);
                        for (var i = 0; i < logs.namespaces.size(); i++) {
                            assertArrayEquals(
                                    new Handler[] {handlers.get(i)},
                                    logs.namespaces.get(i).logger.getHandlers());
                        }
                        (firstExitsFirst ? releaseB : releaseA).countDown();
                        completed(firstExitsFirst ? second : first, fail);
                        logs.namespaces.forEach(JulState::assertRestored);
                        for (final var name : List.of("A-before", "A-after", "B-before", "B-after")) {
                            logs.assertOnce(" - " + name);
                        }
                    } finally {
                        releaseA.countDown();
                        releaseB.countDown();
                        executor.shutdownNow();
                        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
                    }
                }
            }
        }
    }

    @Test
    void existingHostBridgeIsUsedWithoutChangingHostOrNamespaces() {
        existingHostBridgeIsUsedWithoutChangingHostOrNamespaces(new SLF4JBridgeHandler());
        existingHostBridgeIsUsedWithoutChangingHostOrNamespaces(new SLF4JBridgeHandler() {});
    }

    private void existingHostBridgeIsUsedWithoutChangingHostOrNamespaces(final Handler bridge) {
        try (final var logs = new LoggingState();
                final var root = new JulState("")) {
            root.logger.removeHandler(root.observer);
            root.logger.addHandler(bridge);
            for (final var state : logs.namespaces) {
                state.logger.removeHandler(state.observer);
                state.logger.setUseParentHandlers(true);
            }
            new LoggingMojo(() -> {
                        for (final var state : logs.namespaces) {
                            assertArrayEquals(new Handler[0], state.logger.getHandlers());
                            assertTrue(state.logger.getUseParentHandlers());
                            state.logger.info("host-" + state.logger.getName());
                        }
                    })
                    .execute();
            for (final var state : logs.namespaces) {
                logs.assertOnce(" - host-" + state.logger.getName());
                assertArrayEquals(new Handler[0], state.logger.getHandlers());
                assertTrue(state.logger.getUseParentHandlers());
            }
            assertArrayEquals(new Handler[] {bridge}, root.logger.getHandlers());
        }
    }

    @Test
    void unreachableHostBridgeDoesNotPreventNamespaceForwarding() {
        try (final var logs = new LoggingState();
                final var root = new JulState("")) {
            root.logger.removeHandler(root.observer);
            final var bridge = new SLF4JBridgeHandler();
            root.logger.addHandler(bridge);
            // Namespace loggers intentionally block propagation to the host bridge.
            new LoggingMojo(() -> {
                        for (final var state : logs.namespaces) {
                            assertEquals(1, state.logger.getHandlers().length);
                            assertNotSame(state.observer, state.logger.getHandlers()[0]);
                            state.logger.info("barrier-" + state.logger.getName());
                        }
                    })
                    .execute();
            for (final var state : logs.namespaces) {
                logs.assertOnce(" - barrier-" + state.logger.getName());
                state.assertRestored();
            }
            assertArrayEquals(new Handler[] {bridge}, root.logger.getHandlers());
        }
    }

    @Test
    void defaultLoggingDoesNotInstallAdapter() throws Exception {
        try (final var logs = new LoggingState()) {
            final var mojo = new LoggingMojo(() -> {
                logs.namespaces.forEach(JulState::assertRestored);
                logs.namespaces.get(0).logger.info("default-jul");
            });
            final var setting = BaseMojo.class.getDeclaredField("useDefaultLogging");
            setting.setAccessible(true);
            setting.set(mojo, true);
            mojo.execute();
            assertEquals(List.of("default-jul"), logs.namespaces.get(0).messages);
            assertFalse(logs.text().contains("default-jul"));
            logs.namespaces.forEach(JulState::assertRestored);
        }
    }

    @Test
    void realHttpCommandAsyncResponseReachesSlf4j() throws Exception {
        try (final var logs = new LoggingState()) {
            final var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/test", exchange -> {
                final var payload = "shared-http-response".getBytes(UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
                try (final var output = exchange.getResponseBody()) {
                    output.write(payload);
                } finally {
                    exchange.close();
                }
            });
            server.start();
            try {
                new LoggingMojo(() -> new BundleBee()
                                .launch(
                                        "http",
                                        "--path",
                                        "http://localhost:"
                                                + server.getAddress().getPort() + "/test",
                                        "--kubeconfig",
                                        "explicit",
                                        "--bundlebee-kube-api",
                                        "http://localhost:"
                                                + server.getAddress().getPort(),
                                        "--bundlebee-httpclient-threads",
                                        "2"))
                        .execute();
                logs.assertOnce("shared-http-response");
                logs.namespaces.forEach(JulState::assertRestored);
            } finally {
                server.stop(0);
            }
        }
    }

    private static Runnable body(
            final String name, final CountDownLatch entered, final CountDownLatch release, final boolean fail) {
        return () -> {
            final var logger = Logger.getLogger("io.yupiik.bundlebee.realm");
            logger.info(name + "-before");
            entered.countDown();
            await(release);
            logger.info(name + "-after");
            if (fail) {
                throw new IllegalStateException("expected");
            }
        };
    }

    private static void execute(final AbstractMojo mojo) {
        try {
            mojo.execute();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void completed(final Future<?> future, final boolean fail) throws Exception {
        if (fail) {
            assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
        } else {
            future.get(10, TimeUnit.SECONDS);
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "test did not release execution");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void get(final Future<?> future) {
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Realm extends URLClassLoader {
        private Realm() {
            super(
                    new URL[] {
                        LoggingMojo.class.getProtectionDomain().getCodeSource().getLocation(),
                        BaseMojo.class.getProtectionDomain().getCodeSource().getLocation()
                    },
                    BaseMojoLoggingTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            if (name.equals(LoggingMojo.class.getName())
                    || name.equals(BaseMojo.class.getName())
                    || name.startsWith(BaseMojo.class.getName() + "$")) {
                var type = findLoadedClass(name);
                if (type == null) {
                    type = findClass(name);
                }
                if (resolve) {
                    resolveClass(type);
                }
                return type;
            }
            return super.loadClass(name, resolve);
        }
    }

    private static final class LoggingState implements AutoCloseable {
        private final List<JulState> namespaces = List.of(
                new JulState("io.yupiik.bundlebee"),
                new JulState("io.yupiik.fusion"),
                new JulState("org.yaml.snakeyaml"));
        private final PrintStream previous = System.err;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final PrintStream stream = new PrintStream(output, true, UTF_8);

        private LoggingState() {
            System.setErr(stream);
        }

        private String text() {
            return output.toString(UTF_8);
        }

        private void assertOnce(final String message) {
            assertEquals(1, text().lines().filter(it -> it.contains(message)).count(), text());
        }

        @Override
        public void close() {
            System.setErr(previous);
            stream.close();
            namespaces.forEach(JulState::close);
        }
    }

    private static final class JulState implements AutoCloseable {
        private final Logger logger;
        private final Level level;
        private final boolean parents;
        private final Handler[] handlers;
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private boolean closed;
        private final Handler observer = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {
                closed = true;
            }
        };

        private JulState(final String name) {
            logger = Logger.getLogger(name);
            level = logger.getLevel();
            parents = logger.getUseParentHandlers();
            handlers = logger.getHandlers();
            for (final var handler : handlers) {
                logger.removeHandler(handler);
            }
            logger.addHandler(observer);
            logger.setLevel(Level.INFO);
            logger.setUseParentHandlers(false);
        }

        private void assertRestored() {
            assertFalse(logger.getUseParentHandlers());
            assertArrayEquals(new Handler[] {observer}, logger.getHandlers());
            assertFalse(closed);
        }

        @Override
        public void close() {
            for (final var handler : logger.getHandlers()) {
                logger.removeHandler(handler);
            }
            for (final var handler : handlers) {
                logger.addHandler(handler);
            }
            logger.setLevel(level);
            logger.setUseParentHandlers(parents);
        }
    }
}
