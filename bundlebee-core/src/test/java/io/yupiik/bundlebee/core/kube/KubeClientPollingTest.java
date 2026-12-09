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
package io.yupiik.bundlebee.core.kube;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.bundlebee.core.configuration.GlobalConfiguration;
import io.yupiik.bundlebee.core.service.ContainerSanitizer;
import io.yupiik.bundlebee.core.yaml.Yaml2JsonConverter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.kubernetes.client.KubernetesClient;
import io.yupiik.fusion.kubernetes.client.KubernetesClientConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

class KubeClientPollingTest {
    @Test
    void forceUpdateStopsPollingAfterRecreation() throws Exception {
        try (final var fixture = new Fixture(true)) {
            fixture.client.apply("""
                            {"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"test",
                            "annotations":{"io.yupiik.bundlebee/force":"true"}},"data":{"value":"new"}}
                            """, "json", Map.of()).toCompletableFuture().join();
            assertTrue(fixture.api.deleted, "The existing resource must have been deleted");
            assertTrue(fixture.api.recreated, "The force update must recreate the deleted resource");
            fixture.assertNoMorePolling();
        }
    }

    @Test
    void immediateDeletionStopsPollingBeforeSchedulerReturnsHandle() throws Exception {
        try (final var fixture = new Fixture(true)) {
            fixture.api.status = 404;
            fixture.awaitDeletion().join();
            fixture.assertNoMorePolling();
        }
    }

    @Test
    void asynchronousDeletionStopsPolling() throws Exception {
        try (final var fixture = new Fixture(false)) {
            fixture.api.pending = new CompletableFuture<>();
            final var result = fixture.awaitDeletion();
            fixture.scheduler.tick();
            assertFalse(result.isDone());
            fixture.api.pending.complete(new Response(404));
            result.join();
            fixture.assertNoMorePolling();
        }
    }

    @Test
    void exceptionalPollStopsPolling() throws Exception {
        for (final var immediate : new boolean[] {false, true}) {
            try (final var fixture = new Fixture(immediate)) {
                final var failure = new IllegalStateException("poll failed");
                fixture.api.pending = new CompletableFuture<>();
                if (immediate) {
                    fixture.api.pending.completeExceptionally(failure);
                }
                final var result = fixture.awaitDeletion();
                if (!immediate) {
                    fixture.scheduler.tick();
                    fixture.api.pending.completeExceptionally(failure);
                }
                assertSame(
                        failure,
                        assertThrows(CompletionException.class, result::join).getCause());
                fixture.assertNoMorePolling();
            }
        }
    }

    @Test
    void synchronousPollFailureStopsPolling() throws Exception {
        try (final var fixture = new Fixture(true)) {
            fixture.api.failure = new IllegalStateException("request failed");
            final var result = fixture.awaitDeletion();
            assertSame(
                    fixture.api.failure,
                    assertThrows(CompletionException.class, result::join).getCause());
            fixture.assertNoMorePolling();
        }
    }

    @Test
    void cancellationStopsPollingEvenWithRequestInFlight() throws Exception {
        for (final var inFlight : new boolean[] {false, true}) {
            try (final var fixture = new Fixture(false)) {
                fixture.api.pending = new CompletableFuture<>();
                final var result = fixture.awaitDeletion();
                if (inFlight) {
                    fixture.scheduler.tick();
                }
                assertTrue(result.cancel(false));
                fixture.api.pending.complete(new Response(200));
                assertTrue(result.isCancelled());
                fixture.assertNoMorePolling();
            }
        }
    }

    @Test
    void timeoutStopsPolling() throws Exception {
        try (final var fixture = new Fixture(false)) {
            final var result = fixture.awaitDeletion();
            // Ticks 1-60 represent 0-29.5s; tick 61 expires at 30s without another GET.
            for (var i = 0; i < 60; i++) {
                fixture.scheduler.tick();
                assertFalse(result.isDone());
                assertEquals(i + 1, fixture.api.requests);
            }
            fixture.scheduler.tick();
            final var failure =
                    assertThrows(CompletionException.class, result::join).getCause();
            assertTrue(failure instanceof IllegalArgumentException);
            assertTrue(failure.getMessage().contains("Resource was not deleted in 30s"));
            assertEquals(60, fixture.api.requests);
            fixture.assertNoMorePolling();
        }
    }

