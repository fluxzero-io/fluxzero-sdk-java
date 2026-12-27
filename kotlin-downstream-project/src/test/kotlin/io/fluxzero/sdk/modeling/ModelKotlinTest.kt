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
                Fluxzero.loadGraph("owner", KotlinMemberOwner::class.java)
                    .assertAndApply(RenameMember("member", "after"))
                assertEquals("before", before.parts.single().name)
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
        TestFixture.create().given { _ -> Fluxzero.loadModel("note", KotlinMemberNote::class.java).update { before } }
            .whenExecuting { _ ->
                Fluxzero.loadModel("note", KotlinMemberNote::class.java).assertAndApply(RenameMember("member", "after"))
            }.expectNoErrors().expectThat { _ ->
                val after = Fluxzero.loadModel("note", KotlinMemberNote::class.java).get()
                assertEquals(listOf("after", "kept", "opened"), listOf(after.parts.single().name, after.name, after.history.single()))
            }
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
data class KotlinMemberOwner(@EntityId val id: String, @Member val parts: List<KotlinMember>) {
    val names by lazy { parts.map { it.name } }
}
@Model(searchable = false)
data class KotlinMemberNote(
    @EntityId val id: String = "note", @Member val parts: List<KotlinMember> = listOf(), val name: String = "") {
    val history = mutableListOf<String>()
    fun copy(id: String, parts: List<KotlinMember>) = KotlinMemberNote(id, parts, "reset")
}
data class KotlinMember(@EntityId val memberId: String, val name: String) {
    @Apply fun rename(command: RenameMember) = copy(name = command.name)
}
data class RenameMember(val memberId: String, val name: String)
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
