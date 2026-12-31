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
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import io.fluxzero.sdk.tracking.handling.Association;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.fluxzero.sdk.modeling.MutationPlan.Access.READ_ONLY;
import static io.fluxzero.sdk.modeling.MutationPlan.Access.READ_WRITE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MutationPlanTest {

    @Test
    void routingUsesTheSameCanonicalReceiverIdWithoutLoading() {
        MutationPlan.TargetPlan plan = MutationPlan.compile(
                RenameAffixed.class, EntityMetadata.of(Affixed.class).handlerMethods());
        Message message = new Message(new RenameAffixed(new AffixedId("route")));

        assertEquals("move-affixed-route", plan.routingTarget(message));
        assertEquals(plan.resolve(message).models().getFirst().modelId(), plan.routingTarget(message));
    }

    @Test
    void replayBindsAnInheritedAncestorWriteOnce() {
        var plan = new MutationPlan.Compiler(List.of(new PayloadParameterResolver()))
                .compileReplay(UpdateParent.class, ConcreteParent.class);
        var target = new MutationPlan.ResolvedModel("parent-stream", ConcreteParent.class, READ_WRITE, List.of());

        var replay = plan.targets().resolveReplay(new UpdateParent(), target);

        assertTrue(replay.ancestorDependencies().isEmpty());
        assertEquals(List.of(new MutationPlan.ResolvedModel(
                "parent-stream", ConcreteParent.class, READ_WRITE, List.of("parentId"))), replay.models());
    }

    @Test
    void replayUsesTheStreamIdentityForASingleReference() {
        MutationPlan.TargetPlan plan = MutationPlan.compile(
                RenameProduct.class, EntityMetadata.of(Product.class).handlerMethods());
        var target = new MutationPlan.ResolvedModel("product-selected", Product.class, READ_WRITE, List.of());
        assertEquals(List.of(new MutationPlan.ResolvedModel(
                                     "product-selected", Product.class, READ_WRITE, List.of("productId"))),
                     plan.resolveReplay(new RenameProduct(new ProductId("payload"), "name"), target).models());
    }

    @Test
    void replayPreservesDistinctSameTypeDependencies() {
        MutationPlan.TargetPlan plan = MutationPlan.compile(
                Transfer.class, EntityMetadata.of(Transfer.class).handlerMethods());
        Transfer event = new Transfer(new AccountId("source"), new AccountId("destination"));
        var target = new MutationPlan.ResolvedModel("account-destination", Account.class, READ_WRITE, List.of());
        assertEquals(plan.resolve(event), plan.resolveReplay(event, target));
    }

    @Test
    void modelApplyEffectsOverridePayloadEffectsFieldByField() {
        MutationPlan.EffectOverrides payload = new MutationPlan.EffectOverrides(
                EventPublication.NEVER, EventPublicationStrategy.STORE_ONLY,
                ModelConflictPolicy.FAIL,
                GraphProjectionCompletion.DEFAULT, AncestorValidation.DEFAULT);
        MutationPlan.EffectOverrides model = new MutationPlan.EffectOverrides(
                EventPublication.DEFAULT, EventPublicationStrategy.STORE_AND_PUBLISH,
                ModelConflictPolicy.DEFAULT,
                GraphProjectionCompletion.AWAIT, AncestorValidation.DEFAULT);

        assertEquals(new MutationPlan.EffectOverrides(
                             EventPublication.NEVER,
                             EventPublicationStrategy.STORE_AND_PUBLISH,
                             ModelConflictPolicy.FAIL,
                             GraphProjectionCompletion.AWAIT, AncestorValidation.DEFAULT),
                     payload.then(model));
    }

    @Test
    void resolvesNestedAssociationPathAsDirectModelReference() {
        MutationPlan.Resolution resolution = resolve(
                new Message(new CheckNestedOrder(new OrderDetails(new OrderId("selected")))),
                EntityMetadata.of(CheckNestedOrder.class).handlerMethods());

        assertEquals(List.of(new MutationPlan.ResolvedModel(
                             "order-selected", Order.class, READ_ONLY,
                             List.of("details/orderId"))),
                     resolution.models());
        assertTrue(resolution.ancestorDependencies().isEmpty());
        assertEquals("order-selected",
                     resolution.references().values().iterator().next().modelId());
    }

    @Test
    void resolvesAssertionReceiverAsReadOnly() {
        MutationPlan.Resolution resolution = resolve(
                new CheckGuardedProduct(new GuardedProductId("1")),
                EntityMetadata.of(GuardedProduct.class).handlerMethods());

        assertEquals(READ_ONLY, resolution.models().getFirst().access());
    }

    @Test
    void classifiesMissingDirectModelParameterAsAncestorDependency() {
        MutationPlan.Resolution resolution =
                resolve(
                        new CheckChild(new ChildId("1")),
                        EntityMetadata.of(
                                CheckChild.class).handlerMethods());

        assertEquals(
                List.of("child-1"),
                resolution.models().stream()
                        .map(MutationPlan.ResolvedModel::modelId)
                        .toList());
        assertEquals(
                List.of(new MutationPlan.AncestorDependency(
                        Parent.class, null,
                        EntityMetadata.of(CheckChild.class)
                                .handlerMethods().getFirst()
                                .executable().toGenericString(),
                        true, MutationPlan.Access.READ_ONLY, true, null)),
                resolution.ancestorDependencies());
    }

    @Test
    void rejectsNullIdsAndPayloadTypeMismatchDuringResolution() {
        MutationPlan.TargetPlan plan = MutationPlan.compile(
                RenameProduct.class, EntityMetadata.of(Product.class).handlerMethods());

        assertTrue(assertThrows(
                IllegalArgumentException.class,
                () -> plan.resolve(new RenameProduct(null, "name"))).getMessage().contains("resolved to null"));
        assertTrue(assertThrows(
                IllegalArgumentException.class,
                () -> plan.resolve(new MissingProductId("name"))).getMessage().contains("Expected payload"));
    }

    private static MutationPlan.Resolution resolve(
            Object input,
            List<EntityMetadata.HandlerMethod> handlers) {
        Object payload = input instanceof Message message
                ? message.getPayload() : input;
        return MutationPlan.compile(payload.getClass(), handlers)
                .resolve(input);
    }

    @Model(searchable = false)
    private record Product(@EntityId ProductId productId, String name) {
        @Apply
        Product rename(Object command) {
            return this;
        }
    }

    private static class ProductId extends Id<Product> {
        ProductId(String id) {
            super(id, "product-");
        }
    }

    private record RenameProduct(ProductId productId, String name) {
    }

    @Model(searchable = false)
    private record Affixed(@EntityId(prefix = "move-") AffixedId affixedId) {
        @Apply
        Affixed rename(RenameAffixed command) {
            return this;
        }
    }

    private static class AffixedId extends Id<Affixed> {
        AffixedId(String id) {
            super(id, "affixed-");
        }
    }

    private record RenameAffixed(AffixedId affixedId) {
    }

    private record MissingProductId(String name) {
    }

    @Model(searchable = false)
    private record GuardedProduct(@EntityId GuardedProductId guardedProductId) {
        @AssertLegal
        void check(CheckGuardedProduct command) {
        }
    }

    private static class GuardedProductId extends Id<GuardedProduct> {
        GuardedProductId(String id) {
            super(id, "guarded-");
        }
    }

    private record CheckGuardedProduct(GuardedProductId guardedProductId) {
    }

    @Model(searchable = false)
    private record Order(@EntityId OrderId orderId) {
    }

    private static class OrderId extends Id<Order> {
        OrderId(String id) {
            super(id, "order-");
        }
    }

    private record OrderDetails(OrderId orderId) {
    }

    private record CheckNestedOrder(OrderDetails details) {
        @AssertLegal
        void check(@Association("details/orderId") Graph<Order> order) {
        }
    }

    private interface UpdateParentHandler {
        @Apply
        default SharedParent update(UpdateParent event, SharedParent parent) { return parent; }
    }

    private record UpdateParent() implements UpdateParentHandler {}

    @Model(searchable = false)
    private interface SharedParent {
        @EntityId String parentId();
    }

    @Model(searchable = false)
    private record ConcreteParent(@EntityId String parentId) implements SharedParent, UpdateParentHandler {}

    @Model(searchable = false)
    private record Inventory(@EntityId InventoryId inventoryId) {
    }

    private static class InventoryId extends Id<Inventory> {
        InventoryId(String id) {
            super(id, "inventory-");
        }
    }

    @Model(searchable = false)
    private record Account(@EntityId AccountId accountId) {
    }

    private static class AccountId extends Id<Account> {
        AccountId(String id) {
            super(id, "account-");
        }
    }

    private record Transfer(AccountId sourceId, AccountId destinationId) {
        @Apply
        Account transfer(
                @Association("sourceId") Account source,
                @Association("destinationId") Account destination) {
            return destination;
        }
    }

    @Model(searchable = false)
    private record Parent(@EntityId ParentIdValue parentId) {
    }

    private static class ParentIdValue extends Id<Parent> {
        ParentIdValue(String id) {
            super(id, "parent-");
        }
    }

    @Model(searchable = false)
    private record Child(
            @EntityId ChildId childId,
            @io.fluxzero.sdk.modeling.Parent ParentIdValue parentId) {
        @Apply
        Child rename(RenameChild command) {
            return this;
        }
    }

    private static class ChildId extends Id<Child> {
        ChildId(String id) {
            super(id, "child-");
        }
    }

    private record RenameChild(ChildId childId) {
    }

    private record CheckChild(ChildId childId) {
        @AssertLegal
        void check(Child child, Parent parent) {
        }
    }
}
