package io.fluxzero.sdk.common.serialization.jackson

import io.fluxzero.sdk.test.TestFixture
import io.fluxzero.sdk.tracking.handling.HandleQuery
import io.fluxzero.sdk.tracking.handling.Request
import org.junit.jupiter.api.Test

class CollectionViewKotlinTest {
    data class Loan(val title: String)
    class GetHistory : Request<List<Loan>>
    class GetCounts : Request<Map<String, Int>>
    class GetEntries : Request<Set<Map.Entry<String, Int>>>

    class GetGroups : Request<List<String>>

    class Handler {
        @HandleQuery
        fun history(query: GetHistory): List<Loan> = listOf(Loan("first"), Loan("second")).asReversed()

        @HandleQuery
        fun counts(query: GetCounts): Map<String, Int> = buildMap { put("first", 1) }

        @HandleQuery
        fun entries(query: GetEntries): Set<Map.Entry<String, Int>> = buildMap { put("first", 1) }.entries

        @HandleQuery
        fun groups(query: GetGroups): List<String> = Regex("(a)(b)").matchEntire("ab")!!.groupValues
    }

    @Test
    fun requesterReceivesKotlinViews() {
        TestFixture.createAsync(Handler())
            .whenQuery(GetHistory()).expectResult(listOf(Loan("second"), Loan("first")))
            .andThen().whenQuery(GetCounts()).expectResult(mapOf("first" to 1))
            .andThen().whenQuery(GetEntries()).expectResult(mapOf("first" to 1).entries)
            .andThen().whenQuery(GetGroups()).expectResult(listOf("ab", "a", "b"))
    }
}
