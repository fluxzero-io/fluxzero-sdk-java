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
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.HandleEvent;
import jakarta.annotation.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Graph that an event handler obtains is bound to the state its event produced. It reports that state index from
 * the start, whether it is injected or loaded by ID, and before any value has been read.
 */
class GraphHandlerBoundaryStateIndexTest {

    record Seen(String name, long injected, long untyped, long typed, long current, long afterRead) {
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loadedGraphReportsTheEventBoundaryBeforeItsFirstRead(boolean async) {
        var seen = new CopyOnWriteArrayList<Seen>();
        Object handler = new Object() {
            @HandleEvent
            void observe(SetItem event, Graph<Item> injected) {
                long injectedIndex = injected.stateIndex();
                long untyped = Fluxzero.loadGraph(event.itemId()).stateIndex();
                Graph<Item> typed = Fluxzero.loadGraph(event.itemId(), Item.class);
                long typedIndex = typed.stateIndex();
                long current = Fluxzero.loadCurrentGraph(event.itemId(), Item.class).stateIndex();
                assertEquals(event.name(), typed.get().name());
                seen.add(new Seen(event.name(), injectedIndex, untyped, typedIndex, current, typed.stateIndex()));
            }
        };
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .givenCommands(new SetItem("item", "first"), new SetItem("item", "second"))
                .whenCommand(new SetItem("item", "third"))
                .expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of("first", "second", "third"), seen.stream().map(Seen::name).toList());
                    long previous = -1L;
                    for (Seen s : seen) {
                        assertTrue(s.injected() > previous, "state index of " + s.name() + " must advance: " + seen);
                        assertEquals(s.injected(), s.afterRead(), "after the first read of " + s.name());
                        assertEquals(s.injected(), s.untyped(), "untyped loadGraph before its first read: " + s.name());
                        assertEquals(s.injected(), s.typed(), "typed loadGraph before its first read: " + s.name());
                        assertTrue(s.current() >= s.injected(), "current Graph of " + s.name());
                        previous = s.injected();
                    }
                });
    }

    @Model
    record Item(@EntityId String itemId, String name) {
    }

    record SetItem(String itemId, String name) {
        @Apply
        Item apply(@Nullable Item current) {
            return new Item(itemId, name);
        }
    }
}
