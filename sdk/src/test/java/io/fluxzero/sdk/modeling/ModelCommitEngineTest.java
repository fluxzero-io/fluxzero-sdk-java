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

import io.fluxzero.common.api.modeling.ModelConflictPolicy;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ModelCommitEngineTest {

    private final MutationPlan.Compiler compiler =
            new MutationPlan.Compiler(List.of(new PayloadParameterResolver()));

    @Test
    void acceptReadsOnlyApplyDependenciesWhileRetryRetainsAssertions() {
        OrderId orderId = new OrderId("read-scope");
        InventoryId inventoryId = new InventoryId("read-scope");
        Map<String, Entity<?>> stored = Map.of(
                orderId.toString(), entity(orderId, new Order(orderId, "pending")),
                inventoryId.toString(), entity(inventoryId, new Inventory(inventoryId, 5)));

        CommitAttempt result = evaluate(message(new AssertInventoryThenUpdate(orderId, inventoryId)),
                (substep, boundary, staged) -> resolveSubstep(substep, 77, stored));

        assertEquals(List.of(orderId.toString()), result.readModelIds(ModelConflictPolicy.ACCEPT));
        assertEquals(java.util.Set.of(orderId.toString(), inventoryId.toString()),
                     java.util.Set.copyOf(result.readModelIds(ModelConflictPolicy.RETRY)));
        assertEquals(result.readModelIds(), result.readModelIds(ModelConflictPolicy.FAIL));
    }

    @Test
    void acceptRetainsInjectedApplyDependencies() {
        OrderId orderId = new OrderId("apply-scope");
        InventoryId inventoryId = new InventoryId("apply-scope");
        Map<String, Entity<?>> stored = Map.of(
                orderId.toString(), entity(orderId, new Order(orderId, "pending")),
                inventoryId.toString(), entity(inventoryId, new Inventory(inventoryId, 5)));

        CommitAttempt result = evaluate(message(new ReserveOrder(orderId, inventoryId)),
                (substep, boundary, staged) -> resolveSubstep(substep, 77, stored));

        assertEquals(java.util.Set.of(orderId.toString(), inventoryId.toString()),
                     java.util.Set.copyOf(result.readModelIds(ModelConflictPolicy.ACCEPT)));
    }

    @Test
    void acceptExcludesReadsUsedOnlyToChooseTheOriginalInterceptedEvent() {
        OrderId orderId = new OrderId("interceptor-scope");
        InventoryId inventoryId = new InventoryId("interceptor-scope");
        Map<String, Entity<?>> stored = Map.of(
                orderId.toString(), entity(orderId, new Order(orderId, "pending")),
                inventoryId.toString(), entity(inventoryId, new Inventory(inventoryId, 5)));

        CommitAttempt result = evaluate(message(new InterceptInventoryThenUpdate(orderId, inventoryId)),
                (substep, boundary, staged) -> resolveSubstep(substep, 77, stored));

        assertEquals(List.of(orderId.toString()), result.readModelIds(ModelConflictPolicy.ACCEPT));
        assertEquals(java.util.Set.of(orderId.toString(), inventoryId.toString()),
                     java.util.Set.copyOf(result.readModelIds(ModelConflictPolicy.RETRY)));
    }

    @Test
    void evaluatesAllWritesAgainstSameBeginStateThenPublishesResultingState() {
        UpdateOrderAndInventory command = new UpdateOrderAndInventory(
                new OrderId("1"), new InventoryId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(UpdateOrderAndInventory.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        Entity<Inventory> inventory = entity(
                command.inventoryId(), new Inventory(command.inventoryId(), 5));
        CommitAttempt begin = context(command, handlers, order, inventory);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(2, result.size());
        assertEquals(new Order(command.orderId(), "saw-stock-5"),
                     resultingState(begin, result).resolve(Order.class, null).get());
        assertEquals(new Inventory(command.inventoryId(), 4, "saw-order-pending"),
                     resultingState(begin, result).resolve(Inventory.class, null).get());
        assertEquals(new Order(command.orderId(), "pending"), begin.resolve(Order.class, null).get());
        assertEquals(new Inventory(command.inventoryId(), 5, null),
                     begin.resolve(Inventory.class, null).get());
    }

    @Test
    void stagesOnlyReturnedModelsAndLeavesReadDependenciesUntouched() {
        ReserveOrder command = new ReserveOrder(new OrderId("1"), new InventoryId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(ReserveOrder.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        Entity<Inventory> inventory = entity(
                command.inventoryId(), new Inventory(command.inventoryId(), 5));
        CommitAttempt begin = context(command, handlers, order, inventory);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(List.of("order-1"),
                     result.stream()
                             .map(Change::modelId).toList());
        assertSame(inventory, resultingState(begin, result).resolve(Inventory.class, null));
    }

    @Test
    void nullReturnStagesLogicalDeleteAndRetainsBeginState() {
        DeleteOrder command = new DeleteOrder(new OrderId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(DeleteOrder.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        CommitAttempt begin = context(command, handlers, order);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(1, result.size());
        assertNull(result.getFirst().after());
        assertNull(resultingState(begin, result).resolve(Order.class, null).get());
        assertEquals(new Order(command.orderId(), "pending"), begin.resolve(Order.class, null).get());
    }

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
    void createsWriteOnlyTargetFromReturnedModel() {
        CreateOrder command = new CreateOrder(new OrderId("new"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(CreateOrder.class).handlerMethods();
        Entity<Order> empty = entity(command.orderId(), null);
        CommitAttempt begin = context(command, handlers, empty);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(new Order(command.orderId(), "created"),
                     resultingState(begin, result).resolve(Order.class, null).get());
        assertNull(result.getFirst().before());
    }

    @Test
    void createsAnOrderedCollectionOfModelsInOneSubstep() {
        CreateOrders command = new CreateOrders(List.of(
                new OrderId("first"), new OrderId("second")));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(CreateOrders.class).handlerMethods();
        CommitAttempt begin = context(command, handlers);

        List<Change> result =
                evaluate(message(command), begin, handlers);

        assertEquals(
                List.of("order-first", "order-second"),
                result.stream()
                        .map(Change::modelId)
                        .toList());
        assertTrue(result.stream()
                           .allMatch(transition -> transition.before() == null
                                                   && transition.beforeSequenceNumber() == -1L));
    }

    @Test
    void createsHeterogeneousRuntimeValidatedModels() {
        CreateMixedModels command = new CreateMixedModels(
                new OrderId("one"), new InventoryId("one"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(CreateMixedModels.class).handlerMethods();

        List<Change> result = evaluate(
                message(command), context(command, handlers), handlers);

        assertEquals(
                List.of("order-one", "inventory-one"),
                result.stream()
                        .map(Change::modelId)
                        .toList());
        assertEquals(
                List.of(Order.class, Inventory.class),
                result.stream()
                        .map(Change::modelType)
                        .toList());
    }

    @Test
    void createsOneRuntimeValidatedObjectResult() {
        CreateDynamicModel command =
                new CreateDynamicModel(new OrderId("dynamic"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(CreateDynamicModel.class)
                        .handlerMethods();

        List<Change> result = evaluate(
                message(command), context(command, handlers), handlers);

        assertEquals(1, result.size());
        assertEquals("order-dynamic",
                     result.getFirst().modelId());
        assertEquals(Order.class,
                     result.getFirst().modelType());
    }

    @Test
    void rejectsDuplicateNullAndNonModelCollectionResults() {
        assertTrue(collectionFailure(
                new InvalidModelCollection(InvalidCollectionResult.DUPLICATE))
                           .getMessage().contains("written by both"));
        assertTrue(collectionFailure(
                new InvalidModelCollection(InvalidCollectionResult.NULL))
                           .getMessage().contains("null model at collection index 1"));
        assertTrue(collectionFailure(
                new InvalidModelCollection(InvalidCollectionResult.NON_MODEL))
                           .getMessage().contains("not annotated with @Model"));
    }

    private IllegalStateException collectionFailure(
            InvalidModelCollection command) {
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(InvalidModelCollection.class)
                        .handlerMethods();
        return assertThrows(
                IllegalStateException.class,
                () -> evaluate(
                        message(command), context(command, handlers), handlers));
    }

    @Test
    void skipsInapplicableInterceptorWithMissingModelAndStillCreatesTarget() {
        ConditionalCreateOrder command = new ConditionalCreateOrder(new OrderId("new"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(ConditionalCreateOrder.class).handlerMethods();
        Entity<Order> empty = entity(command.orderId(), null);
        CommitAttempt begin = context(command, handlers, empty);

        List<Change> result = evaluate(message(command), begin, handlers);

        assertEquals(new Order(command.orderId(), "created"),
                     resultingState(begin, result).resolve(Order.class, null).get());
    }

    @Test
    void rejectsDuplicateWritesWithoutMutatingBeginState() {
        DuplicateOrderWrite command = new DuplicateOrderWrite(new OrderId("1"));
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(DuplicateOrderWrite.class).handlerMethods();
        Entity<Order> order = entity(
                command.orderId(), new Order(command.orderId(), "pending"));
        CommitAttempt begin = context(command, handlers, order);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> evaluate(message(command), begin, handlers));

        assertTrue(exception.getMessage().contains("written by both"));
        assertEquals(new Order(command.orderId(), "pending"), begin.resolve(Order.class, null).get());
    }

    @Test
    void phasesPayloadBeforeModelForInterceptionAndApplyAndOrdersAssertionsByPriority() {
        PhasedOrderId id = new PhasedOrderId("update");
        List<String> observations = new ArrayList<>();
        PhasedOrderCommand command = new PhasedOrderCommand(
                id, "raw", observations);
        List<EntityMetadata.HandlerMethod> handlers = phasedHandlers();
        Entity<PhasedOrder> stored = entity(
                id, new PhasedOrder(id, "initial"));

        CommitAttempt result = evaluate(
                message(command), phasedResolver(
                        handlers, 121, Map.of(id.toString(), stored)));

        assertEquals(List.of(
                "payload-intercept-raw",
                "model-intercept-payload",
                // Model assertions declare priority 100, payload assertions -100.
                "model-before-initial-payload-model",
                "payload-before-initial-payload-model",
                "payload-apply-initial-payload-model",
                "model-apply-initial-payload-payload-model",
                "model-after-initial-payload-model-payload-model",
                "payload-after-initial-payload-model-payload-model"), observations);
        assertEquals(1, result.transitions().size());
        Change transition = result.transitions().getFirst();
        assertEquals(new PhasedOrder(id, "initial"), transition.before());
        assertEquals(
                new PhasedOrder(id, "initial-payload-model"),
                transition.after());
        assertTrue(transition.storeEvent());
        assertTrue(!transition.publishEvent());
    }

    @Test
    void modelInstanceApplyReceivesModelCreatedByPayload() {
        PhasedOrderId id = new PhasedOrderId("create");
        List<String> observations = new ArrayList<>();
        PhasedOrderCommand command = new PhasedOrderCommand(
                id, "raw", observations);
        List<EntityMetadata.HandlerMethod> handlers = phasedHandlers();

        CommitAttempt result = evaluate(
                message(command), phasedResolver(
                        handlers, 122, Map.of(id.toString(), entity(id, null))));

        assertEquals(List.of(
                "payload-intercept-raw",
                "payload-before-empty-payload",
                "payload-apply-empty-payload",
                "model-apply-created-payload-payload",
                "model-after-created-payload-model-payload",
                "payload-after-created-payload-model-payload"), observations);
        assertEquals(1, result.transitions().size());
        assertNull(result.transitions().getFirst().before());
        assertEquals(
                new PhasedOrder(id, "created-payload-model"),
                result.transitions().getFirst().after());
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
    void modelPhaseSeesAllPayloadResultsOfAMultiModelSubstep() {
        PhaseLeftId leftId = new PhaseLeftId("one");
        PhaseRightId rightId = new PhaseRightId("one");
        PhasePairCommand command = new PhasePairCommand(leftId, rightId);
        List<EntityMetadata.HandlerMethod> handlers = new ArrayList<>();
        handlers.addAll(EntityMetadata.of(PhasePairCommand.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(PhaseLeft.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(PhaseRight.class).handlerMethods());
        CommitAttempt begin = context(
                command, handlers,
                entity(leftId, null), entity(rightId, null));

        List<Change> changes = evaluate(
                message(command), begin, handlers);

        assertEquals(2, changes.size());
        assertEquals(
                new PhaseLeft(leftId, "left-payload|saw-right-payload"),
                changes.stream().filter(change -> change.modelId().equals(leftId.toString()))
                        .findFirst().orElseThrow().after());
        assertEquals(
                new PhaseRight(rightId, "right-payload|saw-left-payload"),
                changes.stream().filter(change -> change.modelId().equals(rightId.toString()))
                        .findFirst().orElseThrow().after());
    }

    @Test
    void payloadCreationTakesPrecedenceOverIndependentStaticModelFactory() {
        StaticPhaseModelId id = new StaticPhaseModelId("one");
        StaticPhaseCommand command = new StaticPhaseCommand(id);
        List<EntityMetadata.HandlerMethod> handlers = new ArrayList<>();
        handlers.addAll(EntityMetadata.of(StaticPhaseCommand.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(StaticPhaseModel.class).handlerMethods());
        CommitAttempt begin = context(
                command, handlers, entity(id, null));

        List<Change> changes = evaluate(
                message(command), begin, handlers);

        assertEquals(1, changes.size());
        assertEquals(
                new StaticPhaseModel(id, "payload"),
                changes.getFirst().after());
    }

    @Test
    void payloadDeletionSkipsTheNowMissingModelInstanceApply() {
        DeletedPhaseModelId id = new DeletedPhaseModelId("one");
        DeletePhaseModel command = new DeletePhaseModel(id);
        List<EntityMetadata.HandlerMethod> handlers = new ArrayList<>();
        handlers.addAll(EntityMetadata.of(DeletePhaseModel.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(DeletedPhaseModel.class).handlerMethods());
        CommitAttempt begin = context(
                command, handlers,
                entity(id, new DeletedPhaseModel(id, "before")));

        List<Change> changes = evaluate(
                message(command), begin, handlers);

        assertEquals(1, changes.size());
        assertEquals(new DeletedPhaseModel(id, "before"), changes.getFirst().before());
        assertNull(changes.getFirst().after());
    }

    @Test
    void modelPhaseFailureDoesNotExposePayloadPhaseState() {
        FailingPhaseModelId id = new FailingPhaseModelId("one");
        FailInModelPhase command = new FailInModelPhase(id);
        List<EntityMetadata.HandlerMethod> handlers = new ArrayList<>();
        handlers.addAll(EntityMetadata.of(FailInModelPhase.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(FailingPhaseModel.class).handlerMethods());
        Entity<FailingPhaseModel> stored = entity(
                id, new FailingPhaseModel(id, "before"));
        CommitAttempt begin = context(command, handlers, stored);

        assertThrows(
                MockFailure.class,
                () -> evaluate(message(command), begin, handlers));

        assertEquals(new FailingPhaseModel(id, "before"), stored.get());
        assertEquals(new FailingPhaseModel(id, "before"),
                     begin.resolve(FailingPhaseModel.class, null).get());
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
    void inheritedApplyCannotUseAnotherReceiversDeferredWrite() {
        var command = new PickAccount("operator", "specialist", "left", "right", "permitted");
        var handlers = new ArrayList<>(EntityMetadata.of(AccountPicker.class).handlerMethods());
        handlers.addAll(EntityMetadata.of(SpecialPicker.class).handlerMethods());
        var begin = context(command, handlers, entity("operator", new AccountPicker("operator")),
                            entity("specialist", new SpecialPicker("specialist")),
                            entity("left", new SpecialAccount("left", 0)),
                            entity("right", new SpecialAccount("right", 0)),
                            entity("permitted", new SpecialAccount("permitted", 0)));

        var error = assertThrows(IllegalStateException.class, () -> evaluate(message(command), begin, handlers));
        assertTrue(error.getMessage().contains("'right', which is not a resolved write target"));
    }

    @Test
    void nonNullDeferredSameTypeReturnSelectsOneCandidateButNullIsAmbiguous() {
        Transfer transfer = new Transfer(
                new AccountId("source"), new AccountId("destination"), false);
        List<EntityMetadata.HandlerMethod> handlers = EntityMetadata.of(Transfer.class).handlerMethods();
        Entity<Account> source = entity(
                transfer.sourceId(), new Account(transfer.sourceId(), 10));
        Entity<Account> destination = entity(
                transfer.destinationId(), new Account(transfer.destinationId(), 20));
        CommitAttempt begin = context(transfer, handlers, source, destination);

        List<Change> result = evaluate(message(transfer), begin, handlers);

        assertEquals(List.of("account-destination"),
                     result.stream()
                             .map(Change::modelId).toList());
        assertEquals(30, ((Account) result.getFirst().after()).balance());

        Transfer delete = new Transfer(
                transfer.sourceId(), transfer.destinationId(), true);
        CommitAttempt deleteBegin = context(delete, handlers, source, destination);
        assertTrue(assertThrows(
                IllegalStateException.class,
                () -> evaluate(message(delete), deleteBegin, handlers))
                           .getMessage().contains("delete target is ambiguous"));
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
    void executesInterceptorExpansionInOrderAtOnePinnedStateBoundary() {
        InventoryId firstId = new InventoryId("first");
        InventoryId secondId = new InventoryId("second");
        BulkInventoryUpdate command = new BulkInventoryUpdate(List.of(
                new AdjustInventory(firstId, -1),
                new AdjustInventory(secondId, -2)));
        Map<String, Entity<?>> stored = Map.of(
                firstId.toString(), entity(firstId, new Inventory(firstId, 5)),
                secondId.toString(), entity(secondId, new Inventory(secondId, 10)));
        List<Long> requestedStateIndices = new ArrayList<>();
        DeserializingMessage source = message(command);

        CommitAttempt result = evaluate(
                source,
                (substep, requestedStateIndex, stagedValues) -> {
                    requestedStateIndices.add(requestedStateIndex);
                    return resolveSubstep(substep, 77, stored);
                });

        assertEquals(java.util.Arrays.asList(null, 77L, 77L), requestedStateIndices);
        assertEquals(77, result.readStateIndex());
        assertEquals(
                List.of(firstId.toString(), secondId.toString()),
                result.readModelIds());
        assertEquals(
                List.of(firstId, secondId),
                result.steps().stream().map(CommitAttempt.Step::message)
                        .map(DeserializingMessage::getPayload)
                        .map(AdjustInventory.class::cast)
                        .map(AdjustInventory::inventoryId).toList());
        assertEquals(4, ((Inventory) finalValues(result).get(firstId.toString())).available());
        assertEquals(8, ((Inventory) finalValues(result).get(secondId.toString())).available());
        assertNotEquals(result.steps().getFirst().message().getMessageId(),
                        result.steps().getLast().message().getMessageId());
        assertNotEquals(source.getMessageId(), result.steps().getFirst().message().getMessageId());
        assertEquals(source.getTimestamp(), result.steps().getFirst().message().getTimestamp());
    }

    @Test
    void representsOneOriginalEventOnceWithAllOfItsTargetTransitions() {
        OrderId orderId = new OrderId("one");
        InventoryId inventoryId = new InventoryId("one");
        UpdateOrderAndInventory command =
                new UpdateOrderAndInventory(orderId, inventoryId);
        Map<String, Entity<?>> stored = Map.of(
                orderId.toString(), entity(orderId, new Order(orderId, "pending")),
                inventoryId.toString(), entity(
                        inventoryId, new Inventory(inventoryId, 5)));

        CommitAttempt result = evaluate(
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        resolveSubstep(substep, 79, stored));

        assertEquals(1, result.steps().size());
        assertSame(command, result.steps().getFirst().message().getPayload());
        assertEquals(
                List.of(inventoryId.toString(), orderId.toString()),
                result.steps().getFirst().changes().stream()
                        .map(Change::modelId)
                        .sorted().toList());
    }

    @Test
    void laterInterceptorSubstepObservesEarlierResultForTheSameModel() {
        InventoryId id = new InventoryId("one");
        BulkInventoryUpdate command = new BulkInventoryUpdate(List.of(
                new AdjustInventory(id, 1),
                new AdjustInventory(id, 2)));
        Map<String, Entity<?>> stored =
                Map.of(id.toString(), entity(id, new Inventory(id, 5)));

        CommitAttempt result = evaluate(
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        resolveSubstep(substep, 88, stored));

        assertEquals(2, result.steps().size());
        assertEquals(5, ((Inventory) result.transitions().get(0).before()).available());
        assertEquals(6, ((Inventory) result.transitions().get(1).before()).available());
        assertEquals(8, ((Inventory) finalValues(result).get(id.toString())).available());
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
    void sameTypeInterceptorReplacementIsResolvedAgainWithoutRecursiveLoop() {
        InventoryId id = new InventoryId("one");
        NormalizeInventory command = new NormalizeInventory(id, -2, false);
        Map<String, Entity<?>> stored =
                Map.of(id.toString(), entity(id, new Inventory(id, 5)));
        int[] resolutions = {0};

        DeserializingMessage source = message(command);
        CommitAttempt result = evaluate(
                source,
                (substep, requestedStateIndex, stagedValues) -> {
                    resolutions[0]++;
                    return resolveSubstep(substep, 91, stored);
                });

        assertEquals(2, resolutions[0]);
        assertEquals(1, result.steps().size());
        assertEquals(source.getMessageId(), result.steps().getFirst().message().getMessageId());
        assertTrue(((NormalizeInventory) result.steps().getFirst().message()
                .getPayload()).normalized());
        assertEquals(3, ((Inventory) finalValues(result).get(id.toString())).available());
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
    void interceptorMaySuppressACommitWithoutCreatingASubstep() {
        CommitAttempt result = evaluate(
                message(new SuppressInventoryUpdate()),
                (substep, requestedStateIndex, stagedValues) ->
                        resolveSubstep(substep, 12, Map.of()));

        assertEquals(12, result.readStateIndex());
        assertTrue(result.steps().isEmpty());
        assertTrue(finalValues(result).isEmpty());
    }

    @Test
    void interceptorMayStageGraphDeletionInTheSameCommitAndRebaseIt() {
        OrderId orderId = new OrderId("one");
        InventoryId inventoryId = new InventoryId("one");
        Entity<Order> order = entity(
                orderId, new Order(orderId, "pending"));
        Entity<Inventory> inventory = entity(
                inventoryId, new Inventory(inventoryId, 5));
        Graph<Inventory> inventoryGraph = Graphs.lazy(
                inventory, 77L, mock(ModelRepository.class));
        RemoveInventory command = new RemoveInventory(
                orderId, inventoryGraph);
        Map<String, Entity<?>> stored = Map.of(
                orderId.toString(), order,
                inventoryId.toString(), inventory);
        ModelReducer.SubstepResolver resolver =
                new ModelReducer.SubstepResolver() {
                    @Override
                    public ModelReducer.ResolvedSubstep resolve(
                            DeserializingMessage substep,
                            Long requestedStateIndex,
                            Map<String, Entity<?>> staged) {
                        return resolveSubstep(
                                substep,
                                requestedStateIndex == null
                                        ? 77L : requestedStateIndex,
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
                                                ? 77L : requestedStateIndex,
                                        resolution,
                                        Map.of(modelId, stored.get(modelId))),
                                ModelReducer.EMPTY);
                    }
                };

        CommitAttempt result = evaluate(
                message(command), resolver);

        assertEquals(
                List.of(orderId.toString(), inventoryId.toString()),
                result.readModelIds());
        assertEquals(2, result.steps().size());
        assertEquals(1, result.steps().getFirst().changes().size());
        assertEquals(1, result.steps().getLast().changes().size());
        assertSame(command, result.steps().getFirst().message().getPayload());
        assertNull(finalValues(result).get(inventoryId.toString()));

        CommitAttempt rebased = reapplySteps(result.steps(), resolver);

        assertEquals(2, rebased.steps().size());
        assertEquals(1, rebased.steps().getFirst().changes().size());
        assertEquals(1, rebased.steps().getLast().changes().size());
        assertNull(finalValues(rebased).get(inventoryId.toString()));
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
    void rejectsSubstepLoadedAtAnotherStateBoundary() {
        InventoryId id = new InventoryId("one");
        BulkInventoryUpdate command =
                new BulkInventoryUpdate(List.of(new AdjustInventory(id, 1)));
        Map<String, Entity<?>> stored =
                Map.of(id.toString(), entity(id, new Inventory(id, 5)));

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> evaluate(
                        message(command),
                        (substep, requestedStateIndex, stagedValues) -> resolveSubstep(
                                substep, requestedStateIndex == null ? 70 : 71, stored)));

        assertTrue(exception.getMessage().contains(
                "loaded at state index 71 while commit is pinned at 70"));
    }

    @Test
    void commitResultRetainsNullDeleteTransitionAndOriginalEvent() {
        OrderId id = new OrderId("delete");
        DeleteOrder command = new DeleteOrder(id);
        Map<String, Entity<?>> stored =
                Map.of(id.toString(), entity(id, new Order(id, "pending")));

        CommitAttempt result = evaluate(
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        resolveSubstep(substep, -1, stored));

        assertEquals(-1, result.readStateIndex());
        assertSame(command, result.steps().getFirst().message().getPayload());
        assertEquals(1, result.transitions().size());
        assertTrue(finalValues(result).containsKey(id.toString()));
        assertNull(finalValues(result).get(id.toString()));
    }

    @Test
    void invokesAssertionsInterceptorsAndAppliesOnAModelReceiver() {
        ReceiverOrderId id = new ReceiverOrderId("one");
        List<String> observations = new ArrayList<>();
        RenameReceiverOrder command =
                new RenameReceiverOrder(id, "renamed", observations);
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(ReceiverOrder.class).handlerMethods();
        CommitAttempt begin = context(
                command, handlers, entity(id, new ReceiverOrder(id, "initial")));

        CommitAttempt result = evaluate(
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        new ModelReducer.ResolvedSubstep(
                                begin, new ModelReducer(
                                        compiler.compileHandlers(handlers), null)));

        assertEquals(
                List.of("intercept-initial", "assert-initial", "apply-initial"),
                observations);
        assertEquals(
                new ReceiverOrder(id, "renamed"),
                finalValues(result).get(id.toString()));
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

    @Test
    void validationOnlyRunsImmediateAssertionsWithoutAppliesOrAfterAssertions() {
        OrderId id = new OrderId("validate-only");
        List<String> observations = new ArrayList<>();
        AssertedOrderUpdate command = new AssertedOrderUpdate(id, observations);
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(AssertedOrderUpdate.class).handlerMethods();
        Entity<Order> order = entity(id, new Order(id, "pending"));
        CommitAttempt begin = context(command, handlers, order);

        ModelReducer.assertLegal(
                new CommitAttempt(),
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        new ModelReducer.ResolvedSubstep(
                                begin, new ModelReducer(
                                        compiler.compileHandlers(handlers), null)));

        assertEquals(
                List.of("before-high-pending", "before-low-pending"),
                observations);
        assertEquals(new Order(id, "pending"), order.get());
    }

    @Test
    void validationOnlyRunsApplyInterceptorBeforeImmediateAssertions() {
        ReceiverOrderId id = new ReceiverOrderId("validate-only");
        List<String> observations = new ArrayList<>();
        RenameReceiverOrder command =
                new RenameReceiverOrder(id, "ignored", observations);
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(ReceiverOrder.class).handlerMethods();
        Entity<ReceiverOrder> order = entity(
                id, new ReceiverOrder(id, "initial"));
        CommitAttempt begin = context(command, handlers, order);

        CommitAttempt checked = ModelReducer.assertLegal(
                new CommitAttempt(),
                message(command),
                (substep, requestedStateIndex, stagedValues) ->
                        new ModelReducer.ResolvedSubstep(
                                begin, new ModelReducer(
                                        compiler.compileHandlers(handlers), null)));

        // The apply computes its result in memory only, to know whether the update would be accepted.
        assertEquals(
                List.of("intercept-initial", "assert-initial", "apply-initial"),
                observations);
        assertTrue(checked.steps().isEmpty());
        assertEquals(new ReceiverOrder(id, "initial"), order.get());
    }

    @Test
    void failingAfterAssertionExposesNoPartiallyUpdatedContext() {
        OrderId id = new OrderId("reject");
        RejectAfterOrderUpdate command = new RejectAfterOrderUpdate(id);
        List<EntityMetadata.HandlerMethod> handlers =
                EntityMetadata.of(RejectAfterOrderUpdate.class).handlerMethods();
        CommitAttempt begin = context(
                command, handlers, entity(id, new Order(id, "pending")));
        DeserializingMessage message = message(command);

        assertThrows(
                MockFailure.class,
                () -> evaluate(message, begin, handlers));

        assertEquals(new Order(id, "pending"), begin.resolve(Order.class, null).get());
        assertSame(begin, message.getContext(CommitAttempt.class).orElseThrow());
    }

    @Test
    void directlyInvokesSimpleSingleTargetModelReceiver() {
        FastOrderId id = new FastOrderId("one");
        RenameFastOrder command = new RenameFastOrder(id, "updated");
        EntityMetadata.HandlerMethod handler = EntityMetadata.of(FastOrder.class)
                .applyMethods().getFirst();
        CommitAttempt begin = context(
                command, List.of(handler),
                entity(id, new FastOrder(id, "initial")));
        MutationPlan.DirectSingleTargetApply direct =
                MutationPlan.directSingleTargetApply(
                        handler, RenameFastOrder.class);

        assertTrue(direct != null);
        List<Change> result =
                evaluate(
                        message(command), begin,
                        List.of(handler), direct);

        assertEquals(1, result.size());
        assertEquals(
                new FastOrder(id, "updated"),
                result.getFirst().after());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedPreparationRetainsOnlyOrderingReadsAndResetsThemOnReevaluation(boolean direct) {
        FastOrderId id = new FastOrderId("rejected");
        RenameFastOrder command = new RenameFastOrder(id, "reject");
        EntityMetadata.HandlerMethod handler = EntityMetadata.of(FastOrder.class).applyMethods().getFirst();
        CommitAttempt begin = context(command, List.of(handler), entity(id, new FastOrder(id, "initial")));
        ModelReducer reducer = new ModelReducer(compiler.compileHandlers(List.of(handler)), direct
                ? MutationPlan.directSingleTargetApply(handler, RenameFastOrder.class) : null);
        assertEquals(direct, reducer.direct());
        CommitAttempt attempt = new CommitAttempt();

        assertThrows(MockFailure.class, () -> ModelReducer.apply(attempt, List.of(message(command)),
                (substep, boundary, staged) -> new ModelReducer.ResolvedSubstep(begin, reducer)));

        assertEquals(Map.of(new ModelBatchScope.Resource(id.toString(), false), ModelBatchScope.Access.CHANGE),
                     attempt.accesses());
        assertTrue(attempt.readModelIds().isEmpty(), "Ordering evidence is not a completed commit readset");
        assertTrue(attempt.transitions().isEmpty(), "A failed preparation cannot expose staged changes");

        FastOrderId nextId = new FastOrderId("reevaluated");
        RenameFastOrder next = new RenameFastOrder(nextId, "accepted");
        CommitAttempt reloaded = context(next, List.of(handler), entity(nextId, new FastOrder(nextId, "initial")));
        ModelReducer.apply(attempt, List.of(message(next)),
                (substep, boundary, staged) -> new ModelReducer.ResolvedSubstep(reloaded, reducer));
        assertEquals(Map.of(new ModelBatchScope.Resource(nextId.toString(), false), ModelBatchScope.Access.CHANGE),
                     attempt.accesses());
    }

    @Test
    void directInvocationRejectsModelInjectionParameters() {
        EntityMetadata.HandlerMethod handler = EntityMetadata.of(Transfer.class)
                .applyMethods().getFirst();

        assertNull(MutationPlan.directSingleTargetApply(
                handler, Transfer.class));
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

    private record UpdateOrderAndInventory(OrderId orderId, InventoryId inventoryId) {
        @Apply
        Order updateOrder(Order order, Inventory inventory) {
            return new Order(order.orderId(), "saw-stock-" + inventory.available());
        }

        @Apply
        Inventory updateInventory(Order order, Inventory inventory) {
            return new Inventory(
                    inventory.inventoryId(), inventory.available() - 1,
                    "saw-order-" + order.status());
        }
    }

    private record ReserveOrder(OrderId orderId, InventoryId inventoryId) {
        @Apply
        Order reserve(Order order, Inventory inventory) {
            return new Order(order.orderId(), "reserved-" + inventory.available());
        }
    }

    private record AssertInventoryThenUpdate(OrderId orderId, InventoryId inventoryId) {
        @AssertLegal
        void before(Inventory inventory) {
            assertEquals(5, inventory.available());
        }

        @Apply
        Order update(Order order) {
            return new Order(orderId, "updated");
        }

        @AssertLegal(afterHandler = true)
        void after(Inventory inventory) {
            assertEquals(5, inventory.available());
        }
    }

    private record InterceptInventoryThenUpdate(OrderId orderId, InventoryId inventoryId) {
        @InterceptApply
        Object intercept(Inventory inventory) {
            return new PutOrder(orderId);
        }
    }

    private record PutOrder(OrderId orderId) {
        @Apply Order apply(Order existing) { return new Order(orderId, "created"); }
    }

    private record DeleteOrder(OrderId orderId) {
        @Apply
        Order delete(Order order) {
            return null;
        }
    }

    private record DeleteOrderWithoutState(OrderId orderId) {
        @Apply
        Order delete() {
            return null;
        }
    }

    private record CreateOrder(OrderId orderId) {
        @Apply
        Order create() {
            return new Order(orderId, "created");
        }
    }

    private record CreateOrders(List<OrderId> orderIds) {
        @Apply
        List<Order> create() {
            return orderIds.stream()
                    .map(id -> new Order(
                            id, "created-" + id.getFunctionalId()))
                    .toList();
        }
    }

    private record CreateMixedModels(
            OrderId orderId,
            InventoryId inventoryId) {
        @Apply
        List<Object> create() {
            return List.of(
                    new Order(orderId, "created"),
                    new Inventory(inventoryId, 1));
        }
    }

    private record CreateDynamicModel(
            OrderId orderId) {
        @Apply
        Object create() {
            return new Order(orderId, "created");
        }
    }

    private enum InvalidCollectionResult {
        DUPLICATE,
        NULL,
        NON_MODEL
    }

    private record InvalidModelCollection(
            InvalidCollectionResult result) {
        @Apply
        List<Object> create() {
            Order order = new Order(
                    new OrderId("duplicate"), "created");
            return switch (result) {
                case DUPLICATE -> List.of(order, order);
                case NULL -> java.util.Arrays.asList(order, null);
                case NON_MODEL -> List.of(order, "not-a-model");
            };
        }
    }

    private record ConditionalCreateOrder(OrderId orderId) {
        @InterceptApply
        ConditionalCreateOrder updateExisting(Order existing) {
            throw new AssertionError("Interceptor should be skipped for an empty target");
        }

        @Apply
        Order create() {
            return new Order(orderId, "created");
        }
    }

    private record DuplicateOrderWrite(OrderId orderId) {
        @Apply
        Order alpha(Order order) {
            return new Order(order.orderId(), "alpha");
        }

        @Apply
        Order bravo(Order order) {
            return new Order(order.orderId(), "bravo");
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

    private record PickAccount(String pickerId, String specialistId, String left, String right, String permitted) {}

    @Model(searchable = false)
    private interface PickedAccount {
        @EntityId String accountId();
    }

    @Model(searchable = false)
    private record SpecialAccount(@EntityId String accountId, int balance) implements PickedAccount {}

    private interface Pick<R extends PickedAccount> {
        @Apply
        default R select(PickAccount command, @Association("left") PickedAccount left,
                         @Association("right") PickedAccount right, @Association("permitted") SpecialAccount permitted) {
            return select(left, right);
        }

        R select(PickedAccount left, PickedAccount right);
    }

    @Model(searchable = false)
    private record AccountPicker(@EntityId String pickerId) implements Pick<PickedAccount> {
        public PickedAccount select(PickedAccount left, PickedAccount right) {
            return new SpecialAccount(left.accountId(), 1);
        }
    }

    @Model(searchable = false)
    private record SpecialPicker(@EntityId String specialistId) implements Pick<SpecialAccount> {
        public SpecialAccount select(PickedAccount left, PickedAccount right) {
            return new SpecialAccount(right.accountId(), 2);
        }
    }

    private record Transfer(AccountId sourceId, AccountId destinationId, boolean delete) {
        @Apply
        Account transfer(
                @io.fluxzero.sdk.tracking.handling.Association("sourceId") Account source,
                @io.fluxzero.sdk.tracking.handling.Association("destinationId") Account destination) {
            return delete ? null : new Account(
                    destination.accountId(), source.balance() + destination.balance());
        }
    }

    private record ReturnOtherOrder(OrderId orderId) {
        @Apply
        Order apply(Order order) {
            return new Order(new OrderId("other"), order.status());
        }
    }

    private record BulkInventoryUpdate(List<AdjustInventory> updates) {
        @InterceptApply
        List<AdjustInventory> expand() {
            return updates;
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

    private record NormalizeInventory(
            InventoryId inventoryId, int delta, boolean normalized) {
        @InterceptApply
        NormalizeInventory normalize() {
            return normalized ? this : new NormalizeInventory(inventoryId, delta, true);
        }

        @Apply
        Inventory adjust(Inventory inventory) {
            return new Inventory(
                    inventory.inventoryId(), inventory.available() + delta);
        }
    }

    private record RequestAdjustment(InventoryId inventoryId, int delta) {
        @InterceptApply(input = io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput.PUBLISH)
        AdjustInventory toUpdate() {
            return new AdjustInventory(inventoryId, delta);
        }
    }

    private record SuppressInventoryUpdate() {
        @InterceptApply
        Object suppress() {
            return null;
        }
    }

    private record RemoveInventory(
            OrderId orderId,
            Graph<Inventory> inventory) {
        @InterceptApply
        List<?> expand() {
            return List.of(this, inventory.delete());
        }

        @Apply
        Order retain(Order order) {
            return order;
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

    private record RejectAfterOrderUpdate(OrderId orderId) {
        @Apply
        Order apply(Order order) {
            return new Order(order.orderId(), "updated");
        }

        @AssertLegal(afterHandler = true)
        void after(Order order) {
            if ("updated".equals(order.status())) {
                throw new MockFailure();
            }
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
