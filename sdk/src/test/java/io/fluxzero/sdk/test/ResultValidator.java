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

package io.fluxzero.sdk.test;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.ThrowingFunction;
import io.fluxzero.common.ThrowingPredicate;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.scheduling.Schedule;
import io.fluxzero.sdk.scheduling.ScheduledCommand;
import io.fluxzero.sdk.scheduling.client.LocalSchedulingClient;
import io.fluxzero.sdk.web.WebRequest;
import io.fluxzero.sdk.web.WebResponse;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.hamcrest.Matcher;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static io.fluxzero.common.MessageType.ERROR;
import static io.fluxzero.common.MessageType.METRICS;
import static io.fluxzero.common.reflection.ReflectionUtils.ifClass;
import static io.fluxzero.sdk.common.Message.asMessage;
import static java.lang.String.format;
import static java.util.stream.Collectors.toList;

/**
 * Default implementation of {@link Then} used to validate the outcome of a {@code when} phase in a behavioral test
 * using {@link TestFixture}.
 * <p>
 * This class is created internally by the test fixture after executing a {@code whenXyz(...)} method and provides
 * fluent assertions for validating published messages (commands, events, etc.), test results, errors, schedules, and
 * more.
 * <p>
 * Assertions in this class support rich matching:
 * <ul>
 *   <li>Direct object equality</li>
 *   <li>{@link java.util.function.Predicate} for custom logic</li>
 *   <li>{@code .json} resources loaded via {@link io.fluxzero.common.serialization.JsonUtils}</li>
 *   <li>Type-based and matcher-based comparisons</li>
 * </ul>
 * <p>
 * Most assertions delegate to helper methods such as {@code expect()}, {@code expectOnly()}, or {@code expectNo()}.
 * Result comparison supports both normal and exceptional outcomes.
 * <p>
 * This class is typically not used directly by users, but it powers the fluent API exposed by {@link Then} after the
 * {@code when} phase.
 */
@Slf4j
@AllArgsConstructor
public class ResultValidator<R> implements Then<R> {
    static final boolean matchersSupported = ReflectionUtils.classExists("org.hamcrest.Matcher");
    
    private final TestFixture testFixture;
    @Getter(AccessLevel.PROTECTED)
    private final Fluxzero fluxzero;
    @With
    private Object result;
    private final List<Message> events, commands, queries, webRequests, webResponses, metrics;
    private final List<Schedule> newSchedules;
    private final List<Schedule> allSchedules;
    private final List<Throwable> errors;
    private final Map<String, List<Message>> customMessages;

    /**
     * Constructs a {@code ResultValidator} based on the given {@link TestFixture}.
     * <p>
     * This constructor captures all messages and results from the most recent {@code when} phase execution of the fixture.
     * These are used internally by this class to perform assertions in subsequent {@code then} phase validations.
     * <p>
     * Captured state includes:
     * <ul>
     *   <li>The result (or exception) returned by the {@code when} phase</li>
     *   <li>All messages published during execution (commands, events, web requests/responses, etc.)</li>
     *   <li>New and active schedules</li>
     *   <li>Errors raised by message handlers</li>
     * </ul>
     * <p>
     * This constructor is typically invoked internally by the fixture and not directly by users.
     *
     * @param testFixture the fixture from which to derive captured state for validation
     */
    public ResultValidator(TestFixture testFixture) {
        this.testFixture = testFixture;
        fluxzero = testFixture.getFluxzero();
        var fixtureResult = testFixture.getFixtureResult();
        result = fixtureResult.getResult();
        events = testFixture.withProtectedData(fixtureResult.getEvents());
        commands = testFixture.withProtectedData(fixtureResult.getCommands());
        queries = testFixture.withProtectedData(fixtureResult.getQueries());
        webRequests = fixtureResult.getWebRequests();
        webResponses = fixtureResult.getWebResponses();
        metrics = fixtureResult.getMetrics();
        newSchedules = testFixture.withProtectedData(fixtureResult.getSchedules());
        allSchedules = testFixture.withProtectedData(List.copyOf(testFixture.getFutureSchedules()));
        errors = fixtureResult.getErrors();
        customMessages = testFixture.withProtectedData(fixtureResult.getCustomMessages());
    }

