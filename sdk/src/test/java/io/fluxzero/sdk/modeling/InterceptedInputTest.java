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

import org.junit.jupiter.api.Test;
import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.exception.TechnicalException;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptedInput;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InterceptedInputTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRetainingInterceptorMayNotReturnItsInput(boolean async) {
        fixture(async, Wallet.class)
                .givenCommands(new OpenWallet("w"))
                .whenCommand(new MaybeRegister("w", "keep"))
                .expectExceptionalResult(failure(async, "returned its input"))
                .expectNoEvents()
                .andThen().whenCommand(new MaybeRegister("w", "both"))
                .expectExceptionalResult(failure(async, "returned its input"))
                .expectNoEvents()
                .expectThat(fc -> assertEquals(new Wallet("w", List.of()), reload(fc, "w")));
    }

    private static TestFixture fixture(boolean async, Object... handlers) {
        return async ? TestFixture.createAsync(handlers) : TestFixture.create(handlers);
    }

    /** The asynchronous fixture reports a handler's technical failure as a TechnicalException. */
    private static ThrowingPredicate<Throwable> failure(boolean async, String message) {
        return e -> async ? e instanceof TechnicalException
                : e instanceof IllegalStateException && e.getMessage().contains(message);
    }

    private static Wallet reload(Fluxzero fc, String id) {
        ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of(id));
        return Fluxzero.loadModel(id, Wallet.class).get();
    }

    record OpenWallet(String id) {}

    record CardRegistered(String id, String lastFour, int position) {}

    record WalletClosed(String id) {}

    record WalletRenamed(String id) {}

    record MaybeRegister(String id, String mode) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        Object intercept() {
            return switch (mode) {
                case "suppress" -> null;
                case "both" -> List.of(new CardRegistered(id, "0000", 1), this);
                default -> this;
            };
        }
    }

    record AddByModel(String id, String lastFour) {}

    @Model(searchable = false)
    record Wallet(@EntityId String id, List<String> cards) {
        @Apply static Wallet open(OpenWallet event) { return new Wallet(event.id(), List.of()); }

        @Apply Wallet apply(CardRegistered event) {
            List<String> updated = new java.util.ArrayList<>(cards);
            updated.add(event.lastFour());
            return new Wallet(id, List.copyOf(updated));
        }

        @Apply Wallet apply(WalletRenamed event) { return this; }

        @Apply Wallet apply(WalletClosed event) { return null; }

        @Apply Wallet apply(MaybeRegister event) { return new Wallet(id, List.of("kept")); }

        @InterceptApply(input = InterceptedInput.PUBLISH)
        CardRegistered intercept(AddByModel update) {
            return new CardRegistered(id, update.lastFour(), cards.size() + 1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inputWithoutReplacementIsNotPublished(boolean async) {
        fixture(async, Wallet.class).givenCommands(new OpenWallet("w"))
                .whenCommand(new MaybeRegister("w", "suppress"))
                .expectSuccessfulResult().expectNoEvents()
                .expectThat(fc -> assertEquals(new Wallet("w", List.of()), reload(fc, "w")));
    }

    @Test
    void inputOfAnAggregateCannotBePublishedApart() {
        TestFixture.create().whenExecuting(fc -> Fluxzero.loadAggregate("p", Purse.class).assertAndApply(new OpenPurse("p")))
                .expectExceptionalResult(IllegalStateException.class).expectNoEvents();
    }

    @Aggregate
    record Purse(@EntityId String id) {}

    record OpenPurse(String id) {
        @InterceptApply(input = InterceptedInput.PUBLISH)
        Object intercept() { return new PurseOpened(id); }
    }

    record PurseOpened(String id) {
        @Apply Purse apply() { return new Purse(id); }
    }
}
