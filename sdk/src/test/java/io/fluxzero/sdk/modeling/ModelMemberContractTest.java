/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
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

import java.util.Collections;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.eventsourcing.InterceptApply;
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository;
import io.fluxzero.sdk.test.TestFixture;
import io.fluxzero.sdk.tracking.handling.PayloadParameterResolver;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.With;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelMemberContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sealedMemberSubtypesPlanTheirHandlersAndExternalAssertions(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreatePolymorphic("poly"), new SetAvailability("availability", true))
                .whenExecuting(fc -> {
                    Fluxzero.loadGraph("poly", PolymorphicOwner.class)
                            .assertAndApply(new RenamePart("first", "availability", "one"));
                    Fluxzero.loadGraph("poly", PolymorphicOwner.class)
                            .assertAndApply(new RenamePart("second", "availability", "two"));
                    Fluxzero.loadGraph("poly", PolymorphicOwner.class).assertAndApply(new AppendPart("first"));
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("poly"));
                    assertEquals(List.of(new FirstPart("first", "one!"), new SecondPart("second", "two")),
                                 Fluxzero.loadModel("poly", PolymorphicOwner.class).get().parts());
                    Fluxzero.assertAndApply(new SetAvailability("availability", false));
                    assertThrows(IllegalArgumentException.class, () -> Fluxzero.loadGraph("poly", PolymorphicOwner.class)
                            .assertAndApply(new RenamePart("first", "availability", "rejected")));
                    assertEquals(4, fc.eventStore().getEvents("poly").count());
                }).expectSuccessfulResult().expectNoErrors();
    }

    /** Such a part is replaced in its place. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberCanBecomeAnotherTypeOrGetAnotherId(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create())
                .givenCommands(new CreatePolymorphic("poly"), new SetAvailability("availability", true))
                .given(fc -> List.of(new BecomeSecond("first"), new NewPartId("second", "third"), new RenamePart("first", "availability", "one"),
                                     new RenamePart("third", "availability", "two"))
                        .forEach(update -> Fluxzero.loadModel("poly", PolymorphicOwner.class).assertAndApply(update)))
                .whenApplying(fc -> List.of(Fluxzero.loadModel("poly", PolymorphicOwner.class).get().parts(), rebuiltParts(fc)))
                .expectResult(result -> result.equals(Collections.nCopies(
                        2, List.of(new SecondPart("first", "one"), new SecondPart("third", "two")))))
                .expectNoErrors();
    }

    private static List<Part> rebuiltParts(Fluxzero fluxzero) {
        ((DefaultModelRepository) fluxzero.modelRepository()).invalidateModels(List.of("poly"));
        return Fluxzero.loadModel("poly", PolymorphicOwner.class).get().parts();
    }

    record BecomeSecond(String partId) {}
    record NewPartId(String partId, String nextId) {}

    @Model(searchable = false) record PolymorphicOwner(@EntityId String id, @Member List<Part> parts) {}
    @com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.CLASS)
    sealed interface Part permits FirstPart, SecondPart {
        @EntityId String partId();
        String name();
        @Apply default Part append(AppendPart event) {
            return this instanceof FirstPart ? new FirstPart(partId(), name() + "!")
                    : new SecondPart(partId(), name() + "!");
        }
    }
    record FirstPart(String partId, String name) implements Part {
        @Apply FirstPart rename(RenamePart event) { return new FirstPart(partId, event.name()); }
        @Apply Part become(BecomeSecond event) { return new SecondPart(partId, name); }
        @AssertLegal void check(RenamePart event, Graph<Availability> availability) {
            if (!availability.get().active()) { throw new IllegalArgumentException("unavailable"); }
        }
    }
    record SecondPart(String partId, String name) implements Part {
        @Apply SecondPart rename(RenamePart event) { return new SecondPart(partId, event.name()); }
        @Apply SecondPart identify(NewPartId event) { return new SecondPart(event.nextId(), name); }
    }
    record CreatePolymorphic(String id) {
        @Apply PolymorphicOwner create() {
            return new PolymorphicOwner(id, List.of(new FirstPart("first", "before"), new SecondPart("second", "before")));
        }
    }
    record RenamePart(String partId, String availabilityId, String name) {}
    record AppendPart(String partId) {}
    @Model(searchable = false) record Availability(@EntityId String availabilityId, boolean active) {}
    record SetAvailability(String availabilityId, boolean active) {
        @Apply Availability apply(@jakarta.annotation.Nullable Availability previous) {
            return new Availability(availabilityId, active);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMethodThatChangesItsOwnObjectCannotUpdateAMember(boolean async) {
        var fixture = async ? TestFixture.createAsync(Cabinet.class) : TestFixture.create(Cabinet.class);
        fixture.givenCommands(new OpenCabinet("cabinet")).whenExecuting(fc -> {
            Cabinet before = Fluxzero.loadModel("cabinet", Cabinet.class).get();
            for (Object update : List.of(new RenameFile("cabinet", "file", "after"), new Relabel("cabinet", "label", "after"))) {
                var error = assertThrows(IllegalStateException.class,
                                         () -> Fluxzero.loadModel("cabinet", Cabinet.class).assertAndApply(update));
                assertTrue(error.getMessage().contains("must be immutable"), error.getMessage());
            }
            for (boolean cached : new boolean[]{true, false}) {
                Cabinet cabinet = Fluxzero.loadModel("cabinet", Cabinet.class).get();
                Drawer drawer = (Drawer) cabinet.drawer();
                assertEquals("before", drawer.getFiles().getFirst().name());
                assertEquals("before", drawer.getLabel().text());
                assertEquals("before", drawer.getText());
                assertEquals(before, cabinet);
                if (cached) { fc.cache().clear(); }
            }
        }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelOfWhichAMemberOnlyHasASetterIsRefused(boolean async) {
        for (Class<?> type : List.of(Shelf.class, Closet.class)) {
            var atRegistration = assertThrows(IllegalStateException.class, () -> {
                var ignored = async ? TestFixture.createAsync(type) : TestFixture.create(type);
            });
            assertTrue(atRegistration.getMessage().contains("must be immutable"), atRegistration.getMessage());
            (async ? TestFixture.createAsync() : TestFixture.create()).whenExecuting(fc -> {
                var atFirstUse = assertThrows(IllegalStateException.class, () -> Fluxzero.loadModel("id", type));
                assertEquals(atRegistration.getMessage(), atFirstUse.getMessage());
            }).expectSuccessfulResult().expectNoErrors();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aModelCanHaveASetterNextToAWither(boolean async) {
        var fixture = async ? TestFixture.createAsync(Locker.class) : TestFixture.create(Locker.class);
        fixture.givenCommands(new OpenLocker("locker")).whenExecuting(fc -> {
            Locker before = Fluxzero.loadModel("locker", Locker.class).get();
            Fluxzero.assertAndApply(new RenameInLocker("locker", "file", "after"));
            assertEquals("before", before.getFile().name());
            for (boolean cached : new boolean[]{true, false}) {
                assertEquals("after", Fluxzero.loadModel("locker", Locker.class).get().getFile().name());
                if (cached) { fc.cache().clear(); }
            }
        }).expectSuccessfulResult().expectNoErrors();
    }

    @Test
    void aMethodThatOnlyLooksLikeASetterIsNoReasonToRefuseAModel() {
        TestFixture.create(Account.class).givenCommands(new OpenAccount("account", 1), new Configure("account", 2))
                .whenExecuting(fc -> {
                    fc.cache().clear();
                    assertEquals(2, Fluxzero.loadModel("account", Account.class).get().getSettings().level());
                }).expectSuccessfulResult().expectNoErrors()
                .andThen().whenCommand(new Configure("account", -1)).expectExceptionalResult(IllegalArgumentException.class);
    }

    @Model(searchable = false) @lombok.Value static class Account {
        @EntityId String accountId;
        @Member Settings settings;
        @Apply Account configure(Configure update) {
            settingsAllowed(update.settings());
            return new Account(accountId, update.settings());
        }
        void settingsAllowed(Settings settings) {
            if (settings.level() < 0) { throw new IllegalArgumentException("level"); }
        }
    }
    record Settings(@EntityId String settingsId, int level) {}
    record OpenAccount(String accountId, int level) {
        @Apply Account open() { return new Account(accountId, new Settings("settings", level)); }
    }
    record Configure(String accountId, Settings settings) {
        Configure(String accountId, int level) { this(accountId, new Settings("settings", level)); }
    }

    @Model(searchable = false) @Data @AllArgsConstructor static class Shelf {
        @EntityId String shelfId;
        @Member File file;
    }
    @Model(searchable = false) record Closet(@EntityId String closetId, @Member Drawer drawer) {}
    @Model(searchable = false) @Data @With @AllArgsConstructor static class Locker {
        @EntityId String lockerId;
        @Member File file;
    }
    record OpenLocker(String lockerId) {
        @Apply Locker open() { return new Locker(lockerId, new File("file", "before")); }
    }
    record RenameInLocker(String lockerId, String fileId, String name) {
        @Apply File rename(File file) { return new File(fileId, name); }
    }
    @Model(searchable = false) record Cabinet(@EntityId String cabinetId, @Member Compartment drawer) {}
    /** Hides the setter of its implementation, so that it is only found when a value is updated. */
    interface Compartment {}
    @Data @AllArgsConstructor static class Drawer implements Compartment {
        @EntityId String drawerId;
        @Member List<File> files;
        @Member Label label;
        String text;
        Drawer label(Label label) {
            this.label = label;
            this.text = label.text();
            return this;
        }
    }
    /** Its equality does not tell that it was changed. */
    @lombok.Value @EqualsAndHashCode(of = "labelId") static class Label { @EntityId String labelId; String text; String text() { return text; } }
    record File(@EntityId String fileId, String name) {}
    record OpenCabinet(String cabinetId) {
        @Apply Cabinet open() {
            return new Cabinet(cabinetId, new Drawer("drawer", List.of(new File("file", "before")),
                                                    new Label("label", "before"), "before"));
        }
    }
    /** Whatever its name is, a method that returns another object does not change its own. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWitherCanHaveTheNameOfASetter(boolean async) {
        var fixture = async ? TestFixture.createAsync(Hall.class) : TestFixture.create(Hall.class);
        fixture.givenCommands(new OpenHall("hall"), new Dim("hall", "lamp", 3), new Tune("hall", "radio", 4)).whenExecuting(fc -> {
            for (boolean cached : new boolean[]{true, false}) {
                assertEquals(new Hall("hall", new Lamp("lamp", 3), new Radio("radio", 4)),
                             Fluxzero.loadModel("hall", Hall.class).get());
                if (cached) { fc.cache().clear(); }
            }
        }).expectSuccessfulResult().expectNoErrors();
    }

    @Model(searchable = false) @lombok.Value static class Hall {
        @EntityId String hallId;
        @Member Lamp settings;
        @Member Radio radio;
        Hall settings(Lamp settings) { return new Hall(hallId, settings, radio); }
        Hall setRadio(Radio radio) { return new Hall(hallId, settings, radio); }
    }
    record Lamp(@EntityId String lampId, int level) {}
    record Radio(@EntityId String radioId, int channel) {}
    record OpenHall(String hallId) {
        @Apply Hall open() { return new Hall(hallId, new Lamp("lamp", 1), new Radio("radio", 1)); }
    }
    record Dim(String hallId, String lampId, int level) { @Apply Lamp dim(Lamp lamp) { return new Lamp(lampId, level); } }
    record Tune(String hallId, String radioId, int channel) { @Apply Radio tune(Radio radio) { return new Radio(radioId, channel); } }
    record RenameFile(String cabinetId, String fileId, String name) {
        @Apply File rename(File file) { return new File(fileId, name); }
    }
    record Relabel(String cabinetId, String labelId, String text) {
        @Apply Label relabel(Label label) { return new Label(labelId, text); }
    }

    /** Also if the update does not say in which child of the Model its member is. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSameUpdateCanChangeMembersOfDifferentChildren(boolean async) {
        var fixture = async ? TestFixture.createAsync(Street.class) : TestFixture.create(Street.class);
        fixture.givenCommands(new Build("street"), new Paint("street", "a", 1), new Paint("street", "b", 2),
                              new MoveToEven("street", "a"), new Paint("street", "a", 3),
                              // From now on two sides have this door, of which an update changes the first.
                              new AddDoor("street", "odd", "b"), new Paint("street", "b", 4))
                .whenExecuting(fc -> {
                    for (boolean cached : new boolean[]{true, false}) {
                        assertEquals(new Street("street", List.of(
                                             new Side("odd", List.of(new Door("b", 4))),
                                             new Side("even", List.of(new Door("b", 2), new Door("a", 3))))),
                                     Fluxzero.loadModel("street", Street.class).get());
                        if (cached) { fc.cache().clear(); }
                    }
                }).expectSuccessfulResult().expectNoErrors();
    }

    @Model(searchable = false) record Street(@EntityId String streetId, @Member List<Side> sides) {
        @Apply Street move(MoveToEven update) {
            Side odd = sides.getFirst(), even = sides.getLast();
            return new Street(streetId, List.of(
                    new Side("odd", List.of()), new Side("even", List.of(even.doors().getFirst(), odd.doors().getFirst()))));
        }
    }
    record Side(@EntityId String sideId, @Member List<Door> doors) {}
    record Door(@EntityId String doorId, int color) {
        @Apply Door paint(Paint update) { return new Door(doorId, update.color()); }
    }
    record Build(String streetId) {
        @Apply Street build() {
            return new Street(streetId, List.of(new Side("odd", List.of(new Door("a", 0))), new Side("even", List.of(new Door("b", 0)))));
        }
    }
    record Paint(String streetId, String doorId, int color) {}
    record MoveToEven(String streetId, String moved) {}
    record AddDoor(String streetId, String sideId, String doorId) { @Apply Door add() { return new Door(doorId, 0); } }

    /** An immutable value can be shared by several owners, so the value does not tell which member it is. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSameObjectCanBeAMemberOfDifferentOwners(boolean async) {
        Depot expected = new Depot("depot", List.of(new Section("a", List.of(new Crate("c", "a"))), new Section("b", List.of(new Crate("c", null))),
                                                    new Section("c", List.of(new Crate("d", "c")))),
                                   Map.of("left", new Crate("c", null), "right", new Crate("c", "right")));
        (async ? TestFixture.createAsync() : TestFixture.create()).registerHandlers(Depot.class)
                .givenCommands(new OpenDepot("depot"), new LabelCrate("depot", "d"), new LabelInSection("depot", "a", "c"),
                               new LabelSlot("depot", "right"))
                .whenApplying(fc -> {
                    Depot live = Fluxzero.loadModel("depot", Depot.class).get();
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("depot"));
                    return List.of(live, Fluxzero.loadModel("depot", Depot.class).get());
                }).expectResult(List.of(expected, expected));
    }

    @Model(searchable = false) record Depot(@EntityId String depotId, @Member List<Section> sections,
                                            @Member(idProperty = "slot") Map<String, Crate> slots) {}
    record Section(@EntityId String sectionId, @Member List<Crate> crates) {}
    record Crate(@EntityId String crateId, String label) {
        @Apply Crate label(LabelCrate update, Section section) { return new Crate(crateId, section.sectionId()); }
        @Apply Crate label(LabelInSection update, Section section) { return new Crate(crateId, section.sectionId()); }
        @Apply Crate label(LabelSlot update) { return new Crate(crateId, update.slot()); }
    }
    record OpenDepot(String depotId) {
        @Apply Depot open() {
            Crate crate = new Crate("c", null);
            return new Depot(depotId, List.of(new Section("a", List.of(crate)), new Section("b", List.of(crate)),
                                              new Section("c", List.of(new Crate("d", null)))),
                             new java.util.LinkedHashMap<>(Map.of("left", crate, "right", crate)));
        }
    }
    record LabelCrate(String depotId, String crateId) {}
    record LabelInSection(String depotId, String sectionId, String crateId) {}
    record LabelSlot(String depotId, String slot) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelsThatInheritAMemberEachUpdateItTheirOwnWay(boolean async) {
        (async ? TestFixture.createAsync() : TestFixture.create()).whenExecuting(fc -> {
            Fluxzero.loadModel("gate", Gate.class).update(gate -> new Gate("gate", new Door("door", 0)));
            Fluxzero.loadModel("shed", Shed.class).update(shed -> new Shed("shed", new Door("door", 0)));
            assertEquals(1, Fluxzero.loadModel("gate", Gate.class).assertAndApply(new Paint(null, "door", 1)).get().door.color());
            assertEquals(2, Fluxzero.loadModel("shed", Shed.class).assertAndApply(new Paint(null, "door", 2)).get().door.color());
        }).expectSuccessfulResult().expectNoErrors();
    }

    @AllArgsConstructor static abstract class Building { @Member final Door door; }
    @Model(searchable = false) static class Gate extends Building {
        @EntityId final String gateId;
        Gate(String gateId, Door door) { super(door); this.gateId = gateId; }
        Gate withDoor(Door door) { return new Gate(gateId, door); }
    }
    @Model(searchable = false) static class Shed extends Building {
        @EntityId final String shedId;
        Shed(String shedId, Door door) { super(door); this.shedId = shedId; }
        Shed withDoor(Door door) { return new Shed(shedId, door); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preexistingHistoryUsesCorrectedMemberSemanticsWithoutAnOptIn(boolean async) {
        var fixture = async ? TestFixture.createAsync(Combined.class) : TestFixture.create(Combined.class);
        fixture.givenModelEvents("combined", Combined.class,
                                new CreateCombined("combined"), new RenameCombined("combined", "item", "replayed"))
                .whenExecuting(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("combined"));
                    assertEquals(new Combined("combined", List.of(new Item("item", "replayed")), 1, "replayed"),
                                 Fluxzero.loadModel("combined", Combined.class).get());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void multipleOwnersCannotSilentlyChooseOneMemberInterceptor(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"), new CreateOtherOwner("other"))
                .whenExecuting(fc -> {
                    var failure = assertThrows(IllegalStateException.class, () -> Fluxzero.assertAndApply(
                            new RewriteBoth(new OwnerId("owner"), new OtherOwnerId("other"), "item")));
                    assertTrue(failure.getMessage().contains("Multiple Model owners"));
                    assertEquals(1, fc.eventStore().getEvents("owner").count());
                    assertEquals(1, fc.eventStore().getEvents("other").count());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    /** The other Model is only read, although a member of it has methods for the update as well. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateThroughAGraphOnlyUsesTheMembersOfItsModel(boolean async) {
        var update = new RenameBoth(new OwnerId("owner"), new OtherOwnerId("other"), "item", "after");
        (async ? TestFixture.createAsync() : TestFixture.create())
                .givenCommands(new CreateOwner("owner"), new CreateOtherOwner("other"))
                .whenExecuting(fc -> Fluxzero.loadModel("owner", Owner.class).assertAndApply(update))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals("after!", Fluxzero.loadModel("owner", Owner.class).get().items().getFirst().name());
                    assertEquals("before", Fluxzero.loadModel("other", OtherOwner.class).get().item().name());
                });
    }

    record RenameBoth(OwnerId ownerId, OtherOwnerId otherOwnerId, String itemId, String name) {
        @AssertLegal void check(OtherOwner other) { assertEquals("before", other.item().name()); }

        @Apply Item apply(Item item) { return new Item(item.itemId(), name); }
    }

    @Model(searchable = false)
    record OtherOwner(@EntityId String id, @Member Item item) {}
    static final class OtherOwnerId extends Id<OtherOwner> { OtherOwnerId(String id) { super(id); } }
    record CreateOtherOwner(String id) {
        @Apply OtherOwner create() { return new OtherOwner(id, new Item("item", "before")); }
    }
    record RewriteBoth(OwnerId ownerId, OtherOwnerId otherOwnerId, String itemId) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parameterizedSingletonKeepsItsOwnHandlers(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateGeneric("generic"))
                .whenExecuting(fc -> Fluxzero.loadGraph("generic", GenericOwner.class)
                        .assertAndApply(new RenameBox("box", "after")))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("generic"));
                    assertEquals(new Box<>("box", "after", "content"),
                                 Fluxzero.loadModel("generic", GenericOwner.class).get().box());
                });
    }

    @Model(searchable = false)
    record GenericOwner(@EntityId String id, @Member Box<String> box) {}
    record Box<T>(@EntityId String boxId, String name, T content) {
        @Apply Box<T> rename(RenameBox event) { return new Box<>(boxId, event.name(), content); }
    }
    record CreateGeneric(String id) {
        @Apply GenericOwner create() { return new GenericOwner(id, new Box<>("box", "before", "content")); }
    }
    record RenameBox(String boxId, String name) {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void payloadAssertionCanInspectAMemberWithoutItsOwnHandlers(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateMap("map"))
                .given(fc -> Fluxzero.loadGraph("map", MapOwner.class).assertAndApply(new AddMapped("key", "value")))
                .whenExecuting(fc -> {
                    assertEquals("data-only member guard", assertThrows(IllegalArgumentException.class,
                            () -> Fluxzero.loadGraph("map", MapOwner.class)
                                    .assertAndApply(new GuardMapped("key"))).getMessage());
                    assertEquals("entity-wrapped member guard", assertThrows(IllegalArgumentException.class,
                            () -> Fluxzero.loadGraph("map", MapOwner.class)
                                    .assertAndApply(new GuardMappedEntity("key"))).getMessage());
                    assertEquals(2, fc.eventStore().getEvents("map").count());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    record GuardMapped(String key) {
        @AssertLegal void check(Mapped member) { throw new IllegalArgumentException("data-only member guard"); }
        @Apply MapOwner apply(MapOwner owner) { return new MapOwner(owner.id(), Map.of(), owner.copies()); }
    }
    record GuardMappedEntity(String key) {
        @AssertLegal void check(Entity<Mapped> member) {
            assertEquals("value", member.get().value());
            throw new IllegalArgumentException("entity-wrapped member guard");
        }
        @Apply MapOwner apply(MapOwner owner) { return new MapOwner(owner.id(), Map.of(), owner.copies()); }
    }

    @Test
    void automaticMemberFactoriesRespectModelAndApplyOverrides() {
        var compiler = new MutationPlan.Compiler(List.of(new PayloadParameterResolver()));
        var catalog = new MutationPlan.Catalog(compiler, AutomaticModelHandling.ENABLED);
        catalog.register(ManualOwner.class);
        assertFalse(catalog.get(AddManual.class).automatic());
        assertTrue(catalog.get(EnabledAddManual.class).automatic());
        assertTrue(catalog.get(AddManual.class, ManualOwner.class).commit());
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void embeddedMemberApplyUpdatesItsImmutableModelOwner(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> Fluxzero.loadGraph("owner", Owner.class)
                        .assertAndApply(new RenameItem("item", "after")))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    assertEquals(List.of(new Item("item", "after")), Fluxzero.loadModel("owner", Owner.class).get().items());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("owner"));
                    assertEquals(List.of(new Item("item", "after")), Fluxzero.loadModel("owner", Owner.class).get().items());
                    assertEquals(2, fc.eventStore().getEvents("owner").count());
                    assertEquals(0, fc.eventStore().getEvents("item").count());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberCreationDeletionAndRootApplyComposeWithoutMutatingOldValues(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> {
                    Owner original = Fluxzero.loadModel("owner", Owner.class).get();
                    Fluxzero.loadGraph("owner", Owner.class).assertAndApply(new AddItem("second", "added"));
                    assertEquals(List.of(new Item("item", "before")), original.items());
                    assertEquals(2, Fluxzero.loadModel("owner", Owner.class).get().items().size());
                    Fluxzero.loadGraph("owner", Owner.class).assertAndApply(new RemoveItem("item"));
                }).expectSuccessfulResult().expectNoErrors()
                .andThen().whenExecuting(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("owner"));
                    assertEquals(List.of(new Item("second", "added")), Fluxzero.loadModel("owner", Owner.class).get().items());
                    assertEquals(3, fc.eventStore().getEvents("owner").count());
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberAndRootApplyEachRunOnceAndReplayTogether(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateCombined("combined"))
                .whenExecuting(fc -> Fluxzero.loadGraph("combined", Combined.class)
                        .assertAndApply(new RenameItem("item", "after")))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    Combined expected = new Combined("combined", List.of(new Item("item", "after")), 1, "after");
                    assertEquals(expected, Fluxzero.loadModel("combined", Combined.class).get());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("combined"));
                    assertEquals(expected, Fluxzero.loadModel("combined", Combined.class).get());
                    assertEquals(2, fc.eventStore().getEvents("combined").count());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberBeforeAndAfterAssertionsRejectAtomically(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> {
                    assertThrows(IllegalArgumentException.class, () -> Fluxzero.loadGraph("owner", Owner.class)
                            .assertAndApply(new RenameItem("item", "forbidden")));
                    assertThrows(IllegalArgumentException.class, () -> Fluxzero.loadGraph("owner", Owner.class)
                            .assertAndApply(new RenameItem("item", "invalid-after")));
                    assertEquals(List.of(new Item("item", "before")), Fluxzero.loadModel("owner", Owner.class).get().items());
                    assertEquals(1, fc.eventStore().getEvents("owner").count());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mapIdPropertyAndCustomWitherSurviveColdReplay(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateMap("map"))
                .whenExecuting(fc -> Fluxzero.loadGraph("map", MapOwner.class)
                        .assertAndApply(new AddMapped("key", "value")))
                .expectSuccessfulResult().expectNoErrors()
                .expectThat(fc -> {
                    MapOwner expected = new MapOwner("map", Map.of("key", new Mapped("key", "value")), 1);
                    assertEquals(expected, Fluxzero.loadModel("map", MapOwner.class).get());
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("map"));
                    assertEquals(expected, Fluxzero.loadModel("map", MapOwner.class).get());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredMemberHandlersCanHandleCommandsDirectly(boolean async) {
        var fixture = async ? TestFixture.createAsync(Owner.class) : TestFixture.create(Owner.class);
        fixture.givenCommands(new CreateOwner("owner"))
                .whenCommand(new RenameItem(new OwnerId("owner"), "item", "tracked"))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new RenameItem(new OwnerId("owner"), "item", "tracked"))
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("owner"));
                    assertEquals(List.of(new Item("item", "tracked")), Fluxzero.loadModel("owner", Owner.class).get().items());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void singletonReplacementAndRemovalReconstructTheOwner(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateSingleton("single"))
                .whenExecuting(fc -> {
                    SingleOwner before = Fluxzero.loadModel("single", SingleOwner.class).get();
                    Fluxzero.loadGraph("single", SingleOwner.class).assertAndApply(new RenameItem("item", "after"));
                    assertEquals(new Item("item", "after"), Fluxzero.loadModel("single", SingleOwner.class).get().item());
                    assertEquals(new Item("item", "before"), before.item());
                    Fluxzero.loadGraph("single", SingleOwner.class).assertAndApply(new RemoveItem("item"));
                }).expectSuccessfulResult().expectNoErrors()
                .andThen().whenExecuting(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("single"));
                    assertEquals(new SingleOwner("single", null), Fluxzero.loadModel("single", SingleOwner.class).get());
                }).expectSuccessfulResult().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentOwnerAndDuplicateMemberAreNotSuccessfulNoOps(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> {
                    assertThrows(Entity.NOT_FOUND_EXCEPTION.getClass(), () -> Fluxzero.loadGraph("missing", Owner.class)
                            .assertAndApply(new RenameItem("item", "after")));
                    assertThrows(Entity.ALREADY_EXISTS_EXCEPTION.getClass(), () -> Fluxzero.loadGraph("owner", Owner.class)
                            .assertAndApply(new AddItem("item", "duplicate")));
                    assertEquals(1, fc.eventStore().getEvents("owner").count());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void payloadAndMissingMemberAssertionsAreNotSkipped(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> {
                    assertThrows(IllegalArgumentException.class, () -> Fluxzero.loadGraph("owner", Owner.class)
                            .assertAndApply(new ForbiddenRename("item")));
                    assertThrows(IllegalArgumentException.class, () -> Fluxzero.loadGraph("owner", Owner.class)
                            .assertAndApply(new AddItem("blocked", "new")));
                    assertEquals(List.of(new Item("item", "before")), Fluxzero.loadModel("owner", Owner.class).get().items());
                    assertEquals(1, fc.eventStore().getEvents("owner").count());
                }).expectSuccessfulResult().expectNoEvents().expectNoErrors();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void embeddedInterceptorRewritesBeforeValidationAndApply(boolean async) {
        var fixture = async ? TestFixture.createAsync() : TestFixture.create();
        fixture.givenCommands(new CreateOwner("owner"))
                .whenExecuting(fc -> Fluxzero.loadGraph("owner", Owner.class).assertAndApply(new Rewrite("item")))
                .expectSuccessfulResult().expectNoErrors()
                .expectEvents(new RenameItem("item", "intercepted"))
                .expectThat(fc -> {
                    ((DefaultModelRepository) fc.modelRepository()).invalidateModels(List.of("owner"));
                    assertEquals(List.of(new Item("item", "intercepted")), Fluxzero.loadModel("owner", Owner.class).get().items());
                });
    }

    @Model(searchable = false)
    record Owner(@EntityId String id, @Member List<Item> items) {}

    record Item(@EntityId String itemId, String name) {
        @Apply
        Item apply(RenameItem event) { return new Item(itemId, event.name()); }
        @Apply Item apply(RenameCombined event) { return new Item(itemId, event.name()); }
        @Apply Item apply(RemoveItem event) { return null; }
        @InterceptApply RenameItem rewrite(Rewrite event) { return new RenameItem(itemId, "intercepted"); }
        @InterceptApply RenameItem rewrite(RewriteBoth event) { return new RenameItem(itemId, "intercepted"); }
        @InterceptApply RenameBoth rewrite(RenameBoth event) {
            return event.name().endsWith("!") ? event
                    : new RenameBoth(event.ownerId(), event.otherOwnerId(), itemId, event.name() + "!");
        }
        @AssertLegal static void createAllowed(AddItem event) {
            if (event.itemId().equals("blocked")) { throw new IllegalArgumentException("missing member guard"); }
        }
        @AssertLegal void before(RenameItem event) {
            if (event.name().equals("forbidden")) { throw new IllegalArgumentException("before"); }
        }
        @AssertLegal(afterHandler = true) void after(RenameItem event) {
            if (name.equals("invalid-after")) { throw new IllegalArgumentException("after"); }
        }
    }

    @Model(searchable = false)
    record Combined(@EntityId String id, @Member List<Item> items, int updates, String seen) {
        @Apply Combined apply(RenameItem event) { return new Combined(id, items, updates + 1, items.getFirst().name()); }
        @Apply Combined apply(RenameCombined event) { return new Combined(id, items, updates + 1, items.getFirst().name()); }
    }
    record RenameCombined(String id, String itemId, String name) {}
    record CreateCombined(String id) {
        @Apply Combined apply() { return new Combined(id, List.of(new Item("item", "before")), 0, "before"); }
    }

    record AddItem(String itemId, String name) {
        @Apply Item apply() { return new Item(itemId, name); }
    }
    record RemoveItem(String itemId) {}
    record Rewrite(String itemId) {}
    record ForbiddenRename(String itemId) {
        @AssertLegal void check(Item item) { throw new IllegalArgumentException("payload member guard"); }
        @Apply Item apply(Item item) { return new Item(item.itemId(), "should-not-commit"); }
    }

    @Model(searchable = false)
    record MapOwner(@EntityId String id, @Member(idProperty = "key", wither = "replaceEntries") Map<String, Mapped> entries,
                    int copies) {
        MapOwner replaceEntries(Map<String, Mapped> entries) { return new MapOwner(id, entries, copies + 1); }
    }
    record Mapped(String key, String value) {}
    record AddMapped(String key, String value) {
        @Apply Mapped apply() { return new Mapped(key, value); }
    }
    record CreateMap(String id) {
        @Apply MapOwner apply() { return new MapOwner(id, Map.of(), 0); }
    }

    @Model(searchable = false, automaticHandling = AutomaticModelHandling.DISABLED)
    record ManualOwner(@EntityId String id, @Member List<Mapped> entries) {}
    record AddManual(String id, String key) {
        @Apply Mapped apply() { return new Mapped(key, "value"); }
    }
    record EnabledAddManual(String id, String key) {
        @Apply(automaticHandling = AutomaticModelHandling.ENABLED)
        Mapped apply() { return new Mapped(key, "value"); }
    }

    static final class OwnerId extends Id<Owner> { OwnerId(String id) { super(id); } }
    record RenameItem(OwnerId ownerId, String itemId, String name) {
        RenameItem(String itemId, String name) { this(null, itemId, name); }
    }
    @Model(searchable = false)
    record SingleOwner(@EntityId String id, @Member Item item) {}
    record CreateSingleton(String id) {
        @Apply SingleOwner apply() { return new SingleOwner(id, new Item("item", "before")); }
    }
    record CreateOwner(String id) {
        @Apply
        Owner apply() { return new Owner(id, List.of(new Item("item", "before"))); }
    }
}
