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
package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code @Trigger} supplies the message whose handler failed, also when that message was handled locally. */
class TriggerLocalMessageTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void errorHandlerInAnotherClassReceivesTheFailedCommand(boolean sync) {
        Separate errors = new Separate();
        fixture(sync, new OnlyFails(), errors).whenCommand(new Fail("a"))
                .expectThat(fz -> assertEquals(List.of("Fail[id=a]"), errors.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void errorHandlerInTheSameClassReceivesTheFailedCommand(boolean sync) {
        SameClass handler = new SameClass();
        fixture(sync, handler).whenCommand(new Fail("a"))
                .expectThat(fz -> assertEquals(List.of("Fail[id=a]"), handler.calls));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void errorHandlerReceivesTheFailedEvent(boolean sync) {
        Separate errors = new Separate();
        fixture(sync, new OnlyFails(), errors).whenEvent(new Failed("a"))
                .expectThat(fz -> assertEquals(List.of("Failed[id=a]"), errors.calls));
    }

    private static TestFixture fixture(boolean sync, Object... handlers) {
        return sync ? TestFixture.create(handlers) : TestFixture.createAsync(handlers);
    }

    static class OnlyFails {
        @HandleCommand void handle(Fail command) { throw new IllegalStateException("boom"); }
        @HandleEvent void handle(Failed event) { throw new IllegalStateException("boom"); }
    }

    static class Separate {
        final List<String> calls = new CopyOnWriteArrayList<>();
        @HandleError void correct(Throwable error, @Trigger Fail command) { calls.add(String.valueOf(command)); }
        @HandleError void correct(Throwable error, @Trigger Failed event) { calls.add(String.valueOf(event)); }
    }

    static class SameClass {
        final List<String> calls = new CopyOnWriteArrayList<>();
        @HandleCommand void handle(Fail command) { throw new IllegalStateException("boom"); }
        @HandleError void correct(Throwable error, @Trigger Fail command) { calls.add(String.valueOf(command)); }
    }

    record Fail(String id) {}
    record Failed(String id) {}
}
