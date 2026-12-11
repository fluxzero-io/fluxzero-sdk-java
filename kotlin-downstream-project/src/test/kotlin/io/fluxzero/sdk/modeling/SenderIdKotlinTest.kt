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

package io.fluxzero.sdk.modeling

import io.fluxzero.sdk.Fluxzero
import io.fluxzero.sdk.configuration.DefaultFluxzero
import io.fluxzero.sdk.persisting.eventsourcing.Apply
import io.fluxzero.sdk.test.TestFixture
import io.fluxzero.sdk.tracking.handling.HandleQuery
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider
import io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY
import io.fluxzero.sdk.tracking.handling.authentication.SenderId
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException
import io.fluxzero.sdk.tracking.handling.authentication.User
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertEquals

/** Exercises sender ID injection from Kotlin, by tagged ID type and by parameter annotation. */
class SenderIdKotlinTest {
    private val taskId = TaskId("t1")
    private val alice = Sender(UserId("alice"))
    private val bob = Sender(UserId("bob"))

    private fun fixture(async: Boolean, idMetadata: Boolean): TestFixture {
        val builder = DefaultFluxzero.builder().registerUserProvider(object : AbstractUserProvider(Sender::class.java) {
            override fun getUserById(id: Any): User = if (id is Sender) id else Sender(UserId(id.toString()))
            override fun getSystemUser(): User? = null
        })
        return (if (async) TestFixture.createAsync(builder) else TestFixture.create(builder))
            .withProperty(USE_USER_ID_METADATA_PROPERTY, idMetadata).registerHandlers(Handler())
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun injectsSenderIdLiveAndDuringReplay(async: Boolean, idMetadata: Boolean) {
        fixture(async, idMetadata).givenCommandsByUser(alice, CreateTask(taskId))
            .whenApplying { bob.apply<Task> { Fluxzero.loadModel(taskId).get() } }
            .expectResult(Task(taskId, UserId("alice"), "alice"))
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun injectsSenderIdInLegalCheckAndHandler(async: Boolean, idMetadata: Boolean) {
        fixture(async, idMetadata).givenCommandsByUser(alice, CreateTask(taskId))
            .whenCommandByUser(bob, CompleteTask(taskId))
            .expectExceptionalResult(UnauthorizedException::class.java)
        fixture(async, idMetadata).whenQueryByUser(bob, WhoAmI()).expectResult("bob")
        // without any user a nullable parameter receives null
        fixture(async, idMetadata).whenQuery(WhoAmI()).expectResult("nobody")
    }

    class Handler {
        @HandleQuery
        fun handle(query: WhoAmI, senderId: UserId?, @SenderId rawSenderId: String?): String {
            assertEquals(senderId?.functionalId, rawSenderId)
            return rawSenderId ?: "nobody"
        }
    }

    @Model(searchable = false, cached = false)
    data class Task(@EntityId val taskId: TaskId, val ownerId: UserId, val rawOwnerId: String)

    data class CreateTask(val taskId: TaskId) {
        @Apply
        fun apply(senderId: UserId, @SenderId rawSenderId: String) = Task(taskId, senderId, rawSenderId)
    }

    data class CompleteTask(val taskId: TaskId) {
        @AssertLegal
        fun assertOwner(task: Task, senderId: UserId) {
            if (task.ownerId != senderId) {
                throw UnauthorizedException("Not allowed to complete task")
            }
        }

        @Apply
        fun apply(task: Task) = task
    }

    class WhoAmI

    data class Sender(val userId: UserId) : User {
        override fun id(): String = userId.functionalId
        override fun hasRole(role: String) = false
    }

    class TaskId(value: String) : Id<Task>(value)

    @SenderId
    class UserId(value: String) : Id<Sender>(value)
}
