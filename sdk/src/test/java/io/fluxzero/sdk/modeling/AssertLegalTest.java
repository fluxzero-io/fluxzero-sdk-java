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
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.MockException;
import io.fluxzero.sdk.common.Nullable;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleCommand;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import lombok.Value;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.sdk.Fluxzero.loadAggregate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class AssertLegalTest {

    private static final String aggregateId = "test";
    private final TestFixture testFixture = TestFixture.create(new Handler());

    @Test
    void testAssertionsForDifferentModels() {
        CommandWithAssertionsForDifferentModels
                command = new CommandWithAssertionsForDifferentModels();
        TestFixture.create()
                .whenExecuting(fc -> loadAggregate("1", Model1.class).assertLegal(command))
                .expectThat(fc -> assertEquals(1, command.getAssertionCount().get()));

        TestFixture.create()
                .whenExecuting(fc -> loadAggregate("2", Model2.class).assertLegal(command))
                .expectThat(fc -> assertEquals(3, command.getAssertionCount().get()));
    }

    @Test
    void standaloneAssertAndApplyChecksFinalStateAndRecoversAfterRejection() {
        testFixture.givenAppliedEvents(aggregateId, Model2.class, "initial");
        testFixture.getFluxzero().execute(fc -> {
            Entity<Model2> root = loadAggregate(aggregateId, Model2.class);
            assertThrows(MockException.class, () -> root.assertAndApply(new SetValue("rejected")));
            assertEquals(new Model2("initial"), root.get());
            root.assertAndApply(new SetValue("accepted"));
            assertEquals(new Model2("accepted"), root.get());
            var events = fc.eventStore().getEvents(aggregateId).toList();
            assertEquals(2, events.size());
            assertFalse(events.getLast().getMetadata().containsKey(fc.correlationDataProvider().getInvocationKey()));
        });
    }

    @Test
    void testAssertInMethod() {
        testFixture.whenCommand(new CommandThatDelegatesToProperty(null, null, new CommandWithAssertionInInterface(), new CommandWithAssertionInInterface2()))
                .expectExceptionalResult(MockException.class);
    }

    @Test
    void testFollowUpAssertionFromReturnedValue() {
        testFixture.whenCommand(new CommandWithAssertThatReturnsValue()).expectExceptionalResult(MockException.class);
    }

    private static class Handler {
        @HandleCommand
        void handle(Object command) {
            loadAggregate(aggregateId, TestModel.class).assertLegal(command).apply(command);
        }

        @HandleCommand
        void handle(SetValue command) {
            loadAggregate(aggregateId, Model2.class).apply(new SetValue("intermediate")).assertAndApply(command);
        }

        @HandleCommand
        void handle(List<?> commands) {
            Entity<TestModel> root = loadAggregate(aggregateId, TestModel.class);
            commands.forEach(c -> root.assertLegal(c).apply(c));
        }
    }

    @Aggregate
    private static class TestModel {
        @Apply
        public TestModel(Object command) {
        }

        @AssertLegal
        static void staticAssertNotLargerThan10(Integer number) {
            if (number > 2) {
                throw new IllegalCommandException("Number is larger than 2");
            }
        }

        @AssertLegal
        void assertNotLargerThan10(Integer number) {
            if (number > 10) {
                throw new IllegalCommandException("Number is larger than 10");
            }
        }
    }

    @Value
    private static class CommandWithAssertionInInterface implements ImpossibleAssertion {
    }

    @Value
    private static class CommandWithAssertionInInterface2 implements ImpossibleAssertion {
    }

    private interface ImpossibleAssertion {
        @AssertLegal
        default void assertTheImpossible(@Nullable Object model) {
            throw new MockException();
        }
    }

    @Value
    private static class CommandWithAssertionsForDifferentModels {
        AtomicInteger assertionCount = new AtomicInteger();

        @AssertLegal
        private void assert1(@Nullable Model1 model) {
            assertionCount.addAndGet(1);
        }

        @AssertLegal
        private void assert2(@Nullable Model2 model) {
            assertionCount.addAndGet(2);
        }
    }

    @Aggregate
    @Value
    private static class Model1 {
    }

    @Aggregate
    @Value
    private static class Model2 {
        String event;

        @Apply
        static Model2 apply(String event) {
            return new Model2(event);
        }
    }

    private record SetValue(String value) {
        @Apply
        Model2 apply(Model2 current) {
            return new Model2(value);
        }

        @AssertLegal(afterHandler = true)
        void check(Entity<Model2> entity) {
            if ("rejected".equals(entity.get().getEvent())) {
                throw new MockException();
            }
        }
    }

    @Value
    private static class CommandThatDelegatesToProperty {
        @AssertLegal
        CommandWithAssertionInInterface field;
        @AssertLegal
        CommandWithAssertionInInterface2 otherField;
        CommandWithAssertionInInterface method;
        CommandWithAssertionInInterface2 otherMethod;

        @AssertLegal
        public CommandWithAssertionInInterface getMethod() {
            return method;
        }

        @AssertLegal
        public CommandWithAssertionInInterface2 getOtherMethod() {
            return otherMethod;
        }
    }

    @Value
    private static class CommandWithAssertThatReturnsValue {
        @AssertLegal
        CommandWithAssertionInInterface followUpAssertion(@Nullable TestModel model) {
            return new CommandWithAssertionInInterface();
        }
    }
}
