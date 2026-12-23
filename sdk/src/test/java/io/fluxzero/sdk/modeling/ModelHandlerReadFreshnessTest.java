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
package io.fluxzero.sdk.modeling;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.modeling.ModelConflictPolicy;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.Consumer;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Handler code that waits for another message sees what that message committed: only actions, whose commit validates
 * their reads, may start from state that the handler read earlier.
 */
@Timeout(20)
class ModelHandlerReadFreshnessTest {
    private static final BlockingQueue<Integer> eventReads = new LinkedBlockingQueue<>();

    enum Read {
        MODEL { int value(String id, Class<? extends Valued> type) { return Fluxzero.loadModel(id, type).get().value(); } },
        MODELS {
            int value(String id, Class<? extends Valued> type) {
                return Fluxzero.get().modelRepository().loadAll(List.of(id), type).getFirst().get().value();
            }
        },
        GRAPH { int value(String id, Class<? extends Valued> type) { return Fluxzero.loadGraph(id, type).get().value(); } },
        CURRENT_GRAPH {
            int value(String id, Class<? extends Valued> type) { return Fluxzero.loadCurrentGraph(id, type).get().value(); }
        };

        abstract int value(String id, Class<? extends Valued> type);
    }

    @ParameterizedTest
    @EnumSource(Read.class)
    void trackedHandlerSeesTheResultOfTheCommandItWaitedFor(Read read) {
        try (Fluxzero app = application(ModelConflictPolicy.RETRY)) {
            app.registerHandlers(new RereadHandler(), new TrackedWriter());
            store(app, 1);
            assertEquals(2, app.commandGateway().<Integer>sendAndWait(new Reread(read, false)));
            store(app, 1);
            assertEquals(2, app.commandGateway().<Integer>sendAndWait(new Reread(read, true)));
        }
    }

