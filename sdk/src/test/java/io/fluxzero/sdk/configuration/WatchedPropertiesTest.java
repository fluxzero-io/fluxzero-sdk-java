/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.DelegatingClock;
import io.fluxzero.common.DirectExecutorService;
import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.InMemoryTaskScheduler;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.ThrowingRunnable;
import io.fluxzero.common.WatchedFile;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.FluxzeroAdditionalPropertiesSource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.common.encryption.DefaultEncryption;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.ConsumerConfiguration;
import io.fluxzero.sdk.tracking.ConsumerHandlingMode;
import io.fluxzero.sdk.tracking.Tracker;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.Invocation;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static io.fluxzero.sdk.configuration.ApplicationProperties.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WatchedPropertiesTest {
    private static final Duration CHECK_INTERVAL = Duration.ofHours(1);

    @TempDir
    Path root;

    @Test
    void configuresTheActualConsumerFromTheInitialWatchSnapshot() throws Exception {
        String key = ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY;
        var file = write("mode", key + "=ASYNC");
        try (var app = DefaultFluxzero.builder().disableShutdownHook().disableKeepalive()
                .makeApplicationInstance(false).replacePropertySource(i -> watching(file))
                .build(LocalClient.newInstance())) {
            app.registerHandlers(new Object() {
                @HandleCommand
                String handle(String command) {
                    return Tracker.current().orElseThrow().getConfiguration().getHandlingMode() + "/" + getProperty(key);
                }
            });
            assertEquals("ASYNC/ASYNC", app.commandGateway().send("before").get(5, TimeUnit.SECONDS));
            app.execute(f -> assertTrue(writeAndRefresh(file, key + "=SYNC")));
            assertEquals("ASYNC/SYNC", app.commandGateway().send("after").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void resolvingAPropertyDoesNotValidateItsApplicationRange() throws Exception {
        var file = write("limits", "lower=1\nupper=5");
        withProperties(watching(file), app -> {
            assertEquals("5", getProperty("upper"));
            assertTrue(writeAndRefresh(file, "lower=1\nupper=0"));
            assertEquals("1", getProperty("lower"));
            assertEquals("0", getProperty("upper"));
            assertTrue(writeAndRefresh(file, "lower=1\nupper=3"));
            assertEquals("3", getProperty("upper"));
        });
    }

    @Test
    void capturesTheInitialDefaultsVersionIncludingFileAliases() throws Exception {
        var file = write("defaults", "FLUXZERO_DEFAULTS_VERSION=2026.06.20\ncopy=${fluxzero.defaults.version}");
        withProperties(watching(file), f -> {
            assertEquals("2026.06.20", getProperty(DEFAULTS_VERSION_PROPERTY));
            assertEquals(ConsumerHandlingMode.ASYNC, f.configuration().defaultConsumerConfigurations()
                    .get(MessageType.WEBREQUEST).getHandlingMode());
            assertTrue(writeAndRefresh(file, "fluxzero.defaults.version=2025.01.01\ncopy=${fluxzero.defaults.version}"));
            assertEquals("2026.06.20", getProperty(DEFAULTS_VERSION_PROPERTY));
            assertEquals("2026.06.20", getProperty("FLUXZERO_DEFAULTS_VERSION"));
            assertEquals("2026.06.20", getProperty("copy"));
        });
    }

    @Test
    void invalidComponentSettingsReleaseTheStartupSubscriptionsAndClient() throws Exception {
        var file = write("mode", ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY + "=invalid");
        assertFailedStartupReleasesResources(watching(file));
        assertFailedStartupReleasesResources(source(root.resolve("missing") + ",watch:" + file));
    }

    @Test
    void closesCachesOnceIfComponentConfigurationFailsBeforeHandover() throws Exception {
        var file = write("mode", ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY + "=invalid");
        var cache = mock(Cache.class);
        when(cache.isEmpty()).thenReturn(true);
        var builder = builder(watching(file)).replaceCache(cache).withModelCache(cache);
        assertThrows(IllegalArgumentException.class, () -> builder.build(LocalClient.newInstance()));
        verify(cache).close();
    }

    private void assertFailedStartupReleasesResources(PropertySource source) {
        var client = LocalClient.newInstance();
        var stopped = new AtomicInteger();
        client.beforeShutdown(stopped::incrementAndGet);
        var scheduler = new InMemoryTaskScheduler();
        try {
            assertThrows(IllegalArgumentException.class, () -> builder(source)
                    .replaceTaskScheduler(c -> scheduler).build(client));
            assertTrue(scheduler.getScheduledDeadlines().isEmpty());
            assertEquals(1, stopped.get());
        } finally {
            scheduler.shutdown();
            client.shutDown();
        }
    }

    @Test
    void onlyResolvesStaticValuesReferencedByTheWatchedFile() throws Exception {
        var fixed = write("fixed", "region=eu\nkey=region\nSITE_LABEL=$${${key}}\nunused=${unused}\nref=${copy}");
        var live = write("live", "copy=${site.label}");
        withProperties(source(fixed + ",watch:" + live), f -> {
            assertEquals("$eu", getProperty("site.label"));
            assertEquals("$eu", substituteProperties("$${region}"));
            assertEquals("$eu", getProperty("ref"));
            assertFalse(writeAndRefresh(live, "copy=${ref}"));
            assertEquals("$eu", getProperty("copy"));
            assertTrue(writeAndRefresh(live, "SITE_LABEL=$${region}\ncopy=${site.label}"));
            assertEquals("$eu", getProperty("copy"));
            assertTrue(writeAndRefresh(live, "copy=${site.label}"));
            assertEquals("$eu", getProperty("copy"));
        });
    }

    @Test
    void validatesTheEffectiveLiveValuesThroughTheConfiguredDecorator() throws Exception {
        record Ports(PropertySource base) implements PropertySource.Decorator {
            public PropertySource withBase(PropertySource source) {
                return new Ports(source);
            }

            public String get(String key) {
                String value = base.get(key);
                if ("port".equalsIgnoreCase(key) && value != null) {
                    Integer.parseInt(value);
                }
                return value;
            }
        }
        var file = write("live", "port=8080\nregion=eu");
        withProperties(new Ports(watching(file)), f -> {
            assertFalse(writeAndRefresh(file, "port=invalid\nregion=us"));
            assertFalse(writeAndRefresh(file, "PORT=invalid\nregion=us"));
            assertEquals("8080", getProperty("port"));
            assertEquals("eu", getProperty("region"));
        });
    }

    @Test
    void mixesFourKindsOfFilesAndReopensTheCurrentFilesOnRestart() throws Exception {
        var fixed = write("fixed", "token=A");
        var optional = root.resolve("optional");
        var live = write("live", "text=${label:default}-${token}\nlabel=first");
        var override = write("override", "label=override");
        var source = source(fixed + ",optional:" + optional + ",watch:" + live + ",watch:optional:" + override);
        try (var first = start(source); var second = start(source)) {
            assertNotSame(first.propertySource(), second.propertySource());
            assertEquals("override-A", first.propertySource().get("text"));
            Files.writeString(fixed, "token=B");
            Files.writeString(optional, "later=yes");
            Files.writeString(live, "text=${label:default}-${token}-changed\nlabel=second");
            Files.delete(override);
            first.execute(f -> {
                assertTrue(refresh());
                assertEquals(Set.of(3, 4), reloadMetrics().keySet());
                assertEquals("second-A-changed", getProperty("text"));
                assertNull(getProperty("later"));
            });
            assertEquals("override-A", second.propertySource().get("text"));
            try (var restart = start(source)) {
                assertEquals("second-B-changed", restart.propertySource().get("text"));
                assertEquals("yes", restart.propertySource().get("later"));
            }
            first.execute(f -> {
                assertTrue(writeAndRefresh(override, "label=restored"));
                assertEquals("restored-A-changed", getProperty("text"));
            });
        }
    }

    @Test
    void callbacksSeeTheirOwnInstanceAndRestoreTheCaller() throws Exception {
        var file = write("service", "first");
        var seen = new ArrayList<String>();
        try (var a = start(source("").andThen(key -> "owner".equals(key) ? "A" : null));
             var b = start(source("").andThen(key -> "owner".equals(key) ? "B" : null))) {
            b.execute(f -> {
                var subscription = a.watchFile(file, change -> seen.add("read " + getProperty("owner")),
                                               update -> seen.add("reported " + getProperty("owner")));
                assertEquals("B", getProperty("owner"));
                Files.writeString(file, "second");
                assertTrue(subscription.refresh());
                assertEquals("B", getProperty("owner"));
                assertEquals(List.of("read A", "reported A", "read A", "reported A"), seen);
            });
        }
    }

    @Test
    void registrationIsolatesTheInitialDeliveryFromPreparedAndRegularHandlerBatches() throws Exception {
        record Watch(boolean regular) {}
        var file = write("service", "first");
        var events = new ArrayList<String>();
        try (var owner = start(source(""));
             var caller = builder(source("")).registerUserProvider(new FixedUserProvider(new MockUser("caller")))
                     .build(LocalClient.newInstance())) {
            caller.commandGateway().registerHandler(new Object() {
                @LocalHandler
                @HandleCommand
                void handle(Watch command) {
                    var message = DeserializingMessage.getCurrent();
                    var invocation = Invocation.getCurrent();
                    assertNotNull(message);
                    assertNotNull(invocation);
                    assertEquals(command.regular(), DeserializingMessage.hasThreadLocalContext());
                    DeserializingMessage.computeForBatchIfAbsent("caller", k -> message);
                    DeserializingMessage.whenBatchCompletes(e -> events.add("caller complete"));
                    var watch = owner.watchFile(file, change -> {
                        assertSame(owner, Fluxzero.get());
                        assertNull(DeserializingMessage.getCurrent());
                        assertNull(Invocation.getCurrent());
                        var nested = new DeserializingMessage(new Message("nested"), MessageType.EVENT, owner.serializer());
                        nested.run(m -> {
                            assertNull(DeserializingMessage.getBatchResource("caller"));
                            DeserializingMessage.whenBatchCompletes(e -> events.add("nested complete"));
                        });
                    }, update -> {
                        assertNull(DeserializingMessage.getCurrent());
                        assertNull(Invocation.getCurrent());
                        events.add("observed");
                    });
                    assertEquals(1, watch.lastUpdate().appliedRevision());
                    watch.cancel();
                    assertSame(caller, Fluxzero.get());
                    assertSame(message, DeserializingMessage.getCurrent());
                    assertSame(invocation, Invocation.getCurrent());
                    assertSame(message, DeserializingMessage.getBatchResource("caller"));
                    events.add("restored");
                }
            });
            caller.execute(f -> {
                for (var command : List.of(new Watch(false), new Watch(true))) {
                    events.clear();
                    // A Message takes the regular handler path. A bare payload exercises LocalExecution.
                    f.commandGateway().sendAndWait(command.regular() ? new Message(command) : command);
                    assertEquals(List.of("nested complete", "observed", "restored", "caller complete"), events);
                }
            });
        }
    }

    @Test
    void startupAndRefreshValidateWithoutTheCallingMessage() throws Exception {
        var file = write("service", "copy=${region}");
        var checks = new AtomicInteger();
        var source = watching(file).andThen(onLookup("region", () -> {
            assertNull(DeserializingMessage.getCurrent());
            checks.incrementAndGet();
            return "eu";
        }));
        try (var caller = start(source(""))) {
            var trigger = new DeserializingMessage(new Message("request"), MessageType.COMMAND, caller.serializer());
            caller.execute(f -> trigger.run(m -> {
                try (var app = start(source)) {
                    int initial = checks.get();
                    assertTrue(initial > 0);
                    app.execute(a -> assertTrue(writeAndRefresh(file, "copy=next-${region}")));
                    assertTrue(checks.get() > initial);
                }
                assertSame(m, DeserializingMessage.getCurrent());
                assertSame(f, Fluxzero.get());
            }));
        }
    }

    @Test
    void rejectsOnlyTheInvalidFileInAProjectionAndKeepsLayerOrder() throws Exception {
        var paths = new Path[32];
        for (int i = 0; i < paths.length; i++) {
            paths[i] = write("file-" + i, "key." + i + "=before");
        }
        withProperties(watching(paths), f -> {
            for (int i = 0; i < paths.length; i++) {
                String extra = i == 31 ? "\ninvalid=encrypted|unknown|hidden" : "";
                Files.writeString(paths[i], "key." + i + "=after\norder=" + i + extra);
            }
            assertTrue(refresh());
            for (int i = 0; i < 31; i++) {
                assertEquals("after", getProperty("key." + i));
            }
            assertEquals("before", getProperty("key.31"));
            assertEquals("30", getProperty("order"));
            assertEquals(FileWatcher.Status.REJECTED, reloadMetrics().get(32).status());
            // Drain dependency rechecks requested by the other files before publishing the repair.
            assertFalse(refresh());
            assertTrue(writeAndRefresh(paths[31], "key.31=after\norder=31\ncopy=${key.0}"));
            assertEquals("after", getProperty("copy"));
            assertEquals("31", getProperty("order"));

            // Keep the keys stable so these replacements can share validation.
            for (int i = 0; i < 31; i++) {
                String value = i == 0 ? "encrypted|unknown|hidden" : "ok";
                Files.writeString(paths[i], "key." + i + "=" + value + "\norder=" + i);
            }
            assertTrue(refresh());
            assertEquals("after", getProperty("key.0"));
            assertEquals(FileWatcher.Status.REJECTED, reloadMetrics().get(1).status());
            for (int i = 1; i < 31; i++) {
                assertEquals("ok", getProperty("key." + i));
            }
        });
    }

    @Test
    void interruptedStartupClosesTheClientAndRestoresInterruptStatus() throws Exception {
        var file = write("service", "port=${stop}");
        var source = watching(file).andThen(onLookup("stop", () -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException();
        }));
        var closed = new AtomicBoolean();
        var client = LocalClient.newInstance();
        client.beforeShutdown(() -> closed.set(true));
        try {
            assertThrows(IllegalArgumentException.class, () -> builder(source).build(client));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(closed.get());
        } finally {
            Thread.interrupted();
            client.shutDown();
        }
    }

    @Test
    void failedStartDoesNotExposeAStagedLayerOrKeepTheSchedulerAlive() throws Exception {
        var file = root.resolve("config.json");
        var source = watching(file);
        assertFailedStartupReleasesResources(source);
        Files.writeString(file, "{broken");
        assertThrows(IllegalArgumentException.class, () -> start(source("watch:optional:" + file)));
        Files.writeString(file, "{\"value\":\"${missing}\"}");
        assertThrows(IllegalArgumentException.class, () -> start(source));
        for (String invalid : List.of("watch:", "watch:classpath:foo", "optional:watch:" + file,
                                      file + ",watch:" + file.toUri(), "watch:watch:" + file)) {
            assertThrows(IllegalArgumentException.class, () -> start(source(invalid)));
        }
        Files.delete(file);
        try (var app = start(source("watch:optional:" + file))) {
            assertNull(app.propertySource().get("value"));
            app.execute(fc -> assertTrue(writeAndRefresh(file, "{\"value\":1}")));
            assertEquals("1", app.propertySource().get("value"));
        }
    }

    @Test
    void rejectsTheEntireLayerIncludingShadowedValuesAndKeepsRevisionHistory() throws Exception {
        var file = write("source.json", "{\"active\":1}");
        var higher = write("higher", "masked=preferred");
        withProperties(source("watch:" + file + "," + higher), f -> {
            long revision = 1;
            for (String invalid : List.of("null", "[]", "{}{}", "{\"a\":1,\"a\":1}", "{\"a\":null}",
                    "{\" \":true}", "{\"active\":2,\"masked\":\"${missing.key}\"}",
                    "{\"active\":2,\"masked\":\"encrypted|unknown|hidden\"}",
                    "{\"active\":2,\"a\":\"${b}\",\"b\":\"${a}\"}")) {
                assertFalse(writeAndRefresh(file, invalid));
                assertEquals("1", getProperty("active"));
                assertEquals("preferred", getProperty("masked"));
                var status = reloadMetrics().get(1);
                assertEquals(++revision, status.revision());
                assertEquals(1, status.appliedRevision());
                assertEquals(FileWatcher.Status.REJECTED, status.status());
            }
            assertFalse(writeAndRefresh(file, "{\"active\":1}"));
            assertEquals(FileWatcher.Status.RECOVERED, reloadMetrics().get(1).status());
            assertTrue(writeAndRefresh(file, "{\"active\":\"${missing:ok}\",\"label\":\"$${active}\"}"));
            assertEquals("ok", getProperty("active"));
            assertEquals("$ok", getProperty("label"));
        });
    }

    @Test
    void preservesCustomLookupForwardReferencesAndComposition() throws Exception {
        var file = write("file", "answer=${custom}-${other}-${fixed}\nservice=local");
        var second = write("second", "other=value");
        var custom = new DefaultPropertySource() {
            @Override
            public String get(String name) {
                return name.equals("custom") ? "preserved" : super.get(name);
            }
        };
        var first = new SimplePropertySource(Map.of("fixed", "first", "service", "override"));
        var settings = watching(file, second).andThen(first).andThen(custom);
        withProperties(settings, f -> {
            assertEquals("preserved", getProperty("custom"));
            assertEquals("override", getProperty("service"));
            assertEquals("preserved-value-first", getProperty("answer"));
            assertFalse(writeAndRefresh(second, "elsewhere=gone"));
            assertEquals("value", getProperty("other"));
            assertTrue(writeAndRefresh(second, "other=next"));
            assertEquals("preserved-next-first", getProperty("answer"));
        });
    }

    @Test
    void keepsHigherOverridesWhenAKeyOrAnOptionalFileDisappears() throws Exception {
        var file = write("service", "mode=live\nregion=west");
        var pin = new SimplePropertySource(Map.of("mode", "fixed"));
        var sources = pin.andThen(source("watch:optional:" + file)).andThen(new FluxzeroAdditionalPropertiesSource());
        withProperties(sources, f -> {
            assertEquals("fixed", getProperty("mode"));
            assertEquals("west", getProperty("region"));
            assertTrue(writeAndRefresh(file, "copy=${mode}"));
            assertNull(getProperty("region"));
            assertEquals("fixed", getProperty("copy"));
            Files.delete(file);
            assertTrue(refresh());
            assertEquals(FileWatcher.Status.REMOVED, reloadMetrics().get(1).status());
            assertNull(getProperty("copy"));
            assertTrue(writeAndRefresh(file, "copy=${mode}"));
            assertEquals("fixed", getProperty("copy"));
            assertEquals(4, reloadMetrics().get(1).appliedRevision());
        });
    }

    @Test
    void startupDefaultsRemainConsistentInFixedAndLiveReferences() throws Exception {
        var fixed = write("fixed", "version=${fluxzero.defaults.version:absent}");
        var live = write("live", "copy=${version}");
        String updated = "FLUXZERO_DEFAULTS_VERSION=2026.11.01\ncopy=${version}";
        try (var app = start(source(fixed + ",watch:" + live))) {
            app.execute(f -> assertTrue(writeAndRefresh(live, updated)));
            assertNull(app.propertySource().get("FLUXZERO_DEFAULTS_VERSION"));
            assertNull(app.propertySource().get(DEFAULTS_VERSION_PROPERTY));
            assertEquals("absent", app.propertySource().get("copy"));
        }
        Files.writeString(live, "copy=${version}");
        var exact = new SimplePropertySource(Map.of("FLUXZERO_DEFAULTS_VERSION", "2026.01.01"));
        try (var app = start(source(fixed + ",watch:" + live).andThen(exact))) {
            app.execute(f -> assertTrue(writeAndRefresh(live, updated)));
            assertNull(getDefaultsVersion(app.propertySource()));
            assertEquals("2026.01.01", app.propertySource().get("FLUXZERO_DEFAULTS_VERSION"));
            assertEquals("absent", app.propertySource().get("copy"));
        }
    }

    @Test
    void scopedRefreshSkipsOtherSubscribersEvenToTheSameFile() throws Exception {
        var file = write("source", "key=first");
        var calls = new AtomicInteger();
        var app = start(watching(file));
        var scheduler = (InMemoryTaskScheduler) app.taskScheduler();
        WatchedFile subscription;
        try (app) {
            var before = scheduler.getScheduledDeadlines();
            subscription = app.watchFile(file, c -> calls.incrementAndGet());
            assertEquals(before, scheduler.getScheduledDeadlines());
            app.execute(f -> {
                assertTrue(writeAndRefresh(file, "key=second"));
                assertEquals("second", getProperty("key"));
                assertEquals(1, calls.get());
            });
            assertTrue(subscription.refresh());
            assertEquals(2, calls.get());
            assertEquals(2, subscription.lastUpdate().appliedRevision());
            assertFalse(subscription.refresh());
            subscription.cancel();
            assertFalse(subscription.refresh());
            app.execute(f -> assertTrue(writeAndRefresh(file, "key=third")));
            assertEquals(2, calls.get());
        }
        assertFalse(subscription.refresh());
        assertThrows(IllegalStateException.class, () -> app.watchFile(file, c -> fail()));
        assertTrue(((InMemoryTaskScheduler) app.taskScheduler()).getScheduledDeadlines().isEmpty());
    }

    @Test
    void concurrentFilesCannotTradeRequiredKeysDuringRefresh() throws Exception {
        var first = write("first", "x=one");
        var second = write("second", "y=two");
        var other = write("other", "copy=${x}/${y}");
        withProperties(watching(first, second, other), f -> {
            Files.writeString(first, "y=new");
            Files.writeString(second, "x=new");
            assertFalse(refresh());
            assertEquals("one/two", getProperty("copy"));
            assertEquals(FileWatcher.Status.REJECTED, reloadMetrics().get(1).status());
            assertEquals(FileWatcher.Status.REJECTED, reloadMetrics().get(2).status());
        });
    }

    @Test
    void slowLookupInAnUnchangedLayerDoesNotBlockIndependentChanges() throws Exception {
        var fixed = write("fixed", "setting=${custom}");
        var dependent = write("dependent", "copy=${setting}");
        var first = write("first", "a=before");
        var second = write("second", "b=before");
        var block = new AtomicBoolean();
        var pause = new Pause();
        var custom = onLookup("custom", () -> {
            if (block.compareAndSet(true, false)) {
                pause.block();
            }
            return "custom";
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var app = start(source(fixed + ",watch:" + first + ",watch:" + second + ",watch:" + dependent)
                                     .andThen(custom))) {
            Files.writeString(first, "a=after");
            Files.writeString(second, "b=after");
            block.set(true);
            var result = pool.submit(() -> app.apply(f -> refresh()));
            pause.whileBlocked(() -> {
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ("before".equals(app.propertySource().get("a")) && "before".equals(app.propertySource().get("b"))) {
                    assertTrue(System.nanoTime() < deadline, "The other file must be applied before releasing the lookup");
                    Thread.yield();
                }
            });
            assertTrue(result.get(5, TimeUnit.SECONDS));
            assertEquals("after", app.propertySource().get("a"));
            assertEquals("after", app.propertySource().get("b"));
        }
    }

    @Test
    void shutdownDuringValidationCannotActivateTheCandidate() throws Exception {
        var pause = new Pause();
        var returned = new CompletableFuture<Void>();
        var file = write("source", "version=one");
        var blocked = onLookup("wait", () -> {
            pause.block();
            returned.complete(null);
            return "two";
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
             var app = start(watching(file).andThen(blocked))) {
            Files.writeString(file, "version=${wait}");
            var result = pool.submit(() -> app.apply(f -> refresh()));
            pause.whileBlocked(() -> {
                pool.submit(() -> app.close(true)).get(5, TimeUnit.SECONDS);
                assertFalse(result.get(5, TimeUnit.SECONDS));
            });
            returned.get(5, TimeUnit.SECONDS);
            assertEquals("one", app.propertySource().get("version"));
        }
    }

    @Test
    void fixtureCopiesConfigurationWithoutRetainingAnEarlierBuildsValues() throws Exception {
        var file = write("service", "old=1");
        var builder = builder(watching(file));
        try (var app = builder.build(LocalClient.newInstance())) {
            assertEquals("1", app.propertySource().get("old"));
        }
        Files.writeString(file, "current=2");
        var fixture = TestFixture.create(builder).getFluxzero();
        assertEquals("2", fixture.propertySource().get("current"));
        assertNull(fixture.propertySource().get("old"));
    }

    @Test
    void fixtureOverridesAndFileChangesRemainInstanceLocal() throws Exception {
        var file = write("source", "service=initial");
        var fixture = TestFixture.create(builder(watching(file)));
        var async = fixture.async();
        var spy = async.spy().withProperty("service", "test");
        Files.writeString(file, "service=updated");
        int revision = 0;
        var banner = write("banner", "first");
        for (var test : List.of(fixture, async, spy)) {
            var owner = test.getFluxzero();
            var seen = new ArrayList<Fluxzero>();
            var fileWatch = owner.watchFile(banner, c -> seen.add(Fluxzero.get()), u -> seen.add(Fluxzero.get()));
            Files.writeString(banner, Integer.toString(++revision));
            assertTrue(fileWatch.refresh());
            fileWatch.cancel();
            owner.watchFile(banner, c -> seen.add(Fluxzero.get())).cancel();
            assertEquals(5, seen.size());
            seen.forEach(app -> assertSame(owner, app));
            owner.execute(f -> {
                assertTrue(refresh());
                assertEquals(test == spy ? "test" : "updated", getProperty("service"));
            });
        }
    }

    @Test
    void rechecksRejectedReferencesWhenAnotherLayerBecomesValid() throws Exception {
        var first = write("first", "one=before");
        var second = write("second", "two=before");
        var retried = new CompletableFuture<Void>();
        var listener = onLookup("retry", () -> {
            retried.complete(null);
            return "yes";
        });
        var settings = new SimplePropertySource(Map.of(CONFIG_RELOAD_ERROR_AFTER_PROPERTY, "PT0S"));
        var files = watching(first, second);
        withProperties(settings.andThen(files).andThen(listener), f -> {
            assertFalse(writeAndRefresh(first, "one=${dependency}/${retry}"));
            assertEquals("before", getProperty("one"));
            Files.writeString(second, "dependency=ready");
            // A regular tick skips unchanged rejected bytes. Only the dependency can trigger a retry.
            f.withClock(Clock.fixed(f.clock().instant().plus(CHECK_INTERVAL), ZoneOffset.UTC));
            retried.get(5, TimeUnit.SECONDS);
            assertFalse(refresh());
            assertEquals("ready/yes", getProperty("one"));
            assertEquals(2, reloadMetrics().get(1).appliedRevision());

            // The reverse reference would introduce a cycle across the two files.
            assertFalse(writeAndRefresh(second, "dependency=${one}\npartial=hidden"));
            assertNull(getProperty("partial"));
            assertEquals("ready/yes", getProperty("one"));
            assertTrue(writeAndRefresh(second, "dependency=restored"));
            assertEquals("restored/yes", getProperty("one"));
        });
    }

    @Test
    void decryptsOnceWithOrWithoutACustomLookup() throws Exception {
        var file = write("service", "");
        var base = watching(file).andThen(new DefaultPropertySource());
        var encryption = new DefaultEncryption();
        String inner = encryption.encrypt("inner");
        for (var source : List.of(new DecryptingPropertySource(base, encryption),
                                  new DecryptingPropertySource(base, encryption) {},
                                  new DecryptingPropertySource(base, encryption) {
                                      @Override
                                      public String get(String name) {
                                          return "custom".equals(name) ? "override" : super.get(name);
                                      }
                                  })) {
            Files.writeString(file, "sample=" + encryption.encrypt(inner) + "\ncopy=${sample}\nplain=value");
            withProperties(source, f -> {
                assertEquals(inner, getProperty("sample"));
                assertEquals(inner, getProperty("copy"));
                assertEquals("value", getProperty("plain"));
                assertEquals(source.get("custom"), getProperty("custom"));
                assertTrue(writeAndRefresh(file, "sample=" + encryption.encrypt(inner) + "\nplain=updated"));
                assertEquals(inner, getProperty("sample"));
                assertEquals("updated", getProperty("plain"));
            });
        }
    }

    @Test
    void keepsDollarHandlingAcrossLayersTemplatesAndRefresh() throws Exception {
        var fixed = write("fixed", "fixed=${label}");
        var live = write("live", "region=eu\nlabel=$${region}\ncopy=${label}");
        withProperties(source(fixed + ",watch:" + live), f -> {
            for (String key : List.of("label", "fixed", "copy")) {
                assertEquals("$eu", getProperty(key));
                assertEquals("$eu/eu", substituteProperties("${" + key + "}/${region}"));
                assertEquals("$eu", f.propertySource().substituteProperties("${" + key + "}"));
            }
            assertFalse(writeAndRefresh(live, "region=us\nlabel=${copy}\ncopy=${label}"));
            assertEquals("$eu/eu", substituteProperties("${copy}/${region}"));
            assertTrue(writeAndRefresh(live, "region=us\nkey=region\nlabel=$$${${key}}\ncopy=${label}"));
            assertEquals("$$us", getProperty("fixed"));
            var templates = new Properties();
            templates.setProperty("line", "${copy}/$${missing:fallback}");
            assertEquals("$$us/$fallback", substituteProperties(templates).getProperty("line"));
        });
    }

    @Test
    void missingKeyPolicyIsLocalAndCannotBeChangedByTheFile() throws Exception {
        var file = write("service", "size=1\nfluxzero.config.failOnUnresolvedPlaceholders=false");
        var source = watching(file);
        try (var strict = start(source); var templates = start(allowTemplates(source))) {
            Files.writeString(file, "size=2\ntext=$${later}\nfluxzero.config.failOnUnresolvedPlaceholders=false");
            strict.execute(f -> assertFalse(refresh()));
            templates.execute(f -> assertTrue(refresh()));
            assertEquals("1", strict.propertySource().get("size"));
            assertNull(strict.propertySource().get("text"));
            assertEquals("2", templates.propertySource().get("size"));
            assertEquals("$${later}", templates.propertySource().get("text"));
            strict.execute(f -> assertTrue(writeAndRefresh(file, "size=2\ntext=$${later:eu}")));
            assertEquals("$eu", strict.propertySource().get("text"));
        }
    }

    @Test
    void keepsUnresolvedValuesUntilExplicitSubstitutionOrAValueArrives() throws Exception {
        var live = write("settings.json", "{\"region\":\"eu\",\"text\":\"${region}-$${unknown}\"}");
        var templates = write("templates.properties",
                              "greeting=Hello ${customer} from ${region}\nlabel=Region ${region}");
        var source = watching(live, templates);
        assertThrows(IllegalArgumentException.class, () -> start(source));
        withProperties(allowTemplates(source), f -> {
            assertNull(getProperty("customer"));
            assertEquals("Hello ${customer} from ${region}", getProperty("greeting"));
            assertEquals("Region eu", getProperty("label"));
            assertEquals("${region}-$${unknown}", getProperty("text"));
            assertThrows(IllegalStateException.class, () -> substituteProperties("${text}"));
            assertTrue(writeAndRefresh(live, """
                    {"region":"eu","customer":"Ada","text":"$${unknown}","unknown":"eu"}
                    """));
            assertEquals("Hello Ada from eu", getProperty("greeting"));
            assertEquals("$eu", getProperty("text"));
            assertTrue(writeAndRefresh(live, "{\"text\":\"$${unknown}\"}"));
            assertEquals("Hello ${customer} from ${region}", getProperty("greeting"));
            assertEquals("$${unknown}", getProperty("text"));
            assertTrue(writeAndRefresh(templates, "customer=Ada\nunknown=known\ngreeting=Hello ${customer}"));
            assertEquals("Hello Ada", getProperty("greeting"));
            assertEquals("$known", getProperty("text"));
        });
    }

    @Test
    void keepsUnresolvedTextAndRejectsExcessiveExpansionAndDuplicateKeys() throws Exception {
        var fixed = write("fixed", "plain=${absent}");
        var live = write("live", "a=$${literal}\nb=${a}");
        withProperties(allowTemplates(source(fixed + ",watch:" + live)), f -> {
            assertEquals("${a}", getProperty("b"));
            assertEquals("$${literal}", getProperty("a"));
            assertEquals("${absent}", getProperty("plain"));
            for (String invalid : List.of("a=1\na=1", "=empty", "large=" + "${missing:x}".repeat(65537),
                                          "a=\\uZZZZ")) {
                assertFalse(writeAndRefresh(live, invalid));
                assertEquals("${a}", getProperty("b"));
            }
        });
    }

    @Test
    void startupLimitsStayLocalAndABiggerRevisionCannotOverrideThem() throws Exception {
        var file = write("live", "key=ok");
        var limits = new SimplePropertySource(Map.of("fluxzero.config.maxFileBytes", "6",
                                                     "fluxzero.config.maxConcurrentReads", "1"));
        try (var small = start(limits.andThen(watching(file)));
             var normal = start(watching(file))) {
            Files.writeString(file, "key=changed\nfluxzero.config.maxFileBytes=1000");
            small.execute(f -> assertFalse(refresh()));
            normal.execute(f -> assertTrue(refresh()));
            assertEquals("ok", small.propertySource().get("key"));
            assertEquals("changed", normal.propertySource().get("key"));
            var other = small.watchFile(file, change -> fail(), update -> {});
            assertEquals(FileWatcher.Status.UNAVAILABLE, other.lastUpdate().status());
            Files.writeString(file, "key=up");
            small.execute(f -> assertTrue(refresh()));
            assertEquals("up", small.propertySource().get("key"));
        }
    }

    @Test
    void invalidTimingSettingsKeepReadLimitsAndBadLimitsAreRejectedWithoutValues() {
        var fallback = ApplicationProperties.watchSettings(new SimplePropertySource(Map.of(
                CONFIG_WATCH_MODE_PROPERTY, "other", "fluxzero.config.maxFileBytes", "8",
                "fluxzero.config.maxConcurrentReads", "3")));
        assertEquals(new FileWatcher.Limits(8, 3), fallback.limits());
        for (var key : List.of("fluxzero.config.maxFileBytes", "fluxzero.config.maxConcurrentReads")) {
            for (var value : List.of("0", "-1", "2147483648", "invalid-secret")) {
                var error = assertThrows(IllegalArgumentException.class, () -> ApplicationProperties.watchSettings(
                        new SimplePropertySource(Map.of(key, value))));
                assertFalse(error.getMessage().contains(value));
            }
        }
    }

    @Test
    void defaultsAreLazyAndInvalidSettingsFallBackToFileOnly() {
        var fallback = ApplicationProperties.watchSettings(new SimplePropertySource(Map.of(
                CONFIG_WATCH_MODE_PROPERTY, "other")));
        assertEquals(FileWatcher.Mode.FILE, fallback.mode());
        assertEquals(Duration.ofSeconds(10), fallback.refreshInterval());
        assertEquals(Duration.ofSeconds(3), ApplicationProperties.watchSettings(new SimplePropertySource(Map.of(
                CONFIG_REFRESH_INTERVAL_PROPERTY, "PT3S", CONFIG_RELOAD_ERROR_AFTER_PROPERTY, "PT0S"))).refreshInterval());
        var app = start(name -> null);
        try (app) {
            app.execute(f -> {
                assertFalse(refresh());
                assertTrue(reloadMetrics().isEmpty());
            });
        }
        assertThrows(IllegalStateException.class, () -> app.watchFile(root.resolve("late"), change -> fail()));
    }

    @Nested
    class ScheduledRefresh {
        private static final Instant FIRST_CHECK = Instant.EPOCH.plus(CHECK_INTERVAL).plusSeconds(1);
        private final DelegatingClock clock = new DelegatingClock();

        @BeforeEach
        void freezeClock() {
            advanceTo(Instant.EPOCH);
        }

        private void advanceTo(Instant instant) {
            clock.setDelegate(Clock.fixed(instant, ZoneOffset.UTC));
        }

        private InMemoryTaskScheduler scheduler(Clock time) {
            return new InMemoryTaskScheduler("watch", time, DirectExecutorService.newInstance(), false);
        }

        @Test
        void refreshDuringComponentConstructionDoesNotSplitTheStartupSnapshot() throws Exception {
            String key = ConsumerConfiguration.DEFAULT_HANDLING_MODE_PROPERTY;
            var file = write("mode", key + "=ASYNC");
            var timer = scheduler(clock);
            var changed = new AtomicBoolean();
            var settings = watching(file).andThen(onLookup(DEFAULT_DELIVERY_GUARANTEE_PROPERTY, () -> {
                if (changed.compareAndSet(false, true)) {
                    assertDoesNotThrow(() -> Files.writeString(file, key + "=SYNC"));
                    advanceTo(FIRST_CHECK);
                }
                return null;
            }));
            try (var app = builder(settings).replaceTaskScheduler(c -> timer).build(LocalClient.newInstance())) {
                assertEquals(ConsumerHandlingMode.ASYNC, app.configuration().defaultConsumerConfigurations()
                        .get(MessageType.COMMAND).getHandlingMode());
                assertEquals("ASYNC", app.configuration().propertySource().get(key));
                assertEquals("SYNC", app.propertySource().get(key));
                app.execute(f -> assertEquals(2, reloadMetrics().get(1).appliedRevision()));
            }
        }

        @Test
        void revalidatesAChangeDuringStartupAndRecordsJointActivation() throws Exception {
            var first = write("first", "copy=${second}-${resolved}");
            var second = write("second", "second=one");
            var timer = scheduler(clock);
            var changed = new AtomicBoolean();
            var source = watching(first, second).andThen(onLookup("resolved", () -> {
                if (changed.compareAndSet(false, true)) {
                    assertDoesNotThrow(() -> Files.writeString(second, "second=two"));
                    // Moving the clock waits for the scheduled check while the first validation is in flight.
                    advanceTo(FIRST_CHECK);
                }
                return "yes";
            }));
            var build = CompletableFuture.supplyAsync(
                    () -> builder(source).replaceTaskScheduler(c -> timer).build(LocalClient.newInstance()),
                    Thread::startVirtualThread);
            try (var app = build.get(5, TimeUnit.SECONDS)) {
                app.execute(f -> {
                    var initial = reloadMetrics();
                    assertEquals(2, initial.size());
                    assertEquals(Instant.EPOCH, initial.get(1).observedAt());
                    assertEquals(2, initial.get(2).appliedRevision());
                    initial.values().forEach(u -> assertEquals(FIRST_CHECK, u.appliedAt()));
                    advanceTo(FIRST_CHECK.plusSeconds(1));
                    assertFalse(writeAndRefresh(second, "elsewhere=gone"));
                    assertEquals(FIRST_CHECK.plusSeconds(1), reloadMetrics().get(2).observedAt());
                    assertEquals(FIRST_CHECK, reloadMetrics().get(2).appliedAt());
                    assertEquals("two-yes", getProperty("copy"));
                });
            }
        }

        @Test
        void registeringHandlersDoesNotWaitForAnExpiredFileCheck() throws Exception {
            var file = write("service", "before");
            // Let handler registration claim the expired task before a background poll or clock listener can.
            var timer = scheduler(Clock.offset(clock, Duration.ofMillis(1)));
            var pause = new Pause();
            class Handler {
                @HandleCommand void accept(String value) {}
            }
            try (var pool = Executors.newVirtualThreadPerTaskExecutor();
                 var app = builder(source("")).replaceTaskScheduler(c -> timer).build(LocalClient.newInstance())) {
                app.watchFile(file, change -> {
                    if (change instanceof FileWatcher.FileRefreshed f
                        && "after".equals(new String(f.contents(), UTF_8))) {
                        pause.block();
                    }
                });
                Files.writeString(file, "after");
                advanceTo(FIRST_CHECK);
                var registered = pool.submit(() -> app.registerHandlers(new Handler()));
                pause.whileBlocked(() -> {
                    registered.get(5, TimeUnit.SECONDS).cancel();
                    pool.submit(() -> app.close(true)).get(5, TimeUnit.SECONDS);
                });
            }
        }
    }

    private static PropertySource allowTemplates(PropertySource source) {
        var key = FluxzeroAdditionalPropertiesSource.CONFIG_FAIL_ON_UNRESOLVED_PLACEHOLDERS_PROPERTY;
        return source.andThen(new SimplePropertySource(Map.of(key, "false")));
    }

    private static PropertySource onLookup(String key, Supplier<String> value) {
        return name -> name.equals(key) ? value.get() : null;
    }

    private static class Pause {
        private final CompletableFuture<Void> entered = new CompletableFuture<>(), release = new CompletableFuture<>();

        void block() {
            entered.complete(null);
            release.join();
        }

        void whileBlocked(ThrowingRunnable task) throws Exception {
            try {
                entered.get(5, TimeUnit.SECONDS);
                task.run();
            } finally {
                release.complete(null);
            }
        }
    }

    private void withProperties(PropertySource source, ThrowingConsumer<Fluxzero> test) {
        try (var app = start(source)) {
            app.execute(test);
        }
    }

    static boolean writeAndRefresh(Path file, String content) throws IOException {
        Files.writeString(file, content);
        return refresh();
    }

    private Path write(String name, String content) throws IOException {
        return Files.writeString(root.resolve(name), content);
    }

    static PropertySource watching(Path... paths) {
        var locations = new StringJoiner(",");
        for (var path : paths) {
            locations.add("watch:" + path);
        }
        return source(locations.toString());
    }

    private static PropertySource source(String locations) {
        return new SimplePropertySource(Map.of("fluxzero.config.locations", locations,
                                               CONFIG_WATCH_MODE_PROPERTY, "FILE",
                                               CONFIG_REFRESH_INTERVAL_PROPERTY, CHECK_INTERVAL.toString()));
    }

    static FluxzeroBuilder builder(PropertySource source) {
        return DefaultFluxzero.builder().disableShutdownHook().disableKeepalive().disableAutomaticTracking()
                .disableApplicationLifecycleMetrics().makeApplicationInstance(false).replacePropertySource(i -> source);
    }

    private Fluxzero start(PropertySource source) {
        return builder(source).build(LocalClient.newInstance());
    }
}
