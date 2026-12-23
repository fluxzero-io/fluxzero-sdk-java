/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.test;

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.web.HandleGet;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every class in this module is a test class, so these tests name the handlers that stand for test sources.
 */
class TestHandlerIsolationTest {
    static final String EXTERNAL = "https://partner.example.invalid/orders";
    static final Set<Class<?>> testSources = Set.of(Stub.class, QueryStub.class, ConfiguredStub.class);

    @AfterEach
    void tearDown() {
        TestFixture.testSourceOverride.remove();
    }

    @Test
    void defaultsVersionAndPropertySelectIsolation() {
        expectIsolation(false, properties(null, null));
        expectIsolation(false, properties("2026.12.21", null));
        expectIsolation(true, properties("2026.12.22", null));
        expectIsolation(true, properties("2027.01.01", null));
        expectIsolation(true, properties("2026.12.21", "true"));
        expectIsolation(true, properties(null, "true"));
        expectIsolation(false, properties("2026.12.22", "false"));
    }

    @Test
    void isolationAppliesInEveryUnconfiguredHandlerConsumerMode() {
        for (String mode : new String[]{ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE,
                ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE, ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE}) {
            Map<String, String> properties = properties(null, "true");
            properties.put(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY, mode);
            expectIsolation(true, properties);
        }
    }

    @Test
    void sharedDefaultConsumerStillBlocksWithoutIsolation() {
        Map<String, String> properties = properties(null, "false");
        properties.put(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                       ConsumerConfiguration.DEFAULT_APP_CONSUMER_MODE);
        expectIsolation(false, properties);
    }

    @Test
    void handlersThatAreAllTestClassesStillShareAConsumer() {
        TestFixture.testSourceOverride.set(type -> true);
        for (boolean async : new boolean[]{false, true}) {
            fixture(async, properties("2026.12.22", null), new Endpoint(), new Stub())
                    .whenWebRequest(WebRequest.get("/app").build())
                    .verifyExceptionalResult((IllegalStateException failure) ->
                            assertTrue(failure.getMessage().contains("test_package_io_fluxzero_sdk_test"),
                                       failure.getMessage()));
        }
    }

    @Test
    void explicitConsumerOfATestHandlerIsKept() {
        TestFixture.testSourceOverride.set(testSources::contains);
        for (boolean async : new boolean[]{false, true}) {
            fixture(async, properties("2026.12.22", null), new ConfiguredEndpoint(), new ConfiguredStub())
                    .whenWebRequest(WebRequest.get("/configured").build())
                    .verifyExceptionalResult((IllegalStateException failure) -> {
                        assertTrue(failure.getMessage().contains("name=app-http"), failure.getMessage());
                        assertFalse(failure.getMessage().contains("test_"), failure.getMessage());
                    });
        }
    }

    @Test
    void isolationCoversOtherRequestTypes() {
        TestFixture.testSourceOverride.set(testSources::contains);
        for (boolean async : new boolean[]{false, true}) {
            fixture(async, properties(null, "true"), new QueryEndpoint(), new QueryStub())
                    .whenQuery(new Outer()).expectResult("stubbed").expectNoErrors();
            fixture(async, properties(null, "false"), new QueryEndpoint(), new QueryStub())
                    .whenQuery(new Outer()).expectExceptionalResult(IllegalStateException.class);
        }
    }

    @Test
    void asyncFixtureReportsADeadlockThroughAnotherConsumer() {
        TestFixture.createAsync(builder(properties("2026.12.21", null)),
                                new ChainEndpoint(), new ChainCommandHandler(), new Stub())
                .whenWebRequest(WebRequest.get("/chain").build())
                .verifyExceptionalResult((IllegalStateException failure) ->
                        assertTrue(failure.getMessage().contains("TestFixture detected a consumer deadlock"),
                                   failure.getMessage()));
    }

    @Test
    void asyncFixtureAllowsTheSameChainOnAConsumerWithMoreThreads() {
        TestFixture.createAsync(builder(properties("2026.12.21", null)),
                                new ThreadedEndpoint(), new ThreadedCommandHandler(), new ThreadedStub())
                .whenWebRequest(WebRequest.get("/threaded").build())
                .<WebResponse>expectResult(response -> response.getStatus() == 204).expectNoErrors();
    }