    @SuppressWarnings("unchecked")
    @Override
    @SneakyThrows
    public <MR> Then<MR> mapResult(ThrowingFunction<? super R, ? extends MR> resultMapper) {
        if (result instanceof HasMessage m) {
            try {
                return (Then<MR>) withResult(resultMapper.apply((R) result));
            } catch (ClassCastException ignored) {
            }
            return (Then<MR>) withResult(resultMapper.apply(m.getPayload()));
        }
        return (Then<MR>) withResult(resultMapper.apply((R) result));
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T getResult() {
        if (result instanceof HasMessage m) {
            return m.getPayload();
        }
        return (T) result;
    }

    @Override
    public <T> T getResult(Class<T> resultClass) {
        try {
            return resultClass.cast(result);
        } catch (ClassCastException e) {
            if (result instanceof HasMessage m) {
                return resultClass.cast(m.getPayload());
            }
            throw e;
        }
    }

    @Override
    public Then<R> asWebParameter(String name) {
        if (result == null) {
            throw failure("Cannot name last result, no result was returned during the when phase");
        }
        Object value = result instanceof HasMessage m ? m.getPayload() : result;
        testFixture.registerWebParameter(name, value.toString());
        return this;
    }

    @Override
    public Then<R> expectEvents(Object... events) {
        return expect(asMessages(events), this.events, MessageType.EVENT);
    }

    @Override
    public Then<R> expectOnlyEvents(Object... events) {
        return expectOnly(asMessages(events), this.events, MessageType.EVENT);
    }

    @Override
    public Then<R> expectNoEventsLike(Object... events) {
        return expectNo(asMessages(events), this.events, MessageType.EVENT);
    }

    @Override
    public Then<R> expectCommands(Object... commands) {
        return expect(asMessages(commands), this.commands, MessageType.COMMAND);
    }

    @Override
    public Then<R> expectOnlyCommands(Object... commands) {
        return expectOnly(asMessages(commands), this.commands, MessageType.COMMAND);
    }

    @Override
    public Then<R> expectNoCommandsLike(Object... commands) {
        return expectNo(asMessages(commands), this.commands, MessageType.COMMAND);
    }

    @Override
    public Then<R> expectScheduledCommands(Object... commands) {
        return expectScheduledCommandMessages(asMessages(commands), scheduledCommands(this.newSchedules));
    }

    @Override
    public Then<R> expectOnlyScheduledCommands(Object... commands) {
        return expectOnlyScheduledCommandMessages(asMessages(commands), scheduledCommands(this.newSchedules));
    }

    @Override
    public Then<R> expectOnlyActiveScheduledCommands(Object... commands) {
        if (!(fluxzero.client().getSchedulingClient() instanceof LocalSchedulingClient)) {
            throw new UnsupportedOperationException(
                    "Active scheduled-command assertions require a local scheduling client; "
                    + "observed remote writes do not describe the complete active set");
        }
        return expectOnlyScheduledCommandMessages(asMessages(commands), scheduledCommands(this.allSchedules));
    }

    @Override
    public Then<R> expectNoScheduledCommandsLike(Object... commands) {
        return expectNo(asMessages(commands), scheduledCommands(this.newSchedules), MessageType.SCHEDULE);
    }

    @Override
    public Then<R> expectCustom(String topic, Object... requests) {
        return expect(asMessages(requests), this.customMessages.getOrDefault(topic, new ArrayList<>()),
                      MessageType.CUSTOM, topic);
    }

    @Override
    public Then<R> expectOnlyCustom(String topic, Object... requests) {
        return expectOnly(asMessages(requests), this.customMessages.getOrDefault(topic, new ArrayList<>()),
                          MessageType.CUSTOM, topic);
    }

    @Override
    public Then<R> expectNoCustomLike(String topic, Object... requests) {
        return expectNo(asMessages(requests), this.customMessages.getOrDefault(topic, new ArrayList<>()),
                        MessageType.CUSTOM, topic);
    }

    @Override
    public Then<R> expectQueries(Object... queries) {
        return expect(asMessages(queries), this.queries, MessageType.QUERY);
    }

    @Override
    public Then<R> expectOnlyQueries(Object... queries) {
        return expectOnly(asMessages(queries), this.queries, MessageType.QUERY);
    }

    @Override
    public Then<R> expectNoQueriesLike(Object... queries) {
        return expectNo(asMessages(queries), this.queries, MessageType.QUERY);
    }

    @Override
    public Then<R> expectWebRequests(Object... webRequests) {
        return expect(asMessages(webRequests), this.webRequests, MessageType.WEBREQUEST);
    }

    @Override
    public Then<R> expectOnlyWebRequests(Object... webRequests) {
        return expectOnly(asMessages(webRequests), this.webRequests, MessageType.WEBREQUEST);
    }

    @Override
    public Then<R> expectNoWebRequestsLike(Object... webRequests) {
        return expectNo(asMessages(webRequests), this.webRequests, MessageType.WEBREQUEST);
    }

    @Override
    public Then<R> expectWebResponses(Object... webResponses) {
        return expect(asMessages(webResponses), this.webResponses, MessageType.WEBRESPONSE);
    }

    @Override
    public Then<R> expectOnlyWebResponses(Object... webResponses) {
        return expectOnly(asMessages(webResponses), this.webResponses, MessageType.WEBRESPONSE);
    }

    @Override
    public Then<R> expectNoWebResponsesLike(Object... webResponses) {
        return expectNo(asMessages(webResponses), this.webResponses, MessageType.WEBRESPONSE);
    }

    @Override
    public Then<R> expectOnlyNewSchedules(Object... schedules) {
        return expectOnlyScheduledMessages(asMessages(schedules), this.newSchedules);
    }

    @Override
    public Then<R> expectNewSchedules(Object... schedules) {
        return expectScheduledMessages(asMessages(schedules), this.newSchedules);
    }

    @Override
    public Then<R> expectNoNewSchedulesLike(Object... schedules) {
        return expectNo(asMessages(schedules), this.newSchedules, MessageType.SCHEDULE);
    }

    @Override
    public Then<R> expectOnlySchedules(Object... schedules) {
        return expectOnlyScheduledMessages(asMessages(schedules), this.allSchedules);
    }

    @Override
    public Then<R> expectSchedules(Object... schedules) {
        return expectScheduledMessages(asMessages(schedules), this.allSchedules);
    }

    @Override
    public Then<R> expectNoSchedulesLike(Object... schedules) {
        return expectNo(asMessages(schedules), this.allSchedules, MessageType.SCHEDULE);
    }

    @Override
    public ResultValidator<R> expectResult(Object expectedResult) {
        Class<?> callerClass = ReflectionUtils.getCallerClass();
        return fluxzero.apply(fc -> {
            Object expected = testFixture.parseObject(expectedResult, callerClass);
            if (result instanceof Throwable e) {
                throw failure(unexpectedException(e),
                                                      expected, describeException(e), e);
            }
            if (!matches(expected, result)) {
                if (isComparableToActual(expected)) {
                    throw failure(
                            "Handler returned a result of unexpected type",
                            expected.getClass(), result.getClass());
                }
                throw failure(
                        "Handler returned an unexpected result", expected, result);
            }
            return this;
        });
    }

    @Override
    public <M extends Message> Then<R> expectResultMessage(ThrowingPredicate<M> messagePredicate, String description) {
        if (result instanceof Throwable e) {
            throw failure(unexpectedException(e),
                                                  description, describeException(e), e);
        }
        if (result instanceof Message) {
            if (!testSafely(messagePredicate.asPredicate(), result)) {
                if (!errors.isEmpty()) {
                    throw failure(
                            "Handler returned an unexpected result. Probable cause is an exception during handling.",
                            description, describeException(errors.getFirst()), errors.getFirst());
                }
                throw failure(
                        "Handler returned an unexpected result", description, result);
            }
            return this;
        }
        throw failure(
                "Test fixture result is not of type Message.", description, result);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <R2 extends R> Then<R2> expectResult(ThrowingPredicate<R2> predicate, String description) {
        return fluxzero.apply(fc -> {
            if (result instanceof Throwable e) {
                throw failure(unexpectedException(e), e);
            }
            if (!matches(predicate.asPredicate(), result)) {
                if (!errors.isEmpty()) {
                    throw failure("Handler returned an unexpected result. "
                                                          + "Probable cause is an exception during handling.",
                                                          description, describeException(errors.getFirst()),
                                                          errors.getFirst());
                }
                throw failure("Handler returned an unexpected result",
                                                      description, result);
            }
            return (Then<R2>) this;
        });
    }

    @Override
    public ResultValidator<R> expectNoResultLike(Object value) {
        Class<?> callerClass = ReflectionUtils.getCallerClass();
        return fluxzero.apply(fc -> {
            Object notExpected = testFixture.parseObject(value, callerClass);
            if (result instanceof Throwable) {
                throw failure(unexpectedException((Throwable) result),
                                                      (Throwable) result);
            }
            if (matches(notExpected, result)) {
                throw failure(
                        format("Handler returned the unwanted result.\nExpected not to get: %s\nGot: %s",
                               notExpected, result));
            }
            return this;
        });
    }

    @SafeVarargs
    @Override
    public final <T> Then<R> expectResultContaining(T... results) {
        if (this.result instanceof Map<?, ?> map) {
            return expectMapContaining(List.of(results), map);
        }
        if (!(this.result instanceof Collection<?>)) {
            throw failure("Result is not a collection or map", List.of(results), this.result);
        }
        return expect(List.of(results), (Collection<?>) this.result);
    }

    @Override
    public ResultValidator<R> expectExceptionalResult(@NonNull Object expectedException) {
        return fluxzero.apply(fc -> {
            if (!(result instanceof Throwable)) {
                throw failure(
                        "Handler returned normally but an exception was expected",
                        expectedException, result);
            }
            if (!matches(expectedException, result)) {
                if (isComparableToActual(expectedException)) {
                    throw failure("Handler threw unexpected exception",
                            expectedException.getClass(), result.getClass());
                }
                throw failure("Handler threw unexpected exception",
                                                      expectedException, result);
            }
            return this;
        });
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T extends Throwable> Then<R> expectExceptionalResult(ThrowingPredicate<T> predicate, String description) {
        return fluxzero.apply(fc -> {
            if (!(result instanceof Throwable)) {
                throw failure(
                        "Handler returned normally but an exception was expected",
                        description, result);
            }
            if (!predicate.test((T) result)) {
                throw failure("Handler threw unexpected exception",
                                                      description, result);
            }
            return this;
        });
    }

    @Override
    public Then<R> expectError(Object expectedError) {
        testFixture.showTraceMessageType(ERROR);
        if (errors.isEmpty()) {
            throw failure("An error was expected but none was published",
                                                  expectedError, null);
        }
        return expect(List.of(expectedError), this.errors);
    }

    @Override
    public <T extends Throwable> Then<R> expectError(ThrowingPredicate<T> predicate, String description) {
        testFixture.showTraceMessageType(ERROR);
        if (errors.isEmpty()) {
            throw failure("An error was expected but none was published",
                                                  description, null);
        }
        try {
            expect(List.of(predicate.asPredicate()), this.errors);
        } catch (GivenWhenThenAssertionError e) {
            throw failure("An unexpected error was published",
                                                  description, result);
        }
        return this;
    }

    @Override
    public Then<R> expectNoErrors() {
        testFixture.showTraceMessageType(ERROR);
        if (!errors.isEmpty()) {
            throw failure(unexpectedException(errors.getFirst()),
                                                  errors.getFirst());
        }
        return this;
    }

    @Override
    public Then<R> expectMetrics(Object... metrics) {
        testFixture.showTraceMessageType(METRICS);
        return expect(asMessages(metrics), this.metrics, MessageType.METRICS);
    }

    @Override
    public Then<R> expectOnlyMetrics(Object... metrics) {
        testFixture.showTraceMessageType(METRICS);
        return expectOnly(asMessages(metrics), this.metrics, MessageType.METRICS);
    }

    @Override
    public Then<R> expectNoMetricsLike(Object... metrics) {
        testFixture.showTraceMessageType(METRICS);
        return expectNo(asMessages(metrics), this.metrics, MessageType.METRICS);
    }

    @Override
    public ResultValidator<R> expectThat(Consumer<Fluxzero> check) {
        return fluxzero.apply(fc -> {
            try {
                check.accept(fc);
            } catch (Throwable e) {
                if (!errors.isEmpty()) {
                    throw failure(String.format(
                            "Verify check failed: %s\nProbable cause is an exception during handling.", e.getMessage()),
                                                          "Successful check", describeException(e),
                                                          errors.getFirst());
                }
                throw failure("Verify check failed",
                                                      "Successful check", describeException(e), e);
            }
            return this;
        });
    }

    @Override
    public Then<R> expectTrue(ThrowingPredicate<Fluxzero> check) {
        return fluxzero.apply(fc -> {
            if (!check.test(fc)) {
                throw failure("Predicate test failed");
            }
            return this;
        });
    }

    @Override
    public TestFixture andThen() {
        return testFixture.reset();
    }

    protected boolean isComparableToActual(Object expected) {
        return result != null && expected != null && !isMatcher(expected)
               && !(expected instanceof Collection<?> && result instanceof Collection<?>)
               && !(expected instanceof Map<?, ?> && result instanceof Map<?, ?>)
               && !Objects.equals(expected.getClass(), result.getClass());
    }

    protected ResultValidator<R> expectScheduledMessages(Collection<?> expected, Collection<? extends Schedule> actual) {
        return fluxzero.apply(fc -> {
            if (!expected.isEmpty() && actual.isEmpty()) {
                recordMissedExpected(MessageType.SCHEDULE, null, expected, actual);
                throw failure("No messages were scheduled");
            }
            expected.forEach(e -> {
                if (e instanceof Schedule) {
                    if (actual.stream().noneMatch(s -> Objects.equals(s.getDeadline(), ((Schedule) e).getDeadline()))) {
                        recordMissedExpected(MessageType.SCHEDULE, null, expected, actual);
                        throw failure(
                                "Found no schedules with matching deadline",
                                       ((Schedule) e).getDeadline(),
                                       actual.stream().map(Schedule::getDeadline).collect(toList()));
                    }
                }
            });
            return expect(asMessages(expected), actual, MessageType.SCHEDULE);
        });
    }


    protected ResultValidator<R> expect(Collection<?> expected, Collection<?> actual) {
        return expect(expected, actual, null);
    }

    protected ResultValidator<R> expect(Collection<?> expected, Collection<?> actual, MessageType messageType) {
        return expect(expected, actual, messageType, null);
    }

    protected ResultValidator<R> expect(Collection<?> expected, Collection<?> actual, MessageType messageType,
                                        String topic) {
        return fluxzero.apply(fc -> {
            if (!containsAll(expected, actual)) {
                recordMissedExpected(messageType, topic, expected, actual);
                List<?> remaining = new ArrayList<>(actual);
                List<?> filtered = expected.stream().flatMap(e -> {
                    if (e != null && !isMatcher(expected) && !(expected instanceof Predicate<?>)) {
                        Class<?> payloadType =
                                e instanceof Message ? ((Message) e).getPayload().getClass() : expected.getClass();
                        Object match = remaining.stream().filter(a -> payloadType
                                        .equals(a instanceof Message m ? m.getPayloadClass() : a.getClass()))
                                .max(Comparator.comparingDouble(a -> similarity(e, a)))
                                .orElse(null);
                        if (match != null) {
                            remaining.remove(match);
                            return Stream.of(match);
                        }
                    }
                    return Stream.empty();
                }).collect(toList());
                reportMismatch(expected, filtered.size() == expected.size() ? filtered : actual);
            }
            return this;
        });
    }

    protected ResultValidator<R> expectOnly(Collection<?> expected, Collection<?> actual) {
        return expectOnly(expected, actual, null);
    }

    protected ResultValidator<R> expectOnly(Collection<?> expected, Collection<?> actual, MessageType messageType) {
        return expectOnly(expected, actual, messageType, null);
    }

    protected ResultValidator<R> expectOnly(Collection<?> expected, Collection<?> actual, MessageType messageType,
                                            String topic) {
        return fluxzero.apply(fc -> {
            if (expected.size() != actual.size()) {
                recordMissedExpected(messageType, topic, expected, actual);
                reportMismatch(expected, actual);
            } else {
                if (!containsAll(expected, actual)) {
                    recordMissedExpected(messageType, topic, expected, actual);
                    reportMismatch(expected, actual);
                }
            }
            return this;
        });
    }

    protected ResultValidator<R> expectNo(Collection<?> expectedNotToGet, Collection<?> actual) {
        return expectNo(expectedNotToGet, actual, null);
    }

    protected ResultValidator<R> expectNo(Collection<?> expectedNotToGet, Collection<?> actual,
                                          MessageType messageType) {
        return expectNo(expectedNotToGet, actual, messageType, null);
    }

    protected ResultValidator<R> expectNo(Collection<?> expectedNotToGet, Collection<?> actual,
                                          MessageType messageType, String topic) {
        return fluxzero.apply(fc -> {
            if (containsAny(expectedNotToGet, actual)) {
                recordUnexpectedActual(messageType, topic, expectedNotToGet, actual);
                reportUnwantedMatch(expectedNotToGet, actual);
            }
            return this;
        });
    }

    @SuppressWarnings("SuspiciousMethodCalls")
    protected void reportMismatch(Collection<?> expected, Collection<?> actual) {
        fluxzero.apply(fc -> {
            // An exception explains a message that is missing, not one that was published unexpectedly
            if (!errors.isEmpty() && (actual.isEmpty() || !errors.containsAll(actual))
                && !containsAll(expected, actual)) {
                throw failure(
                        "Published messages did not match. Probable cause is an exception that occurred during handling: "
                        + GivenWhenThenAssertionError.describeCause(errors.getFirst()),
                        expected, actual, errors.getFirst());
            }
            throw failure("Published messages did not match", expected, actual);
        });
    }

    @SuppressWarnings("SuspiciousMethodCalls")
    protected void reportUnwantedMatch(Collection<?> expected, Collection<?> actual) {
        fluxzero.apply(fc -> {
            if (!errors.isEmpty() && (actual.isEmpty() || !errors.containsAll(actual))) {
                throw failure(unexpectedException(errors.getFirst()),
                                                      (errors.getFirst()));
            }
            throw failure(
                    format("Unwanted match found in published messages.\nExpected not to get: %s\nGot: %s\n",
                           expected, actual), expected, actual);
        });
    }

    protected ResultValidator<R> expectOnlyScheduledMessages(Collection<?> expected,
                                                          Collection<? extends Schedule> actual) {
        ResultValidator<R> result = expectScheduledMessages(expected, actual);
        return result.expectOnly(expected, actual, MessageType.SCHEDULE);
    }

    protected ResultValidator<R> expectMapContaining(Collection<?> expected, Map<?, ?> actual) {
        return fluxzero.apply(fc -> {
            List<Object> missed = new ArrayList<>();
            for (Object expectedItem : expected) {
                if (expectedItem instanceof Map<?, ?> expectedMap) {
                    expectedMap.entrySet().stream()
                            .filter(expectedEntry -> !containsEntry(actual, expectedEntry))
                            .forEach(missed::add);
                } else if (expectedItem instanceof Map.Entry<?, ?> expectedEntry) {
                    if (!containsEntry(actual, expectedEntry)) {
                        missed.add(expectedEntry);
                    }
                } else if (actual.values().stream().noneMatch(actualValue -> matches(expectedItem, actualValue))) {
                    missed.add(expectedItem);
                }
            }
            if (!missed.isEmpty()) {
                throw failure(
                        "Result map did not contain expected values or entries", expected, actual);
            }
            return this;
        });
    }

    protected boolean containsEntry(Map<?, ?> actual, Map.Entry<?, ?> expectedEntry) {
        return actual.entrySet().stream().anyMatch(
                actualEntry -> matches(expectedEntry.getKey(), actualEntry.getKey())
                               && matches(expectedEntry.getValue(), actualEntry.getValue()));
    }

    protected ResultValidator<R> expectScheduledCommandMessages(Collection<?> expected,
                                                                Collection<? extends Schedule> actual) {
        return fluxzero.apply(fc -> {
            if (!expected.isEmpty() && actual.isEmpty()) {
                recordMissedExpected(MessageType.SCHEDULE, null, expected, actual);
                throw failure("No commands were scheduled");
            }
            return expectScheduledMessages(expected, actual);
        });
    }

    protected ResultValidator<R> expectOnlyScheduledCommandMessages(Collection<?> expected,
                                                                    Collection<? extends Schedule> actual) {
        ResultValidator<R> result = expectScheduledCommandMessages(expected, actual);
        return result.expectOnly(expected, actual, MessageType.SCHEDULE);
    }

    protected List<Schedule> scheduledCommands(Collection<? extends Schedule> schedules) {
        return schedules.stream()
                .filter(schedule -> schedule.getPayload() instanceof ScheduledCommand)
                .flatMap(this::scheduledCommand)
                .collect(toList());
    }

    protected Stream<Schedule> scheduledCommand(Schedule schedule) {
        ScheduledCommand scheduledCommand = (ScheduledCommand) schedule.getPayload();
        return fluxzero.serializer()
                .deserializeMessages(Stream.of(scheduledCommand.getCommand()), MessageType.COMMAND)
                .map(DeserializingMessage::toMessage)
                .map(command -> new Schedule(
                        command.getPayload(), command.getMetadata(), command.getMessageId(),
                        command.getTimestamp(), schedule.getScheduleId(), schedule.getDeadline()));
    }

    protected void recordMissedExpected(MessageType messageType, String topic, Collection<?> expected,
                                        Collection<?> actual) {
        if (messageType == null) {
            return;
        }
        List<?> missed = missedExpected(expected, actual);
        if (!missed.isEmpty()) {
            testFixture.recordMissedTraceMessages(messageType, topic, missed);
        }
    }

    protected void recordUnexpectedActual(MessageType messageType, String topic, Collection<?> expectedNotToGet,
                                          Collection<?> actual) {
        if (messageType == null) {
            return;
        }
        List<?> unexpected = unexpectedActual(expectedNotToGet, actual);
        if (!unexpected.isEmpty()) {
            testFixture.recordUnexpectedTraceMessages(messageType, topic, unexpected);
        }
    }

    protected List<?> missedExpected(Collection<?> expected, Collection<?> actual) {
        List<Object> remainingActual = new ArrayList<>(actual);
        List<Object> missed = new ArrayList<>();
        for (Object expectedItem : expected) {
            Optional<Object> match = remainingActual.stream().filter(actualItem -> matches(expectedItem, actualItem))
                    .findFirst();
            if (match.isPresent()) {
                remainingActual.remove(match.get());
            } else {
                missed.add(expectedItem);
            }
        }
        return missed;
    }

    protected List<?> unexpectedActual(Collection<?> expectedNotToGet, Collection<?> actual) {
        return actual.stream()
                .filter(actualItem -> expectedNotToGet.stream()
                        .anyMatch(expectedItem -> matches(expectedItem, actualItem)))
                .collect(toList());
    }

    protected boolean containsAll(Collection<?> expected, Collection<?> actual) {
        return expected.stream().allMatch(e -> actual.stream().anyMatch(a -> matches(e, a)));
    }

    protected boolean containsAny(Collection<?> expected, Collection<?> actual) {
        return expected.stream().anyMatch(e -> actual.stream().anyMatch(a -> matches(e, a)));
    }

    protected boolean matches(Object expected, Object actual) {
        if (actual instanceof Message) {
            return matches(expected, (Message) actual);
        }
        if (expected instanceof Predicate<?>) {
            return testSafely((Predicate<?>) expected, actual);
        }
        if (isMatcher(expected)) {
            return ((Matcher<?>) expected).matches(actual);
        }
        if (ifClass(expected) instanceof Class<?> e) {
            return ifClass(actual) instanceof Class<?> a ? e.equals(a) : e.isInstance(actual);
        }
        return Objects.deepEquals(expected, actual);
    }

    protected boolean matches(Object expected, Message actual) {
        if (expected instanceof Predicate<?>) {
            return testSafely((Predicate<?>) expected, actual.getPayload()) || testSafely((Predicate<?>) expected,
                                                                                          actual);
        }
        if (isMatcher(expected)) {
            return ((Matcher<?>) expected).matches(actual.getPayload()) || ((Matcher<?>) expected).matches(actual);
        }
        if (ifClass(expected) instanceof Class<?> e) {
            return e.isInstance(actual.getPayload());
        }
        Message expectedMessage = asMessage(expected);
        if (actual instanceof Schedule && expected instanceof Schedule && !Objects.equals(
                ((Schedule) expected).getDeadline(), ((Schedule) actual).getDeadline())) {
            return false;
        }
        if (actual instanceof WebRequest && expected instanceof WebRequest && !Objects.equals(
                ((WebRequest) expected).getMethod(), ((WebRequest) actual).getMethod())) {
            return false;
        }
        if (actual instanceof WebResponse response && !(expected instanceof Message)) {
            Class<?> expectedType = expectedMessage.getPayloadClass();
            if (!response.getPayloadClass().equals(expectedType)) {
                return expected != null
                       && Objects.deepEquals(expected, response.getPayloadAs(expectedType));
            }
        }
        if (!actual.getMetadata().entrySet().containsAll(expectedMessage.getMetadata().entrySet())) {
            return false;
        }
        return Objects.deepEquals(expectedMessage.getPayload(), actual.getPayload());
    }

    protected Collection<?> asMessages(Object... expectedMessages) {
        Class<?> callerClass = ReflectionUtils.getCallerClass();
        return fluxzero.apply(fc -> Arrays.stream(expectedMessages)
                .flatMap(e -> e instanceof Collection<?> ? ((Collection<?>) e).stream() : Stream.of(e))
                .map(c -> testFixture.parseObject(c, callerClass))
                .map(e -> e instanceof Message || e instanceof Predicate<?> || isMatcher(e) || ifClass(e) != null
                        ? e : new Message(e)).collect(toList()));
    }

    @SuppressWarnings("unchecked")
    protected boolean testSafely(Predicate<?> predicate, Object actual) {
        try {
            return ((Predicate<Object>) predicate).test(actual);
        } catch (ClassCastException e) {
            return false;
        } catch (NullPointerException e) {
            if (actual == null) {
                return false;
            }
            throw e;
        }
    }

    protected boolean isMatcher(Object expected) {
        return matchersSupported && expected instanceof Matcher<?>;
    }

    protected double similarity(Object expected, Object actual) {
        expected = expected instanceof HasMessage m ? m.getPayload() : expected;
        actual = actual instanceof HasMessage m ? m.getPayload() : actual;
        if (expected == null || actual == null) {
            return 0;
        }
        String a = expected.toString();
        String b = actual.toString();

        int[][] dp = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) {
            for (int j = 0; j <= b.length(); j++) {
                if (i == 0) {
                    dp[i][j] = j;
                } else if (j == 0) {
                    dp[i][j] = i;
                } else {
                    dp[i][j] = Math.min(dp[i - 1][j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1),
                                        Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1));
                }
            }
        }
        int distance = dp[a.length()][b.length()];
        int maxLength = Math.max(a.length(), b.length());

        return 1.0f - ((double) distance / maxLength);
    }

    private GivenWhenThenAssertionError failure(String message) {
        return GivenWhenThenAssertionError.withTrace(testFixture::renderTrace,
                                                      () -> new GivenWhenThenAssertionError(message));
    }

    private GivenWhenThenAssertionError failure(String message, Throwable cause) {
        return GivenWhenThenAssertionError.withTrace(testFixture::renderTrace,
                                                      () -> new GivenWhenThenAssertionError(message, cause));
    }

    private GivenWhenThenAssertionError failure(String message, Object expected, Object actual) {
        return GivenWhenThenAssertionError.withTrace(testFixture::renderTrace,
                                                      () -> new GivenWhenThenAssertionError(message, expected, actual));
    }

    private GivenWhenThenAssertionError failure(String message, Object expected, Object actual, Throwable cause) {
        return GivenWhenThenAssertionError.withTrace(testFixture::renderTrace,
                () -> new GivenWhenThenAssertionError(message, expected, actual, cause));
    }

    private static String unexpectedException(Throwable e) {
        return "An unexpected exception occurred during handling: " + GivenWhenThenAssertionError.describeCause(e);
    }

    protected String describeException(Throwable e) {
        return Optional.ofNullable(e.getMessage())
                .map(m -> "%s: %s".formatted(e.getClass().getSimpleName(), m))
                .orElseGet(() -> e.getClass().getSimpleName());
    }

}
