package io.fluxzero.sdk.modeling

import io.fluxzero.sdk.Fluxzero
import io.fluxzero.sdk.persisting.eventsourcing.Apply
import io.fluxzero.sdk.persisting.repository.DefaultModelRepository
import io.fluxzero.sdk.persisting.search.Search
import io.fluxzero.sdk.persisting.search.Searchable
import io.fluxzero.sdk.test.TestFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ModelKotlinTest {
    @Test
    fun collectionParentsUseTheElementType() {
        val edges = EntityMetadata.of(KotlinSharedChild::class.java)
            .parentRelationships("child", KotlinSharedChild("child", setOf("first", "second")))
        assertEquals(setOf("first", "second"), edges.map { it.parentId() }.toSet())
        assertTrue(edges.all { it.parentType() == KotlinModel::class.java })
    }

    @Model
    data class KotlinSharedChild(@EntityId val id: String,
        @get:Parent(value = KotlinModel::class, pathInParent = "shared", deleteOnParentDeletion = false)
        val parents: Set<String>)

    @Test
    fun parentSearchExclusionIsIndependentOfModelSearch() {
        val metadata = EntityMetadata.of(KotlinExcludedChild::class.java)
        assertTrue(metadata.isSearchable)
        assertTrue(metadata.participatesInGraphComposition())
        assertEquals(false, metadata.parentReferences().single().propagateSearch())
    }

    @Model(searchable = true)
    data class KotlinExcludedChild(@EntityId val id: String,
        @Parent(value = KotlinModel::class, pathInParent = "excluded", propagateSearch = false) val parent: String)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun embeddedMemberUpdatesUseKotlinCopyAndReplay(async: Boolean) {
        val fixture = if (async) TestFixture.createAsync() else TestFixture.create()
        fixture.givenCommands(CreateMemberOwner("owner"))
            .whenExecuting { _ ->
                val before = Fluxzero.loadModel("owner", KotlinMemberOwner::class.java).get()
                assertEquals(listOf("before"), before.names)
                Fluxzero.loadGraph("owner", KotlinMemberOwner::class.java)
                    .assertAndApply(RenameMember("member", "after"))
                assertEquals("before", before.parts.single().name)
                val after = Fluxzero.loadModel("owner", KotlinMemberOwner::class.java).get()
                assertEquals(listOf("after"), after.names)
            }.expectSuccessfulResult().expectNoErrors()
            .expectThat { fc ->
                (fc.modelRepository() as DefaultModelRepository).invalidateModels(listOf("owner"))
                assertEquals(KotlinMemberOwner("owner", listOf(KotlinMember("member", "after"))),
                    Fluxzero.loadModel("owner", KotlinMemberOwner::class.java).get())
                assertEquals(2L, fc.eventStore().getEvents("owner").count())
                assertEquals(0L, fc.eventStore().getEvents("member").count())
            }
    }

    /** The `copy` of a data class does not keep what is in its body, and another `copy` may do anything. */
    @Test
    fun aMemberUpdateKeepsTheRestOfADataClass() {
        val before = KotlinMemberNote(parts = listOf(KotlinMember("member", "before")), name = "kept")
        before.history.add("opened")
        before.remarks.add("kept")
        TestFixture.create().given { _ -> Fluxzero.loadModel("note", KotlinMemberNote::class.java).update { before } }
            .whenExecuting { _ ->
                Fluxzero.loadModel("note", KotlinMemberNote::class.java).assertAndApply(RenameMember("member", "after"))
            }.expectNoErrors().expectThat { _ ->
                val after = Fluxzero.loadModel("note", KotlinMemberNote::class.java).get()
                assertEquals(listOf("after", "kept", "opened"), listOf(after.parts.single().name, after.name, after.history.single()))
                assertEquals(listOf("kept"), after.remarks)
            }
    }

    /** Neither the list of a builder nor the state of a lazy property is data that is lost when a Model is stored. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun builtListsAndLazyPropertiesDoNotKeepAModelFromBeingRebuilt(async: Boolean) {
        val fixture = if (async) TestFixture.createAsync() else TestFixture.create()
        fixture.givenCommands(AddGeneratedLine("basket"), AddGeneratedLine("basket"),
                CountLines("tally", "basket"), CountLines("tally", "basket"))
            .whenExecuting { fc ->
                val live = Fluxzero.loadModel("basket", KotlinBasket::class.java).get()
                assertEquals(2, live.size)
                assertEquals(live.lines, live.sorted)
                fc.cache().clear()
                val rebuilt = Fluxzero.loadModel("basket", KotlinBasket::class.java).get()
                assertEquals(live, rebuilt)
                assertEquals(live.sorted, rebuilt.sorted)
                val tally = Fluxzero.loadModel("tally", KotlinTally::class.java).get()
                assertEquals(listOf(0, 2, 2), tally.counts)
                assertEquals(mapOf("first" to "changed", "last" to "2"), tally.labels)
                assertEquals(setOf(0, 2), tally.sizes)
            }.expectSuccessfulResult().expectNoErrors()
    }

    @Test
    fun graphStrictnessUsesAnImmutableViewAndBooleanGetter() {
        TestFixture.create().whenExecuting { _ ->
            val graph = Fluxzero.loadGraph("unloaded", KotlinModel::class.java)
            val strict = graph.strict(true)
            assertTrue(strict.isStrict)
            assertFalse(graph.isStrict)
            assertFalse(strict.strict(false).isStrict)
            assertTrue(strict.isStrict)
        }.expectSuccessfulResult().expectNoErrors()
    }

    @Test
    fun discoversModelsFromKaptWithoutRegisterType() {
        assertTrue(ModelTypes.discover().contains(io.fluxzero.models.KotlinDiscoveredModel::class.java))
    }

    @Test
    fun modelApiIsAvailableToKotlinProjects() {
        val annotation = KotlinModel::class.java.getAnnotation(Model::class.java)

        assertNotNull(annotation)
        assertContentEquals(arrayOf(ModelPersistence.DOCUMENT), annotation.persistence)
        assertEquals("kotlin-models", annotation.searchSettings.collection)
        assertEquals(1, KotlinModel("model", emptyList()).rename(RenameKotlinModel("new")).parts.size)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun searchesHeterogeneousCollectionsWithExplicitAndTargetTypes(async: Boolean) {
        val fixture = if (async) TestFixture.createAsync() else TestFixture.create()
        fixture.givenDocument(SearchAlpha("alpha"))
            .givenDocument(SearchBeta("beta"))
            .whenExecuting { _ ->
                val expected = listOf("SearchAlpha", "SearchBeta")
                val search: Search<Any> = Fluxzero.search(SearchAlpha::class.java, SearchBeta::class.java)
                assertEquals(expected, search.fetchAll().map { it.javaClass.simpleName }.sorted())
                assertEquals(expected, Fluxzero.search<Any>(SearchAlpha::class.java, "search-beta")
                    .fetchAsync(10).join().map { it.javaClass.simpleName }.sorted())
                assertEquals(expected, Fluxzero.search<Any>("search-alpha", "search-beta")
                    .stream().map { it.javaClass.simpleName }.sorted().toList())
                assertEquals("alpha", Fluxzero.search(SearchAlpha::class.java).fetchFirstOrNull().id)
                assertEquals(listOf(SearchAlpha("alpha")),
                    Fluxzero.search<SearchAlpha>(SearchAlpha::class.java, "archive").fetchAll())
            }.expectSuccessfulResult().expectNoErrors()
    }

    @Suppress("unused")
    private fun typedGraphSearch(): List<Graph<KotlinModel>> {
        return Fluxzero.searchGraph(KotlinModel::class.java).fetchAll()
    }
}

@Model(searchable = false)
data class KotlinMemberOwner(@EntityId val id: String, @Member var parts: List<KotlinMember>,
                             val label: KotlinLabel = KotlinLabel("label"), internal val note: String = "note") {
    val names by lazy { parts.map { it.name } }
}
@JvmInline value class KotlinLabel(val text: String)
@Model(searchable = false)
data class KotlinMemberNote(
    @EntityId val id: String = "note", @Member val parts: List<KotlinMember> = listOf(), val name: String = "") {
    val history = mutableListOf<String>()
    val remarks by lazy { mutableListOf<String>() }
    fun copy(id: String, parts: List<KotlinMember>) = KotlinMemberNote(id, parts, "reset")
}
data class KotlinMember(@EntityId val memberId: String, val name: String) {
    @Apply fun rename(command: RenameMember) = copy(name = command.name)
}
data class RenameMember(val memberId: String, val name: String)
class KotlinSizes(val owner: String) : java.util.TreeSet<Int>()
@Model(searchable = false)
data class KotlinBasket(@EntityId val basketId: String, val lines: List<String>) {
    val size by lazy { lines.size }
    val sorted by lazy { lines.sorted() }
    val pattern by lazy { Regex(lines.joinToString("|")) }
}
data class AddGeneratedLine(val basketId: String) {
    @Apply fun apply(basket: KotlinBasket?) = KotlinBasket(basketId, buildList {
        addAll(basket?.lines.orEmpty())
        add(Fluxzero.generateId())
    })
}
/** Its collections do not only follow from the constructor, so that they have to be kept. */
@Model(searchable = false)
data class KotlinTally(@EntityId val tallyId: String, val updates: Int) {
    val counts by lazy { mutableListOf(0) }
    val labels by lazy { mutableMapOf("first" to "default") }
    val sizes by lazy { KotlinSizes(tallyId).apply { add(0) } }
}
data class CountLines(val tallyId: String, val basketId: String) {
    @Apply fun apply(tally: KotlinTally?, basket: KotlinBasket) = KotlinTally(tallyId, (tally?.updates ?: 0) + 1).apply {
        counts += tally?.counts.orEmpty().drop(1) + basket.size
        labels += mapOf("first" to "changed", "last" to "${basket.size}")
        sizes += basket.size
    }
}
data class CreateMemberOwner(val id: String) {
    @Apply fun create() = KotlinMemberOwner(id, listOf(KotlinMember("member", "before")))
}

@Model(searchable = true, persistence = [ModelPersistence.DOCUMENT], searchSettings = SearchSettings(collection = "kotlin-models"))
data class KotlinModel(
    @EntityId val id: String,
    @Member val parts: List<KotlinModelPart>,
) {
    @Apply
    fun rename(command: RenameKotlinModel): KotlinModel {
        return copy(parts = listOf(KotlinModelPart(command.value)))
    }
}

data class KotlinModelPart(@EntityId val id: String)

data class RenameKotlinModel(val value: String)

@Model(searchable = false)
data class KotlinParent(@EntityId val id: KotlinParentId)

class KotlinParentId(id: String) : Id<KotlinParent>(id, "kotlin-parent-")

@Model(searchable = false)
data class KotlinChild(
    @EntityId val id: String,
    @Parent(pathInParent = "children") val parentId: KotlinParentId,
    @Parent(value = KotlinParent::class, pathInParent = "externalChildren") val externalParentId: String,
)

@Searchable(collection = "search-alpha")
data class SearchAlpha(@EntityId val id: String)

@Searchable(collection = "search-beta")
data class SearchBeta(@EntityId val id: String)
