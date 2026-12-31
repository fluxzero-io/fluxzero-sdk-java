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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.eventsourcing.AssertCurrent;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import jakarta.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class ModelAfterHandlerTest {
    static final List<String> calls = new CopyOnWriteArrayList<>();
    TestFixture fixture;

    TestFixture fixture(boolean async) {
        calls.clear();
        fixture = async ? TestFixture.createAsync(Counter.class, Container.class) : TestFixture.create(Counter.class, Container.class);
        return fixture.givenCommands(new Seed("counter", "document"));
    }

    @AfterEach void close() { if (fixture != null) fixture.getFluxzero().close(); }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aRuleAfterTheDeletionOfAChildSeesTheParent(boolean async) {
        fixture(async).givenCommands(new CreateShelf("shelf", 1), new CreateBook("book", "shelf"),
                        new CreateBook("last", "shelf"))
                .whenCommand(new TakeBook("book")).expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> assertEquals(0, Fluxzero.loadModel("shelf", Shelf.class).get().spare()))
                .andThen().whenCommand(new TakeBook("last"))
                .expectExceptionalResult((IllegalCommandException error) -> error.getMessage().equals("Shelf would be empty"))
                .expectNoEvents();
        assertEquals(List.of("shelf:0", "guard:0:absent", "shelf:-1"), calls);
    }
    @Model record Shelf(@EntityId String shelfId, int spare) {}
    @Model record Book(@EntityId String bookId, @Parent(Shelf.class) String shelfId) {}
    record CreateShelf(String shelfId, int spare) { @Apply Shelf apply() { return new Shelf(shelfId, spare); } }
    record CreateBook(String bookId, String shelfId) { @Apply Book apply() { return new Book(bookId, shelfId); } }
    record TakeBook(String bookId, @AssertLegal ShelfGuard guard) {
        TakeBook(String bookId) { this(bookId, new ShelfGuard()); }
        @Apply Book take(Book book) { return null; }
        @Apply Shelf release(Shelf shelf) { return new Shelf(shelf.shelfId(), shelf.spare() - 1); }
        @AssertLegal(afterHandler = true, priority = 1) void after(Shelf shelf) {
            calls.add("shelf:" + shelf.spare());
            if (shelf.spare() < 0) { throw new IllegalCommandException("Shelf would be empty"); }
        }
    }
    record ShelfGuard() {
        @AssertLegal(afterHandler = true) void after(Shelf shelf, @Nullable Book book) {
            calls.add("guard:" + shelf.spare() + (book == null ? ":absent" : ":present"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void retainedOutputsAreNotCheckedTwiceAndSeeLaterChanges(boolean async) {
        fixture(async).whenCommand(new RetainAndRepair("counter"))
                .expectSuccessfulResult().expectNoErrors();
        assertEquals(List.of("retained:2"), calls);
    }

    @Model record Container(@EntityId String containerId, @Member Part part) {}
    record Part(@EntityId String partId, int value) {
        @Apply Part apply(SetMember command) { return new Part(partId, command.value()); }
        @AssertLegal(afterHandler = true) void after(SetMember command) {
            assertEquals(2, value); calls.add("member:" + command.value() + ":" + value);
        }
    }
    record SetMember(String containerId, String partId, int value) {}

    @Model record Counter(@EntityId String counterId, int value) {
        @AssertLegal(afterHandler = true)
        void issued(Advance action) {
            Document document = Fluxzero.loadGraph(action.documentId(), Document.class).get();
            if (!document.issued()) throw new IllegalCommandException("Document must be issued");
            calls.add("counter:" + value + ":issued");
        }
    }
    @Model record Document(@EntityId String documentId, boolean issued) {}
    record Seed(String counterId, String documentId) {
        @Apply Counter counter() { return new Counter(counterId, 0); }
        @Apply Document document() { return new Document(documentId, false); }
    }
    record Advance(String counterId, String documentId) {
        @AssertLegal void before(Counter counter) { calls.add("before:" + counter.value()); }
        @Apply Counter apply(Counter counter) { return new Counter(counterId, counter.value() + 1); }
        @AssertLegal(afterHandler = true)
        Object after(Counter counter, Document document, Metadata metadata) {
            if (!document.issued()) throw new IllegalCommandException("Document must be issued");
            assertEquals("advance", metadata.get("part"));
            calls.add("payload:" + counter.value() + ":issued");
            return new FinalGuard();
        }
    }
    record FinalGuard() {
        @AssertLegal(afterHandler = true) void after(Advance source, Counter counter, Document document) {
            assertEquals("counter", source.counterId());
            assertTrue(document.issued());
            calls.add("nested:" + counter.value() + ":issued");
        }
    }
    record RetainAndRepair(String counterId) {
        @InterceptApply List<?> split() { return List.of(new Retained(counterId), new PlainValue(counterId, 2)); }
    }
    record Retained(String counterId) {
        @InterceptApply(assertCurrent = AssertCurrent.ENABLED) Object retain() { return this; }
        @Apply Counter apply(Counter counter) { return new Counter(counterId, -1); }
        @AssertLegal(afterHandler = true) void after(Counter counter) {
            assertEquals(2, counter.value()); calls.add("retained:" + counter.value());
        }
    }
    record PlainValue(String counterId, int value) {
        @Apply Counter apply(Counter counter) { return new Counter(counterId, value); }
    }
}