    @ParameterizedTest
    @EnumSource(Read.class)
    void localHandlerSeesTheResultOfTheCommandItWaitedFor(Read read) {
        try (Fluxzero app = application(ModelConflictPolicy.RETRY)) {
            app.registerHandlers(new LocalRereadHandler(), new LocalWriter());
            store(app, 1);
            assertEquals(2, app.<Integer>apply(fc -> Fluxzero.sendCommandAndWait(new Reread(read, false))).intValue());
            store(app, 1);
            assertEquals(2, app.<Integer>apply(fc -> Fluxzero.sendCommandAndWait(new Reread(read, true))).intValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eventHandlerKeepsItsBoundaryWhileACurrentGraphFollowsLaterCommits(boolean cached) throws Exception {
        try (Fluxzero app = application(ModelConflictPolicy.RETRY)) {
            app.registerHandlers(new EventReader(), new TrackedWriter());
            store(app, 1);
            eventReads.clear();
            app.apply(fc -> { Fluxzero.publishEvent(new Reread(Read.MODEL, cached)); return null; });
            assertEquals(1, eventReads.poll(10, TimeUnit.SECONDS), "An event handler reads at the boundary of its event");
            store(app, 1);
            app.apply(fc -> { Fluxzero.publishEvent(new Reread(Read.CURRENT_GRAPH, cached)); return null; });
            assertEquals(2, eventReads.poll(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"RETRY", "FAIL", "ACCEPT"})
    void actionAfterAnotherCommandBuildsOnItsResult(ModelConflictPolicy policy) {
        try (Fluxzero app = application(policy)) {
            app.registerHandlers(new AddAfterCommandHandler(), new TrackedWriter());
            for (boolean cached : new boolean[]{true, false}) {
                store(app, 1);
                assertEquals(12, app.commandGateway().<Integer>sendAndWait(new AddAfterCommand(cached)), "cached=" + cached);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"RETRY", "FAIL", "ACCEPT"})
    void secondActionBuildsOnTheCommandThatFollowedTheFirst(ModelConflictPolicy policy) {
        try (Fluxzero app = application(policy)) {
            app.registerHandlers(new TrackedWriter());
            store(app, 1);
            assertEquals(12, handle(app, () -> {
                Fluxzero.assertAndApply(new AddUncached("uncached", 5));
                Fluxzero.sendCommandAndWait(new Write(2));
                Fluxzero.assertAndApply(new AddUncached("uncached", 10));
                return Read.MODEL.value("uncached", Uncached.class);
            }));
        }
    }

    @Test
    void failPolicyOfAModelOrApplyIsNotTriggeredByAnEarlierRead() {
        try (Fluxzero app = application(ModelConflictPolicy.RETRY)) {
            app.registerHandlers(new TrackedWriter());
            for (Object action : List.of(new AddUncachedOrFail("uncached", 10), new AddStrict("strict", "uncached"),
                                         new ReadStrictInApply("uncached", "strict"))) {
                store(app, 1);
                app.apply(fc -> fc.executeModelCommit(Message.asMessage(new PutStrict("strict", 10))).join());
                assertEquals(12, handle(app, () -> {
                    assertEquals(1, Read.MODEL.value("uncached", Uncached.class));
                    assertEquals(10, Read.MODEL.value("strict", Strict.class));
                    Fluxzero.sendCommandAndWait(new Write(2));
                    Fluxzero.assertAndApply(action);
                    return action instanceof AddStrict ? Read.MODEL.value("strict", Strict.class)
                            : Read.MODEL.value("uncached", Uncached.class);
                }), action.getClass().getSimpleName());
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ModelConflictPolicy.class, names = {"RETRY", "FAIL", "ACCEPT"})
    void checkBeforeACommandDoesNotBlockLaterActions(ModelConflictPolicy policy) {
        try (Fluxzero app = application(policy)) {
            app.registerHandlers(new TrackedWriter());
            store(app, 1);
            assertEquals(12, handle(app, () -> {
                Fluxzero.assertLegal(new CreateReceipt("receipt"));
                Fluxzero.assertLegal(new RequireBelow("uncached", 2));
                Fluxzero.sendCommandAndWait(new WriteReceipt("receipt"));
                Fluxzero.sendCommandAndWait(new Write(2));
                assertThrows(IllegalCommandException.class, () -> Fluxzero.assertLegal(new CreateReceipt("receipt")));
                assertThrows(IllegalCommandException.class, () -> Fluxzero.assertLegal(new RequireBelow("uncached", 2)));
                Fluxzero.assertAndApply(new AddUncached("uncached", 10));
                return Read.MODEL.value("uncached", Uncached.class);
            }));
        }
    }

    private static int handle(Fluxzero app, Supplier<Integer> handler) {
        return app.<Integer>apply(fc -> new DeserializingMessage(
                Message.asMessage("handler"), MessageType.COMMAND, fc.serializer()).apply(message -> handler.get()));
    }

    private static Fluxzero application(ModelConflictPolicy policy) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook()
                .configureModelConflictHandling(policy, ModelConflictResolver.retryIfAllowed(),
                                                policy == ModelConflictPolicy.FAIL ? 0 : 10)
                .build(new LocalClient(Duration.ofMinutes(10)) {});
    }

    private static void store(Fluxzero app, int value) {
        app.apply(fc -> fc.executeModelCommit(Message.asMessage(new PutBoth("cached", "uncached", value))).join());
    }

    private static int reread(Reread request) {
        String id = request.cached() ? "cached" : "uncached";
        Class<? extends Valued> type = request.cached() ? Cached.class : Uncached.class;
        assertEquals(1, request.read().value(id, type));
        Fluxzero.sendCommandAndWait(new Write(2));
        return request.read().value(id, type);
    }

    record Reread(Read read, boolean cached) {}
    record AddAfterCommand(boolean cached) {}
    record Write(int value) {}
    record WriteReceipt(String id) {}

    @Consumer(name = "reread") static class RereadHandler {
        @HandleCommand int handle(Reread request) { return reread(request); }
    }
    @LocalHandler static class LocalRereadHandler {
        @HandleCommand int handle(Reread request) { return reread(request); }
    }
    @Consumer(name = "events") static class EventReader {
        @HandleEvent void handle(Reread request) { eventReads.add(reread(request)); }
    }
    @Consumer(name = "writer") static class TrackedWriter {
        @HandleCommand void handle(Write write) { Fluxzero.assertAndApply(new PutBoth("cached", "uncached", write.value())); }
        @HandleCommand void handle(WriteReceipt write) { Fluxzero.assertAndApply(new CreateReceipt(write.id())); }
    }
    @LocalHandler static class LocalWriter {
        @HandleCommand void handle(Write write) { Fluxzero.assertAndApply(new PutBoth("cached", "uncached", write.value())); }
    }
    @Consumer(name = "add") static class AddAfterCommandHandler {
        @HandleCommand int handle(AddAfterCommand request) {
            Read.MODEL.value(request.cached() ? "cached" : "uncached", request.cached() ? Cached.class : Uncached.class);
            Fluxzero.sendCommandAndWait(new Write(2));
            Fluxzero.assertAndApply(request.cached() ? new AddCached("cached", 10) : new AddUncached("uncached", 10));
            return request.cached() ? Fluxzero.loadModel("cached", Cached.class).get().value()
                    : Fluxzero.loadModel("uncached", Uncached.class).get().value();
        }
    }

    interface Valued { int value(); }
    @Model(searchable = false) record Cached(@EntityId String cachedId, int value) implements Valued {}
    @Model(searchable = false, cached = false) record Uncached(@EntityId String uncachedId, int value) implements Valued {}

    @Model(searchable = false, cached = false, conflictPolicy = ModelConflictPolicy.FAIL)
    record Strict(@EntityId String strictId, int value) implements Valued {}
    @Model(searchable = false) record Receipt(@EntityId String receiptId) {}

    record PutBoth(String cachedId, String uncachedId, int value) {
        @Apply Cached cached(@jakarta.annotation.Nullable Cached previous) { return new Cached(cachedId, value); }
        @Apply Uncached uncached(@jakarta.annotation.Nullable Uncached previous) { return new Uncached(uncachedId, value); }
    }
    record AddCached(String cachedId, int quantity) {
        @Apply Cached apply(Cached before) { return new Cached(cachedId, before.value() + quantity); }
    }
    record AddUncached(String uncachedId, int quantity) {
        @Apply Uncached apply(Uncached before) { return new Uncached(uncachedId, before.value() + quantity); }
    }
    record AddUncachedOrFail(String uncachedId, int quantity) {
        @Apply(conflictPolicy = ModelConflictPolicy.FAIL)
        Uncached apply(Uncached before) { return new Uncached(uncachedId, before.value() + quantity); }
    }
    record PutStrict(String strictId, int value) {
        @Apply Strict apply(@jakarta.annotation.Nullable Strict previous) { return new Strict(strictId, value); }
    }
    record AddStrict(String strictId, String uncachedId) {
        @Apply Strict apply(Strict before, Uncached added) { return new Strict(strictId, before.value() + added.value()); }
    }
    record ReadStrictInApply(String uncachedId, String strictModelId) {
        @Apply Uncached apply(Uncached before) {
            return new Uncached(uncachedId, before.value()
                                            + Fluxzero.loadGraph(strictModelId, Strict.class).get().value());
        }
    }
    record CreateReceipt(String receiptId) { @Apply Receipt apply() { return new Receipt(receiptId); } }
    record RequireBelow(String uncachedId, int limit) {
        @AssertLegal void check(Uncached current) {
            if (current.value() >= limit) { throw new IllegalCommandException("Too high"); }
        }
    }
}
