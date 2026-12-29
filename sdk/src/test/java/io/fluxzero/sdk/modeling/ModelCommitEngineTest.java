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
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.tracking.handling.Association;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import jakarta.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ModelCommitEngineTest {

    private final MutationPlan.Compiler compiler =
            new MutationPlan.Compiler(List.of(new PayloadParameterResolver()));

    @Test
    void explicitNoArgumentDeleteStagesLogicalDelete() {
        DeleteOrderWithoutState command = new DeleteOrderWithoutState(new OrderId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(DeleteOrderWithoutState.class).handlerMethods();
        Entity<Order> order = entity(command.orderId(), new Order(command.orderId(), "pending"));
        CommitAttempt begin = context(command, handlers, order);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(1, result.size());
        assertNull(result.getFirst().after());
        assertNull(resultingState(begin, result).resolve(Order.class, null).get());
    }

    @Test
    void rebaseAndReplayUseTheSamePayloadThenModelComposition() {
        PhasedOrderId id = new PhasedOrderId("repeat");
        PhasedOrderCommand command = new PhasedOrderCommand(
                id, "normalized", new ArrayList<>());
        List<EntityMetadata.HandlerMethod> handlers = phasedHandlers();
        Entity<PhasedOrder> initial = entity(
                id, new PhasedOrder(id, "initial"));
        CommitAttempt applied = evaluate(
                message(command), phasedResolver(
                        handlers, 123, Map.of(id.toString(), initial)));

        Entity<PhasedOrder> concurrent = entity(
                id, new PhasedOrder(id, "concurrent"));
        CommitAttempt rebased = reapplySteps(
                applied.steps(), phasedResolver(
                        handlers, 124, Map.of(id.toString(), concurrent)));

        assertEquals(
                new PhasedOrder(id, "concurrent-payload-model"),
                finalValues(rebased).get(id.toString()));

        MutationPlan replayPlan = compiler.compileReplay(
                PhasedOrderCommand.class, PhasedOrder.class);
        CommitAttempt replayContext = context(
                command, replayPlan.reducer().methods(), initial);
        assertEquals(
                new PhasedOrder(id, "initial-payload-model"),
                ModelReducer.replay(
                        replayPlan, message(command), replayContext, id.toString()));
    }

    @Test
    void failureRollsBackAllStagedWritesInMemory() {
        FailingMultiWrite command = new FailingMultiWrite(
                new OrderId("1"), new InventoryId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(FailingMultiWrite.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        Entity<Inventory> inventory = entity(
                command.inventoryId(), new Inventory(command.inventoryId(), 5));
        CommitAttempt begin = context(command, handlers, order, inventory);

        assertThrows(
                MockFailure.class,
                () -> evaluate(message(command), begin, handlers));

        assertEquals(new Order(command.orderId(), "pending"), begin.resolve(Order.class, null).get());
        assertEquals(new Inventory(command.inventoryId(), 5, null),
                     begin.resolve(Inventory.class, null).get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inheritedTransferCanWriteTheSelectedAccount(boolean legacyDescriptor) {
        var cmd = new RoutedTransfer("op", new AccountId("source"), new AccountId("dest"));
        var handlers = EntityMetadata.of(TransferOperator.class).handlerMethods();
        var resolution = MutationPlan.compile(cmd.getClass(), handlers).resolve(cmd);
        assertEquals(1, resolution.deferredWrites().size());
        if (legacyDescriptor) {
            var target = resolution.deferredWrites().getFirst();
            var legacy = new MutationPlan.DeferredWriteTarget(target.modelType(), target.candidateModelIds(),
                                                               handlers.getFirst().executable().toGenericString());
            resolution = new MutationPlan.Resolution(resolution.models(), List.of(legacy),
                                                     resolution.ancestorDependencies(), resolution.references());
        }
        var begin = CommitAttempt.create(101, resolution, Map.of(
                "op", entity("op", new TransferOperator("op")),
                cmd.sourceId().toString(), entity(cmd.sourceId(), new Account(cmd.sourceId(), 10)),
                cmd.destinationId().toString(), entity(cmd.destinationId(), new Account(cmd.destinationId(), 20))));
        var result = evaluate(message(cmd), begin, handlers);
        assertEquals(List.of(new Account(cmd.destinationId(), 30)),
                     result.stream().map(Change::after).toList());
    }

    @Test
    void rejectsReturnedIdentityOutsideResolvedTargets() {
        ReturnOtherOrder command = new ReturnOtherOrder(new OrderId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(ReturnOtherOrder.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        CommitAttempt begin = context(command, handlers, order);

        assertTrue(assertThrows(
                IllegalStateException.class,
                () -> evaluate(message(command), begin, handlers))
                           .getMessage().contains("not a resolved write target"));
    }

    @Test
    void failureInALaterSubstepRollsBackTheCompleteCommitEvaluation() {
        InventoryId id = new InventoryId("one");
        BulkMixedUpdate command = new BulkMixedUpdate(List.of(
                new AdjustInventory(id, 1),
                new FailingInventoryUpdate(id)));
        Entity<Inventory> storedInventory =
                entity(id, new Inventory(id, 5));
        Map<String, Entity<?>> stored = Map.of(id.toString(), storedInventory);
        DeserializingMessage message = message(command);

        assertThrows(
                MockFailure.class,
                () -> evaluate(
                        message,
                        (substep, requestedStateIndex, stagedValues) ->
                                resolveSubstep(substep, 89, stored)));

        assertEquals(new Inventory(id, 5), storedInventory.get());
        assertTrue(message.getContext(CommitAttempt.class)
                           .orElseThrow().modelIds().isEmpty());
    }

    @Test
    void retainedInterceptorInputIsPublishedBeforeItsReplacementAndSurvivesARebase() {
        InventoryId id = new InventoryId("one");
        ModelReducer.SubstepResolver resolver = (substep, requestedStateIndex, stagedValues) ->
                resolveSubstep(substep, 91, Map.of(id.toString(), entity(id, new Inventory(id, 5))));

        CommitAttempt result = evaluate(message(new RequestAdjustment(id, 2)), resolver);

        assertEquals(2, result.steps().size());
        CommitAttempt.Step retained = result.steps().getFirst();
        assertEquals(new RequestAdjustment(id, 2), retained.message().getPayload());
        assertEquals(1, retained.changes().size());
        Change publication = retained.changes().getFirst();
        assertEquals(id.toString(), publication.modelId());
        assertTrue(publication.active() && publication.publishEvent());
        assertTrue(!publication.storeEvent() && !publication.updateState());
        assertEquals(new Inventory(id, 5), publication.before());
        assertEquals(new Inventory(id, 5), publication.after());
        assertEquals(AdjustInventory.class, result.steps().getLast().message().getPayloadClass());
        Change stored = result.steps().getLast().changes().getFirst();
        assertTrue(stored.storeEvent() && stored.publishEvent() && stored.updateState());
        assertEquals(stored.beforeSequenceNumber(), publication.beforeSequenceNumber());
        assertEquals(new Inventory(id, 7), finalValues(result).get(id.toString()));

        CommitAttempt rebased = reapplySteps(result.steps(), (substep, requestedStateIndex, stagedValues) ->
                resolveSubstep(substep, 92, Map.of(id.toString(), entity(id, new Inventory(id, 9)))));

        assertEquals(2, rebased.steps().size());
        assertEquals(new Inventory(id, 11), finalValues(rebased).get(id.toString()));
        CommitAttempt.Step rebasedRetained = rebased.steps().getFirst();
        assertEquals(new RequestAdjustment(id, 2), rebasedRetained.message().getPayload());
        Change rebasedPublication = rebasedRetained.changes().getFirst();
        assertTrue(rebasedPublication.active() && rebasedPublication.publishEvent());
        assertTrue(!rebasedPublication.storeEvent() && !rebasedPublication.updateState());
        assertEquals(new Inventory(id, 9), rebasedPublication.after());
        assertEquals(AdjustInventory.class, rebased.steps().getLast().message().getPayloadClass());
    }

    @Test
    void interceptorMayStageGraphUpdateAndReplayItAgainstAConflictBoundary() {
        OrderId orderId = new OrderId("graph-update");
        InventoryId inventoryId = new InventoryId("graph-update");
        Entity<Order> order = entity(orderId, new Order(orderId, "pending"));
        Entity<Inventory> inventory = entity(
                inventoryId, new Inventory(inventoryId, 5));
        Graph<Inventory> inventoryGraph = Graphs.lazy(
                inventory, 77L, mock(ModelRepository.class));
        AdjustInventoryGraph command = new AdjustInventoryGraph(
                orderId, inventoryGraph, 2);
        CommitAttempt result = evaluate(
                message(command), graphResolver(
                        77L, Map.of(orderId.toString(), order,
                                    inventoryId.toString(), inventory)));

        assertEquals(7, ((Inventory) finalValues(result)
                .get(inventoryId.toString())).available());
        Change graphTransition = result.steps().getLast().changes().stream()
                .filter(transition -> transition.modelId()
                        .equals(inventoryId.toString()))
                .findFirst().orElseThrow();
        assertNotNull(graphTransition.directReplay());

        Entity<Inventory> concurrent = entity(
                inventoryId, new Inventory(inventoryId, 9));
        CommitAttempt rebased = reapplySteps(
                result.steps(),
                graphResolver(
                        88L, Map.of(orderId.toString(), order,
                                    inventoryId.toString(), concurrent)));

        assertEquals(11, ((Inventory) finalValues(rebased)
                .get(inventoryId.toString())).available());
        assertEquals(2, rebased.steps().size());
    }

    @Test
    void combinesRepeatedGraphUpdatesToOneModelInTheSameCommitSubstep() {
        OrderId orderId = new OrderId("repeated-graph-update");
        InventoryId inventoryId = new InventoryId("repeated-graph-update");
        Entity<Order> order = entity(orderId, new Order(orderId, "pending"));
        Entity<Inventory> inventory = entity(
                inventoryId, new Inventory(inventoryId, 5));
        Graph<Inventory> first = Graphs.lazy(
                inventory, 77L, mock(ModelRepository.class));
        Graph<Inventory> second = Graphs.lazy(
                inventory, 77L, mock(ModelRepository.class));
        AdjustInventoryGraphs command = new AdjustInventoryGraphs(
                orderId, first, second);
        CommitAttempt result = evaluate(
                message(command), graphResolver(
                        77L, Map.of(orderId.toString(), order,
                                    inventoryId.toString(), inventory)));

        assertEquals(8, ((Inventory) finalValues(result)
                .get(inventoryId.toString())).available());
        assertEquals(2, result.steps().size());
        assertEquals(1, result.steps().getLast().changes().size());
        Change combined =
                result.steps().getLast().changes().getFirst();
        assertEquals(new Inventory(inventoryId, 5), combined.before());
        assertEquals(new Inventory(inventoryId, 8), combined.after());

        Entity<Inventory> concurrent = entity(
                inventoryId, new Inventory(inventoryId, 9));
        CommitAttempt rebased = reapplySteps(
                result.steps(),
                graphResolver(
                        88L, Map.of(orderId.toString(), order,
                                    inventoryId.toString(), concurrent)));

        assertEquals(12, ((Inventory) finalValues(rebased)
                .get(inventoryId.toString())).available());
        assertEquals(1, rebased.steps().getLast().changes().size());
    }

    @Test
    void runsBeforeAssertionsByPriorityAndAfterAssertionsAgainstResultingState() {
        OrderId id = new OrderId("assert");
        List<String> observations = new ArrayList<>();
        AssertedOrderUpdate command = new AssertedOrderUpdate(id, observations);
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(AssertedOrderUpdate.class).handlerMethods();
        CommitAttempt begin = context(
                command, handlers, entity(id, new Order(id, "pending")));

        List<Change> result =
                evaluate(message(command), begin, handlers);

        assertEquals(
                List.of("before-high-pending", "before-low-pending", "after-updated"),
                observations);
        assertEquals(new Order(id, "updated"),
                     resultingState(begin, result).resolve(Order.class, null).get());
    }

    private List<Change> evaluate(
            DeserializingMessage message,
            CommitAttempt context,
            Collection<EntityMetadata.HandlerMethod> handlers) {
        return new ModelReducer(
                compiler.compileHandlers(handlers), null)
                .apply(message, context, true, true);
    }

    private List<Change> evaluate(
            DeserializingMessage message,
            CommitAttempt context,
            Collection<EntityMetadata.HandlerMethod> handlers,
            MutationPlan.DirectSingleTargetApply directApply) {
        return new ModelReducer(
                compiler.compileHandlers(handlers), directApply)
                .apply(message, context, true, true);
    }

    private CommitAttempt evaluate(
            DeserializingMessage message,
            ModelReducer.SubstepResolver resolver) {
        CommitAttempt attempt = ModelReducer.apply(new CommitAttempt(), List.of(message), resolver);
        // Match the pipeline's operation-completion phase; assertions below retain their exact expectations.
        ModelReducer.assertResults(attempt, compiler);
        return attempt;
    }

    private CommitAttempt reapplySteps(
            List<CommitAttempt.Step> steps,
            ModelReducer.SubstepResolver resolver) {
        return ModelReducer.reapplySteps(new CommitAttempt(), steps, resolver);
    }

    private ModelReducer.ResolvedSubstep resolveSubstep(
            DeserializingMessage message,
            long stateIndex,
            Map<String, Entity<?>> stored) {
        Object payload = message.getPayload();
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(payload.getClass()).handlerMethods();
        MutationPlan.Resolution resolution =
                MutationPlan.compile(payload.getClass(), handlers)
                        .resolve(payload);
        Map<String, Entity<?>> loaded = new LinkedHashMap<>();
        for (MutationPlan.ResolvedModel target : resolution.models()) {
            Entity<?> entity = stored.get(target.modelId());
            if (entity == null) {
                throw new IllegalArgumentException("Missing fixture model " + target.modelId());
            }
            loaded.put(target.modelId(), entity);
        }
        return new ModelReducer.ResolvedSubstep(
                CommitAttempt.create(stateIndex, resolution, loaded),
                new ModelReducer(
                        compiler.compileHandlers(handlers), null));
    }

    private ModelReducer.SubstepResolver phasedResolver(
            List<EntityMetadata.HandlerMethod> handlers,
            long stateIndex,
            Map<String, Entity<?>> stored) {
        return (substep, requestedStateIndex, stagedValues) -> {
            MutationPlan.Resolution resolution = MutationPlan.compile(
                    substep.getPayloadClass(), handlers).resolve(substep);
            Map<String, Entity<?>> loaded = new LinkedHashMap<>();
            resolution.models().forEach(target -> loaded.put(
                    target.modelId(), stored.get(target.modelId())));
            return new ModelReducer.ResolvedSubstep(
                    CommitAttempt.create(
                            requestedStateIndex == null
                                    ? stateIndex : requestedStateIndex,
                            resolution, loaded),
                    new ModelReducer(
                            compiler.compileHandlers(handlers), null));
        };
    }

    private static List<EntityMetadata.HandlerMethod> phasedHandlers() {
        List<EntityMetadata.HandlerMethod> result = new ArrayList<>();
        result.addAll(EntityMetadata.of(PhasedOrderCommand.class).handlerMethods());
        result.addAll(EntityMetadata.of(PhasedOrder.class).handlerMethods());
        return List.copyOf(result);
    }

    private ModelReducer.SubstepResolver graphResolver(
            long stateIndex,
            Map<String, Entity<?>> stored) {
        return new ModelReducer.SubstepResolver() {
            @Override
            public ModelReducer.ResolvedSubstep resolve(
                    DeserializingMessage substep,
                    Long requestedStateIndex,
                    Map<String, Entity<?>> staged) {
                return resolveSubstep(
                        substep,
                        requestedStateIndex == null
                                ? stateIndex : requestedStateIndex,
                        stored);
            }

            @Override
            public ModelReducer.ResolvedSubstep resolveGraph(
                    String modelId,
                    Class<?> modelType,
                    Long requestedStateIndex,
                    Map<String, Entity<?>> staged) {
                MutationPlan.Resolution resolution =
                        new MutationPlan.Resolution(
                                List.of(new MutationPlan.ResolvedModel(
                                        modelId, modelType,
                                        MutationPlan.Access.READ_WRITE,
                                        List.of())),
                                List.of());
                return new ModelReducer.ResolvedSubstep(
                        CommitAttempt.create(
                                requestedStateIndex == null
                                        ? stateIndex : requestedStateIndex,
                                resolution,
                                Map.of(modelId, stored.get(modelId))),
                        ModelReducer.EMPTY);
            }
        };
    }

    private static CommitAttempt context(
            Object command,
            Collection<EntityMetadata.HandlerMethod> handlers,
            Entity<?>... entities) {
        MutationPlan.Resolution resolution =
                MutationPlan.compile(command.getClass(), handlers)
                        .resolve(command);
        Map<String, Entity<?>> loaded = new LinkedHashMap<>();
        for (Entity<?> entity : entities) {
            loaded.put(entity.id().toString(), entity);
        }
        return CommitAttempt.create(101, resolution, loaded);
    }

    private static CommitAttempt resultingState(
            CommitAttempt begin,
            List<Change> transitions) {
        return begin.withValues(finalValues(transitions));
    }

    private static Map<String, Object> finalValues(CommitAttempt attempt) {
        return finalValues(attempt.transitions());
    }

    private static Map<String, Object> finalValues(List<Change> transitions) {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        transitions.forEach(
                transition -> values.put(transition.modelId(), transition.after()));
        return values;
    }

    private static DeserializingMessage message(Object command) {
        return new DeserializingMessage(new Message(command), MessageType.EVENT, null);
    }

    @SuppressWarnings("unchecked")
    private static <T> Entity<T> entity(Object id, T value) {
        Class<T> type = value == null
                ? (Class<T>) ((Id<?>) id).getType() : (Class<T>) value.getClass();
        return ImmutableEntity.<T>builder().id(id).type(type).value(value).build();
    }

    @Model(searchable = false)
    private record Order(@EntityId OrderId orderId, String status) {
    }

    private static class OrderId extends Id<Order> {
        private OrderId(String id) {
            super(id, "order-");
        }
    }

    @Model(searchable = false)
    private record Inventory(
            @EntityId InventoryId inventoryId, int available, String observation) {
        private Inventory(InventoryId inventoryId, int available) {
            this(inventoryId, available, null);
        }
    }

    private static class InventoryId extends Id<Inventory> {
        private InventoryId(String id) {
            super(id, "inventory-");
        }
    }

    private record DeleteOrderWithoutState(OrderId orderId) {
        @Apply
        Order delete() {
            return null;
        }
    }

    private record FailingMultiWrite(OrderId orderId, InventoryId inventoryId) {
        @Apply
        Order alpha(Order order) {
            return new Order(order.orderId(), "changed");
        }

        @Apply
        Inventory bravo(Inventory inventory) {
            throw new MockFailure();
        }
    }

    @Model(searchable = false)
    private record Account(@EntityId AccountId accountId, int balance) {
    }

    private static class AccountId extends Id<Account> {
        private AccountId(String id) {
            super(id, "account-");
        }
    }

    private record RoutedTransfer(String operatorId, AccountId sourceId, AccountId destinationId) {}

    private interface TransferAmounts {
        @Apply
        default Account move(RoutedTransfer command,
                             @Association("sourceId") Account source,
                             @Association("destinationId") Account destination) {
            return new Account(destination.accountId(), source.balance() + destination.balance());
        }
    }

    @Model(searchable = false)
    private record TransferOperator(@EntityId String operatorId) implements TransferAmounts {}

    private record ReturnOtherOrder(OrderId orderId) {
        @Apply
        Order apply(Order order) {
            return new Order(new OrderId("other"), order.status());
        }
    }

    private record BulkMixedUpdate(List<Object> updates) {
        @InterceptApply
        List<Object> expand() {
            return updates;
        }
    }

    private record AdjustInventory(InventoryId inventoryId, int delta) {
        @Apply
        Inventory adjust(Inventory inventory) {
            return new Inventory(
                    inventory.inventoryId(), inventory.available() + delta);
        }
    }

    private record FailingInventoryUpdate(InventoryId inventoryId) {
        @Apply
        Inventory fail(Inventory inventory) {
            throw new MockFailure();
        }
    }

    private record RequestAdjustment(InventoryId inventoryId, int delta) {
        @InterceptApply(input = io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput.PUBLISH)
        AdjustInventory toUpdate() {
            return new AdjustInventory(inventoryId, delta);
        }
    }

    private record AdjustInventoryGraph(
            OrderId orderId,
            Graph<Inventory> inventory,
            int delta) {
        @InterceptApply
        List<?> expand() {
            return List.of(this, inventory.update(value -> new Inventory(
                    value.inventoryId(), value.available() + delta)));
        }

        @Apply
        Order retain(Order order) {
            return order;
        }
    }

    private record AdjustInventoryGraphs(
            OrderId orderId,
            Graph<Inventory> first,
            Graph<Inventory> second) {
        @InterceptApply
        List<?> expand() {
            return List.of(
                    this,
                    first.update(value -> new Inventory(
                            value.inventoryId(), value.available() + 1)),
                    second.update(value -> new Inventory(
                            value.inventoryId(), value.available() + 2)));
        }

        @Apply
        Order retain(Order order) {
            return order;
        }
    }

    private record AssertedOrderUpdate(OrderId orderId, List<String> observations) {
        @AssertLegal(priority = 100)
        void beforeHigh(Order order) {
            observations.add("before-high-" + order.status());
        }

        @AssertLegal(priority = -100)
        void beforeLow(Order order) {
            observations.add("before-low-" + order.status());
        }

        @Apply
        Order apply(Order order) {
            return new Order(order.orderId(), "updated");
        }

        @AssertLegal(afterHandler = true)
        void after(Order order) {
            observations.add("after-" + order.status());
        }
    }

    @Model(searchable = false)
    private record ReceiverOrder(
            @EntityId ReceiverOrderId receiverOrderId, String name) {
        @InterceptApply
        RenameReceiverOrder intercept(RenameReceiverOrder update) {
            update.observations().add("intercept-" + name);
            return update;
        }

        @AssertLegal
        void assertRename(RenameReceiverOrder update) {
            update.observations().add("assert-" + name);
        }

        @Apply
        ReceiverOrder rename(RenameReceiverOrder update) {
            update.observations().add("apply-" + name);
            return new ReceiverOrder(receiverOrderId, update.name());
        }
    }

    private static class ReceiverOrderId extends Id<ReceiverOrder> {
        private ReceiverOrderId(String id) {
            super(id, "receiver-order-");
        }
    }

    private record RenameReceiverOrder(
            ReceiverOrderId receiverOrderId, String name, List<String> observations) {
    }

    @Model(searchable = false)
    private record PhasedOrder(
            @EntityId PhasedOrderId phasedOrderId,
            String value) {

        @InterceptApply
        PhasedOrderCommand intercept(PhasedOrderCommand command) {
            command.observations().add(
                    "model-intercept-" + command.phase());
            return command.withPhase(command.phase() + "-model");
        }

        @AssertLegal(priority = 100)
        void before(PhasedOrderCommand command) {
            command.observations().add(
                    "model-before-" + value + "-" + command.phase());
        }

        @Apply
        PhasedOrder apply(PhasedOrderCommand command) {
            command.observations().add(
                    "model-apply-" + value + "-" + command.phase());
            return new PhasedOrder(phasedOrderId, value + "-model");
        }

        @AssertLegal(afterHandler = true, priority = 100)
        void after(PhasedOrderCommand command) {
            command.observations().add(
                    "model-after-" + value + "-" + command.phase());
        }
    }

    private static class PhasedOrderId extends Id<PhasedOrder> {
        private PhasedOrderId(String id) {
            super(id, "phased-order-");
        }
    }

    private record PhasedOrderCommand(
            PhasedOrderId phasedOrderId,
            String phase,
            List<String> observations) {

        @InterceptApply
        PhasedOrderCommand intercept() {
            observations.add("payload-intercept-" + phase);
            return withPhase("payload");
        }

        @AssertLegal(priority = -100)
        void before(@Nullable PhasedOrder order) {
            observations.add("payload-before-"
                             + (order == null ? "empty" : order.value())
                             + "-" + phase);
        }

        @Apply(publicationStrategy = EventPublicationStrategy.STORE_ONLY)
        PhasedOrder apply(@Nullable PhasedOrder order) {
            observations.add("payload-apply-"
                             + (order == null ? "empty" : order.value())
                             + "-" + phase);
            return new PhasedOrder(
                    phasedOrderId,
                    order == null
                            ? "created-payload" : order.value() + "-payload");
        }

        @AssertLegal(afterHandler = true, priority = -100)
        void after(PhasedOrder order) {
            observations.add("payload-after-" + order.value() + "-" + phase);
        }

        PhasedOrderCommand withPhase(String value) {
            return new PhasedOrderCommand(
                    phasedOrderId, value, observations);
        }
    }

    @Model(searchable = false)
    private record PhaseLeft(
            @EntityId PhaseLeftId phaseLeftId,
            String value) {
        @Apply
        PhaseLeft finish(PhasePairCommand command, PhaseRight right) {
            return new PhaseLeft(
                    phaseLeftId, value + "|saw-" + right.value());
        }
    }

    private static class PhaseLeftId extends Id<PhaseLeft> {
        private PhaseLeftId(String id) {
            super(id, "phase-left-");
        }
    }

    @Model(searchable = false)
    private record PhaseRight(
            @EntityId PhaseRightId phaseRightId,
            String value) {
        @Apply
        PhaseRight finish(PhasePairCommand command, PhaseLeft left) {
            return new PhaseRight(
                    phaseRightId, value + "|saw-" + left.value());
        }
    }

    private static class PhaseRightId extends Id<PhaseRight> {
        private PhaseRightId(String id) {
            super(id, "phase-right-");
        }
    }

    private record PhasePairCommand(
            PhaseLeftId phaseLeftId,
            PhaseRightId phaseRightId) {
        @Apply
        PhaseLeft createLeft() {
            return new PhaseLeft(phaseLeftId, "left-payload");
        }

        @Apply
        PhaseRight createRight() {
            return new PhaseRight(phaseRightId, "right-payload");
        }
    }

    @Model(searchable = false)
    private record StaticPhaseModel(
            @EntityId StaticPhaseModelId staticPhaseModelId,
            String value) {
        @Apply
        static StaticPhaseModel create(StaticPhaseCommand command) {
            return new StaticPhaseModel(
                    command.staticPhaseModelId(), "static-model");
        }
    }

    private static class StaticPhaseModelId extends Id<StaticPhaseModel> {
        private StaticPhaseModelId(String id) {
            super(id, "static-phase-");
        }
    }

    private record StaticPhaseCommand(
            StaticPhaseModelId staticPhaseModelId) {
        @Apply
        StaticPhaseModel create() {
            return new StaticPhaseModel(
                    staticPhaseModelId, "payload");
        }
    }

    @Model(searchable = false)
    private record DeletedPhaseModel(
            @EntityId DeletedPhaseModelId deletedPhaseModelId,
            String value) {
        @Apply
        DeletedPhaseModel shouldNotRun(DeletePhaseModel command) {
            throw new AssertionError("Model instance apply ran after deletion");
        }
    }

    private static class DeletedPhaseModelId extends Id<DeletedPhaseModel> {
        private DeletedPhaseModelId(String id) {
            super(id, "deleted-phase-");
        }
    }

    private record DeletePhaseModel(
            DeletedPhaseModelId deletedPhaseModelId) {
        @Apply
        DeletedPhaseModel delete(DeletedPhaseModel current) {
            return null;
        }
    }

    @Model(searchable = false)
    private record FailingPhaseModel(
            @EntityId FailingPhaseModelId failingPhaseModelId,
            String value) {
        @Apply
        FailingPhaseModel fail(FailInModelPhase command) {
            throw new MockFailure();
        }
    }

    private static class FailingPhaseModelId extends Id<FailingPhaseModel> {
        private FailingPhaseModelId(String id) {
            super(id, "failing-phase-");
        }
    }

    private record FailInModelPhase(
            FailingPhaseModelId failingPhaseModelId) {
        @Apply
        FailingPhaseModel apply(FailingPhaseModel current) {
            return new FailingPhaseModel(
                    failingPhaseModelId, "payload-staged");
        }
    }

    @Model(searchable = false)
    private record FastOrder(
            @EntityId FastOrderId fastOrderId,
            String name) {
        @Apply
        FastOrder rename(RenameFastOrder command) {
            if ("reject".equals(command.name())) { throw new MockFailure(); }
            return new FastOrder(fastOrderId, command.name());
        }
    }

    private static class FastOrderId extends Id<FastOrder> {
        private FastOrderId(String id) {
            super(id, "fast-order-");
        }
    }

    private record RenameFastOrder(
            FastOrderId fastOrderId,
            String name) {
    }

    private static class MockFailure extends RuntimeException {
    }
}
