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
 *
 */

package io.fluxzero.sdk.test;

import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.ThrowingFunction;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.serialization.RegisterType;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.Nullable;
import io.fluxzero.sdk.modeling.Id;
import io.fluxzero.sdk.persisting.search.Search;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.tracking.handling.Request;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import io.fluxzero.sdk.web.WebRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Defines the {@code when} phase of a behavioral Given-When-Then test using a {@link TestFixture}.
 * <p>
 * Use this interface to specify the action that triggers the behavior you want to test. Only the effects of the
 * {@code when} phase are considered in the {@code then} phase; effects from the {@code given} phase are ignored.
 * <p>
 * In all {@code whenXyz(...)} methods, any argument that is a {@link String} and ends with {@code .json} is interpreted
 * as the location of a JSON resource (e.g., {@code "/user/create-user.json"}). The resource will be loaded and
 * deserialized using {@link io.fluxzero.common.serialization.JsonUtils}.
 * <p>
 * The JSON file must include a {@code @class} property to indicate the fully qualified class name of the object to
 * deserialize:
 * <pre>{@code
 * {
 *   "@class": "com.example.CreateUser",
 *   ...
 * }
 * }</pre>
 * <p>
 * It is also possible to refer to a class using its simple name or partial package path if the class or one of its
 * ancestor packages is annotated with {@link RegisterType @RegisterType}. For example:
 * <pre>{@code
 * {
 *   "@class": "CreateUser"
 * }
 * }</pre>
 * or
 * <pre>{@code
 * {
 *   "@class": "example.CreateUser"
 * }
 * }</pre>
 * <p>
 * JSON files can extend other JSON files using {@code @extends}. The extension is recursive and merged deeply.
 * <p>
 * To represent an older serialized payload in upcasting tests, add an {@code @revision} property next to
 * {@code @class}. The class name and revision are used as serialization metadata and removed from the payload before
 * upcasting. A regular {@code revision} property remains part of the payload.
 * <p>
 * An older message of any kind, given as resource file, {@code Data} or {@code SerializedMessage}, is upcast like a
 * stored message. If an upcaster splits it, every result is handled, in order and with the same message ID. For a request,
 * the result to expect is the answer to the first of them that is answered, as its sender only gets one answer. If an
 * upcaster drops the message, there is nothing to test, which gives a
 * {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
 *
 * @see When
 * @see TestFixture
 * @see JsonUtils
 * @see io.fluxzero.common.serialization.RegisterType
 */
public interface When {

    /**
     * Executes the specified command and returns a result expectation.
     * <p>
     * If the command is a {@link Message}, it is dispatched as-is. Otherwise, it is wrapped using default metadata.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenCommand(Request<R> command) {
        return (Then<R>) whenCommand((Object) command);
    }

    /**
     * Executes the specified command and returns a result expectation.
     * <p>
     * If the command is a {@link Message}, it is dispatched as-is. Otherwise, it is wrapped using default metadata.
     */
    Then<Object> whenCommand(Object command);

    /**
     * Executes the specified command on behalf of a user and returns a result expectation.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenCommandByUser(Object user, Request<R> command) {
        return (Then<R>) whenCommandByUser(user, (Object) command);
    }

    /**
     * Executes the specified command on behalf of a user and returns a result expectation.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenCommandByUser(Object user, Object command);

    /**
     * Executes the given query and returns its expected result and/or side effects.
     * <p>
     * Query objects may be {@link Message} or plain objects.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenQuery(Request<R> query) {
        return (Then<R>) whenQuery((Object) query);
    }

    /**
     * Executes the given query and returns its expected result and/or side effects.
     * <p>
     * Query objects may be {@link Message} or plain objects.
     */
    Then<Object> whenQuery(Object query);

    /**
     * Executes the given query on behalf of a user and returns its result.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenQueryByUser(Object user, Request<R> query) {
        return (Then<R>) whenQueryByUser(user, (Object) query);
    }

    /**
     * Executes the given query on behalf of a user and returns its result.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenQueryByUser(Object user, Object query);

    /**
     * Sends a message to the given custom topic and returns expectations for the result or side effects.
     */
    Then<Object> whenCustom(String topic, Object message);

    /**
     * Sends a request to the given custom topic and returns its expected result.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenCustom(String topic, Request<R> request) {
        return (Then<R>) whenCustom(topic, (Object) request);
    }

    /**
     * Sends a request to a custom topic on behalf of a user and returns its result.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    @SuppressWarnings("unchecked")
    default <R> Then<R> whenCustomByUser(Object user, String topic, Request<R> request) {
        return (Then<R>) whenCustomByUser(user, topic, (Object) request);
    }

    /**
     * Sends a message to a custom topic on behalf of a user and returns expectations for result or side effects.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenCustomByUser(Object user, String topic, Object message);

    /**
     * Publishes the given event and returns expectations for its side effects.
     * <p>
     * Event objects may be {@link Message} or plain objects. A serialized event, or a JSON resource containing one, is
     * upcast first. If an upcaster splits the event, every result is published in order, with the same message ID, and
     * the expectations cover the side effects of all of them. An upcaster without a result ({@code void} or an empty
     * stream) gives a {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     */
    Then<?> whenEvent(Object event);

    /**
     * Publishes the given metric and returns expectations for its side effects.
     * <p>
     * Metric objects may be {@link Message} or plain objects.
     */
    Then<?> whenMetric(Object metric);

    /**
     * Applies events to a specific aggregate instance and publishes them.
     * <p>
     * Events may be {@link Message}, serialized {@link Data}, or POJOs. Data will be upcasted and deserialized before
     * applying. Every result of an upcaster that splits an event is applied; an upcaster without a result
     * ({@code void} or an empty stream) gives a {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     */
    default Then<?> whenEventsAreApplied(Id<?> aggregateId, Object... events) {
        return whenEventsAreApplied(aggregateId.toString(), aggregateId.getType(), events);
    }

    /**
     * Applies events to a specific aggregate instance and publishes them.
     * <p>
     * Events may be {@link Message}, serialized {@link Data}, or POJOs. Data will be upcasted and deserialized before
     * applying. Every result of an upcaster that splits an event is applied; an upcaster without a result
     * ({@code void} or an empty stream) gives a {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     */
    Then<?> whenEventsAreApplied(String aggregateId, Class<?> aggregateClass, Object... events);

    /**
     * Applies events to an independently stored model. The events are stored with the model but not published again.
     * <p>
     * Events may be {@link Message}, serialized {@link Data}, or POJOs. Data will be upcasted and deserialized before
     * applying. Every result of an upcaster that splits an event is applied; an upcaster without a result
     * ({@code void} or an empty stream) gives a {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     */
    default Then<?> whenModelEventsAreApplied(Id<?> modelId, Object... events) {
        return whenModelEventsAreApplied(modelId.toString(), modelId.getType(), events);
    }

    /**
     * Applies events to an independently stored model. The events are stored with the model but not published again.
     * <p>
     * Events may be {@link Message}, serialized {@link Data}, or POJOs. Data will be upcasted and deserialized before
     * applying. Every result of an upcaster that splits an event is applied; an upcaster without a result
     * ({@code void} or an empty stream) gives a {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     */
    default Then<?> whenModelEventsAreApplied(String modelId, Class<?> modelClass, Object... events) {
        throw new UnsupportedOperationException("This When implementation does not support independent models");
    }

    /**
     * Executes a search query on the specified collection and returns the expected result.
     *
     * @param collection  the collection to search in
     * @param searchQuery the search query operator
     * @param <R>         the result type
     */
    <R> Then<List<R>> whenSearching(Object collection, UnaryOperator<Search> searchQuery);

    /**
     * Executes a search query with constraints on the specified collection and returns the expected result.
     *
     * @param collection  the collection to search in
     * @param constraints one or more constraints to apply
     * @param <R>         the result type
     */
    default <R> Then<List<R>> whenSearching(Object collection, Constraint... constraints) {
        return whenSearching(collection, s -> s.constraint(constraints));
    }

    /**
     * Executes a search query on the collection inferred from the class and returns the expected result.
     *
     * @param collection  the collection class
     * @param searchQuery the search query operator
     * @param <R>         the result type
     */
    default <R> Then<List<R>> whenSearching(Class<R> collection, UnaryOperator<Search> searchQuery) {
        return this.whenSearching((Object) collection, searchQuery);
    }

    /**
     * Executes a search query with constraints on the collection inferred from the class and returns the expected
     * result.
     *
     * @param collection  the collection class
     * @param constraints the search constraints
     * @param <R>         the result type
     */
    default <R> Then<List<R>> whenSearching(Class<R> collection, Constraint... constraints) {
        return whenSearching(collection, s -> s.constraint(constraints));
    }

    /**
     * Executes the specified {@link WebRequest} and returns expectations for side effects or response.
     */
    Then<Object> whenWebRequest(WebRequest request);

    /**
     * Executes the specified {@link WebRequest} and returns expectations for side effects or response.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenWebRequestByUser(@Nullable Object user, WebRequest request);

    /**
     * Simulates a POST request to the specified path with the given payload.
     */
    Then<Object> whenPost(String path, Object payload);

    /**
     * Simulates a POST request to the specified path without a payload.
     */
    default Then<Object> whenPost(String path) {
        return whenPost(path, null);
    }

    /**
     * Simulates a POST request by the given user to the specified path with the given payload.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenPostByUser(Object user, String path, Object payload);

    /**
     * Simulates a PUT request to the specified path with the given payload.
     */
    Then<Object> whenPut(String path, Object payload);

    /**
     * Simulates a PUT request by the given user to the specified path with the given payload.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenPutByUser(Object user, String path, Object payload);

    /**
     * Simulates a PATCH request to the specified path with the given payload.
     */
    Then<Object> whenPatch(String path, Object payload);

    /**
     * Simulates a PATCH request by the given user to the specified path with the given payload.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenPatchByUser(Object user, String path, Object payload);

    /**
     * Simulates a DELETE request to the specified path.
     */
    Then<Object> whenDelete(String path);

    /**
     * Simulates a DELETE request by the given user to the specified path.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenDeleteByUser(Object user, String path);

    /**
     * Simulates a GET request to the specified path.
     */
    Then<Object> whenGet(String path);

    /**
     * Simulates a GET request by the given user to the specified path.
     * <p>
     * The user may be a {@link User} object or an identifier; an ID is resolved to a {@code User} by the
     * {@link UserProvider}. A {@code null} user sends the message without a sender: handlers see no current user,
     * as for an unauthenticated request. Use the variant without {@code ByUser} to send as the system user.
     */
    Then<Object> whenGetByUser(Object user, String path);

    /**
     * Simulates the expiration of a schedule and returns expectations for the behavior triggered by that expiration.
     * <p>
     * If the given object is a {@link Schedule}, it is scheduled and test time is advanced to its deadline if
     * necessary, causing the schedule to expire naturally.
     * <p>
     * If the given object is a {@link Class}, the fixture looks up the first scheduled message whose payload type
     * matches the given class (i.e. {@code givenClass.isAssignableFrom(payloadClass)}). The fixture then advances time
     * to the deadline of that schedule. If no matching schedule is found, an {@link IllegalStateException} is thrown.
     * <p>
     * In all other cases, the given object is treated as a schedule payload and executed immediately at the current
     * test time.
     */
    Then<?> whenScheduleExpires(Object schedule);

    /**
     * Simulates advancing the test clock to the specified timestamp.
     * <p>
     * Time may be advanced in steps rather than a single jump if messages are set to expire before the target
     * timestamp, ensuring that intermediate schedules are processed in order. If handling those schedules triggers
     * additional schedules that are due before the target timestamp, they are fired as well.
     * <p>
     * This allows tests to simulate real-world scheduling behavior accurately.
     */
    Then<?> whenTimeAdvancesTo(Instant timestamp);

    /**
     * Simulates advancing the test clock by the specified duration.
     * <p>
     * Time may be advanced in steps rather than a single jump if messages are set to expire before the target
     * timestamp, ensuring that intermediate schedules are processed in order. If handling those schedules triggers
     * additional schedules that are due before the target timestamp, they are fired as well.
     * <p>
     * This allows tests to simulate real-world scheduling behavior accurately.
     */
    Then<?> whenTimeElapses(Duration duration);

    /**
     * Tests the behavior of upcasting the given value.
     * <p>
     * The value may be a {@link Data} instance or a {@link String} referencing a JSON resource. A JSON payload may use
     * {@code @class} and {@code @revision} to declare its serialized data type and revision without a full
     * {@code Data} wrapper.
     * <p>
     * If an upcaster splits the value, the result is a {@link java.util.List} with the payload of every resulting
     * object, in order. An upcaster without a result ({@code void} or an empty stream) gives a
     * {@link io.fluxzero.sdk.common.serialization.DeserializationException}.
     *
     * @param value the data to upcast
     * @param <R>   the resulting type; a list if an upcaster splits the value
     * @return expectation for the upcast result
     */
    <R> Then<R> whenUpcasting(Object value);

    /**
     * Executes the provided action using the {@link Fluxzero} instance and validates its side effects.
     * <p>
     * Use this to simulate effects that bypass standard message types.
     *
     * @param action action to execute
     * @return expectation for the resulting behavior
     */
    default Then<?> whenExecuting(ThrowingConsumer<Fluxzero> action) {
        return whenApplying(fc -> {
            action.accept(fc);
            return null;
        });
    }

    /**
     * Executes the provided function using the {@link Fluxzero} instance and validates its result and/or side effects.
     *
     * @param action action to execute
     * @param <R>    result type
     * @return expectation for result and/or side effects
     */
    <R> Then<R> whenApplying(ThrowingFunction<Fluxzero, R> action);

    /**
     * Simulates a no-op phase to assert on the current state without invoking any behavior.
     * <p>
     * This is useful to assert on effects of the {@code given} phase alone or confirm that no further behavior occurs.
     *
     * @return expectation for the result (typically asserting nothing has changed)
     */
    default Then<?> whenNothingHappens() {
        return whenExecuting(fc -> {
        });
    }
}
