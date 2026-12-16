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

package io.fluxzero.sdk.web

import com.fasterxml.jackson.databind.JsonNode
import io.fluxzero.sdk.common.serialization.DeserializationException
import io.fluxzero.sdk.test.TestFixture
import io.fluxzero.sdk.web.BodyBinding.EXACT
import org.junit.jupiter.api.Test

class KotlinExactJsonBindingTest {
    data class Expected(val revision: Long)
    data class Change(val expected: Expected, val note: String? = null)
    data class Batch(val items: List<Expected>, val numbers: List<Long>, val optional: List<Long?>)
    data class Matrix(val optionalRows: List<List<Long>?>, val optionalValues: List<List<Long?>>)
    data class Tree(val nodes: List<JsonNode>, val rows: List<List<JsonNode>?>, val required: List<List<JsonNode>>)

    class Endpoint {
        @HandlePost("/tree", bodyBinding = EXACT)
        fun tree(body: Tree) = body.nodes.size + body.rows.size

        @HandlePost("/matrix", bodyBinding = EXACT)
        fun matrix(body: Matrix) = body.optionalRows.size + body.optionalValues.size

        @HandlePost("/batch", bodyBinding = EXACT)
        fun batch(body: Batch): Long = body.items.first().revision + body.numbers.first() + (body.optional.first() ?: 0)

        @HandlePost("/numbers", bodyBinding = EXACT)
        fun numbers(items: List<Long>) = items.size

        @HandlePost("/nullable", bodyBinding = EXACT)
        fun nullable(items: List<Long?>) = items.size

        @HandlePost("/nested", bodyBinding = EXACT)
        fun nested(items: List<List<Long>>) = items.size

        @HandlePost("/changes", bodyBinding = EXACT, maxBodyBytes = 256 * 1024)
        fun change(body: Change): Long = body.expected.revision
    }

    @Test
    fun rejectsNullElementsEvenWhenJacksonCreatesNullNodes() {
        val fixture = TestFixture.create(Endpoint())
        fixture.fluxzero.use {
            fun post(node: String, row: String, required: String = "1") = fixture.whenWebRequest(
                WebRequest.post("/tree").rawJson(
                    """{"nodes":[$node],"rows":[$row],"required":[[$required]]}"""
                ).build()
            )
            post("1", "null").expectResult(2).andThen()
            post("null", "null").expectError(DeserializationException::class.java).andThen()
            post("1", "[null]").expectError(DeserializationException::class.java).andThen()
            post("1", "null", "null").expectError(DeserializationException::class.java)
        }
    }

    @Test
    fun checksNullabilityAtEachLevelOfNestedCollections() {
        for (async in listOf(false, true)) {
            val fixture = if (async) TestFixture.createAsync(Endpoint()) else TestFixture.create(Endpoint())
            fixture.fluxzero.use {
                fun post(rows: String, values: String) = fixture.whenWebRequest(
                    WebRequest.post("/matrix").rawJson(
                        """{"optionalRows":[$rows],"optionalValues":[$values]}"""
                    ).build()
                )
                post("[null]", "[1]").expectError(DeserializationException::class.java).andThen()
                post("[1]", "null").expectError(DeserializationException::class.java).andThen()
                post("null", "[null]").expectWebResponse { it.status == 200 }
            }
        }
    }

    @Test
    fun respectsKotlinCollectionElementNullability() {
        for (async in listOf(false, true)) {
            val fixture = if (async) TestFixture.createAsync(Endpoint()) else TestFixture.create(Endpoint())
            fixture.fluxzero.use {
                fun post(items: String, numbers: String) = fixture.whenWebRequest(
                    WebRequest.post("/batch").rawJson(
                        """{"items":[$items],"numbers":[$numbers],"optional":[null]}"""
                    ).build()
                )
                val item = """{"revision":2}"""
                post(item, "1").expectWebResponse { it.status == 200 && it.getPayload<Any>().toString() == "3" }.andThen()
                post("null", "1").expectError(DeserializationException::class.java).andThen()
                post(item, "null").expectError(DeserializationException::class.java).andThen()
                fixture.whenWebRequest(WebRequest.post("/numbers").rawJson("[1]").build())
                    .expectWebResponse { it.status == 200 }.andThen()
                fixture.whenWebRequest(WebRequest.post("/nullable").rawJson("[null]").build())
                    .expectWebResponse { it.status == 200 }.andThen()
                fixture.whenWebRequest(WebRequest.post("/nested").rawJson("[[null]]").build())
                    .expectError(DeserializationException::class.java).andThen()
                fixture.whenWebRequest(WebRequest.post("/numbers").rawJson("[null]").build())
                    .expectError(DeserializationException::class.java)
            }
        }
    }

    @Test
    fun bindsKotlinParametersWithoutCoercion() {
        val fixture = TestFixture.create(Endpoint())
        fixture.fluxzero.use {
            fun post(json: String) = fixture.whenWebRequest(WebRequest.post("/changes").rawJson(json).build())
            post("""{"expected":{"revision":2}}""").expectResult(2L).andThen()
            post("""{"expected":{"revision":2},"note":null}""").expectResult(2L).andThen()
            post("""{"expected":null}""").expectError(DeserializationException::class.java).andThen()
            post("""{"expected":{"revision":"2"}}""").expectError(DeserializationException::class.java)
        }
    }
}