    @Test
    void recognizesDirectoriesOfCompiledTestClasses() {
        assertTrue(TestFixture.isTestSource(TestHandlerIsolationTest.class));
        assertFalse(TestFixture.isTestSource(Fluxzero.class));
        assertFalse(TestFixture.isTestSource(String.class));
        assertTrue(TestFixture.isTestOutput("file", "/work/app/target/test-classes/"));
        assertTrue(TestFixture.isTestOutput("file", "/work/app/build/classes/java/test/"));
        assertTrue(TestFixture.isTestOutput("file", "/work/app/build/classes/kotlin/integrationTest/"));
        assertTrue(TestFixture.isTestOutput("file", "/work/app/out/test/classes/"));
        assertTrue(TestFixture.isTestOutput("file", "/work/app/bin/test/"));
        assertFalse(TestFixture.isTestOutput("file", "/work/test/app/target/classes/"));
        assertFalse(TestFixture.isTestOutput("file", "/work/app/build/classes/java/main/"));
        assertFalse(TestFixture.isTestOutput("file", "/repo/app/1.0/app-1.0-tests.jar"));
        assertFalse(TestFixture.isTestOutput("jar", "file:/repo/app-tests.jar!/"));
        assertFalse(TestFixture.isTestOutput("file", null));
    }

    private static void expectIsolation(boolean isolated, Map<String, String> properties) {
        TestFixture.testSourceOverride.set(testSources::contains);
        for (boolean async : new boolean[]{false, true}) {
            var result = fixture(async, properties, new Endpoint(), new Stub())
                    .whenWebRequest(WebRequest.get("/app").build());
            boolean separateAnyway = ConsumerConfiguration.PER_HANDLER_CONSUMER_MODE.equals(
                    properties.get(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY));
            if (isolated || separateAnyway) {
                result.<WebResponse>expectResult(response -> response.getStatus() == 204).expectNoErrors();
            } else {
                result.verifyExceptionalResult((IllegalStateException failure) ->
                        assertTrue(failure.getMessage().contains("deadlock"), failure.getMessage()));
            }
        }
    }

    private static Map<String, String> properties(String defaultsVersion, String isolate) {
        Map<String, String> result = new HashMap<>();
        result.put(ConsumerConfiguration.UNCONFIGURED_HANDLER_CONSUMER_MODE_PROPERTY,
                   ConsumerConfiguration.PER_PACKAGE_CONSUMER_MODE);
        if (defaultsVersion != null) {
            result.put(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, defaultsVersion);
        }
        if (isolate != null) {
            result.put(TestFixture.ISOLATE_TEST_HANDLERS_PROPERTY, isolate);
        }
        return result;
    }

    private static FluxzeroBuilder builder(Map<String, String> properties) {
        return DefaultFluxzero.builder().replacePropertySource(
                existing -> new SimplePropertySource(properties).andThen(existing));
    }

    private static TestFixture fixture(boolean async, Map<String, String> properties, Object... handlers) {
        return async ? TestFixture.createAsync(builder(properties), handlers)
                : TestFixture.create(builder(properties), handlers);
    }

    static class Endpoint {
        @HandleGet("/app")
        WebResponse handle() {
            return Fluxzero.get().webRequestGateway().sendAndWait(WebRequest.get(EXTERNAL).build());
        }
    }

    static class Stub {
        @HandleGet(EXTERNAL)
        WebResponse handle() {
            return WebResponse.builder().status(204).build();
        }
    }

    @Consumer(name = "app-http")
    static class ConfiguredEndpoint {
        @HandleGet("/configured")
        WebResponse handle() {
            return Fluxzero.get().webRequestGateway().sendAndWait(WebRequest.get(EXTERNAL).build());
        }
    }

    @Consumer(name = "app-http")
    static class ConfiguredStub {
        @HandleGet(EXTERNAL)
        WebResponse handle() {
            return WebResponse.builder().status(204).build();
        }
    }

    static class QueryEndpoint {
        @HandleQuery
        String handle(Outer query) {
            return Fluxzero.queryAndWait(new Inner());
        }
    }

    static class QueryStub {
        @HandleQuery
        String handle(Inner query) {
            return "stubbed";
        }
    }

    static class ChainEndpoint {
        @HandleGet("/chain")
        WebResponse handle() {
            Fluxzero.sendCommandAndWait(new CallPartner());
            return WebResponse.builder().status(204).build();
        }
    }

    static class ChainCommandHandler {
        @HandleCommand
        void handle(CallPartner command) {
            Fluxzero.get().webRequestGateway().sendAndWait(WebRequest.get(EXTERNAL).build());
        }
    }

    @Consumer(name = "threaded-http", threads = 2)
    static class ThreadedEndpoint {
        @HandleGet("/threaded")
        WebResponse handle() {
            Fluxzero.sendCommandAndWait(new CallPartnerThreaded());
            return WebResponse.builder().status(204).build();
        }
    }

    static class ThreadedCommandHandler {
        @HandleCommand
        void handle(CallPartnerThreaded command) {
            Fluxzero.get().webRequestGateway().sendAndWait(WebRequest.get(EXTERNAL + "/threaded").build());
        }
    }

    @Consumer(name = "threaded-http", threads = 2)
    static class ThreadedStub {
        @HandleGet(EXTERNAL + "/threaded")
        WebResponse handle() {
            return WebResponse.builder().status(204).build();
        }
    }

    record Outer() {
    }

    record Inner() {
    }

    record CallPartner() {
    }

    record CallPartnerThreaded() {
    }
}