    @Test
    void pendingRequestDoesNotPreventTimeoutOrOverlapPolling() throws Exception {
        try (final var fixture = new Fixture(false)) {
            fixture.api.pending = new CompletableFuture<>();
            final var result = fixture.awaitDeletion();
            for (var i = 0; i < 60; i++) {
                fixture.scheduler.tick();
                assertFalse(result.isDone());
                assertEquals(1, fixture.api.requests, "Only one GET may be in flight");
            }
            fixture.scheduler.tick();
            final var failure =
                    assertThrows(CompletionException.class, result::join).getCause();
            assertTrue(failure instanceof IllegalArgumentException);
            assertTrue(failure.getMessage().contains("Resource was not deleted in 30s"));
            assertEquals(1, fixture.api.requests);
            assertTrue(fixture.scheduler.task.isCancelled());
            fixture.assertNoMorePolling();

            fixture.api.pending.complete(new Response(404));
            assertSame(
                    failure,
                    assertThrows(CompletionException.class, result::join).getCause());
            fixture.assertNoMorePolling();
        }
    }

    private static class Fixture implements AutoCloseable {
        private final ManualScheduler scheduler;
        private final Api api = new Api();
        private final RuntimeContainer configuration = ConfiguringContainer.of().start();
        private final RuntimeContainer clients = ConfiguringContainer.of()
                .disableAutoDiscovery(true)
                .register(new ProvidedInstanceBean<>(ApplicationScoped.class, KubernetesClient.class, () -> api))
                .start();
        private final KubeClient client;

        private Fixture(final boolean immediate) {
            scheduler = new ManualScheduler(immediate);
            try (final var mapperLookup = configuration.lookup(JsonMapper.class);
                    final var settingsLookup = configuration.lookup(GlobalConfiguration.class)) {
                final var mapper = mapperLookup.instance();
                final var settings = settingsLookup.instance();
                client = new KubeClient(
                        new Yaml2JsonConverter(configuration, mapper),
                        new ContainerSanitizer(),
                        new ApiPreloader(mapper, api),
                        clients,
                        mapper,
                        scheduler,
                        settings.deployment(),
                        settings.kube(),
                        () -> "default",
                        new KubernetesClientProducer());
                client.init();
            }
        }

        private CompletableFuture<?> awaitDeletion() throws Exception {
            // The public force-update stage composes this future and does not expose its cancellation.
            // Invoke the private boundary without expanding the production API just for this test.
            final var method = KubeClient.class.getDeclaredMethod("awaitDeletion", Map.class);
            method.setAccessible(true);
            return ((CompletionStage<?>)
                            method.invoke(client, Map.of("kind", "ConfigMap", "metadata", Map.of("name", "test"))))
                    .toCompletableFuture();
        }

        private void assertNoMorePolling() {
            final var requests = api.requests;
            final var executions = scheduler.executions;
            for (var i = 0; i < 3; i++) {
                scheduler.tick();
            }
            assertEquals(requests, api.requests, "No HTTP polling after termination");
            assertEquals(executions, scheduler.executions, "The periodic task must not keep running as a no-op");
        }

        @Override
        public void close() {
            scheduler.shutdownNow();
            clients.close();
            configuration.close();
            api.close();
        }
    }

    private static class ManualScheduler extends ScheduledThreadPoolExecutor {
        private final boolean immediate;
        private Runnable command;
        private ScheduledFuture<?> task;
        private int executions;

        private ManualScheduler(final boolean immediate) {
            super(1);
            this.immediate = immediate;
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                final Runnable command, final long initialDelay, final long delay, final TimeUnit unit) {
            this.command = command;
            // Keep the real cancellable scheduled handle, but advance time explicitly, without sleeps.
            task = super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS);
            if (immediate) {
                tick();
            }
            return task;
        }

        private void tick() {
            if (!task.isDone()) {
                executions++;
                command.run();
            }
        }
    }

    private static class Api extends KubernetesClient {
        private int requests;
        private int status = 200;
        private boolean deleted;
        private boolean recreated;
        private CompletableFuture<HttpResponse<String>> pending;
        private RuntimeException failure;

        private Api() {
            super(new KubernetesClientConfiguration()
                    .setMaster("http://localhost")
                    .setToken("none"));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            requests++;
            if (failure != null) {
                throw failure;
            }
            if ("DELETE".equals(request.method())) {
                deleted = true;
            } else if ("PUT".equals(request.method())) {
                recreated = true;
            }
            final var responseStatus = deleted && "GET".equals(request.method()) ? 404 : status;
            return (CompletableFuture<HttpResponse<T>>) (CompletableFuture<?>)
                    (pending == null ? CompletableFuture.completedFuture(new Response(responseStatus)) : pending);
        }
    }

    private record Response(int statusCode) implements HttpResponse<String> {
        @Override
        public HttpRequest request() {
            return HttpRequest.newBuilder(uri()).build();
        }

        @Override
        public Optional<HttpResponse<String>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (key, value) -> true);
        }

        @Override
        public String body() {
            return "{}";
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return URI.create("http://localhost/api/v1/namespaces/default/configmaps/test");
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
