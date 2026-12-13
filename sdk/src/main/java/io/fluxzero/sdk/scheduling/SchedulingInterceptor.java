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

package io.fluxzero.sdk.scheduling;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerDescriptor;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.ThreadLocalContext;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import io.fluxzero.sdk.tracking.handling.HandlerInterceptor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAmount;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static io.fluxzero.common.reflection.ReflectionUtils.ensureAccessible;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedMethods;
import static io.fluxzero.common.reflection.ReflectionUtils.getTypeAnnotation;
import static io.fluxzero.sdk.Fluxzero.currentIdentityProvider;
import static io.fluxzero.sdk.common.ClientUtils.getConsumerNamespace;
import static io.fluxzero.sdk.tracking.IndexUtils.indexFromTimestamp;
import static io.fluxzero.sdk.tracking.IndexUtils.millisFromIndex;
import static java.lang.String.format;
import static java.time.Duration.between;
import static java.time.Instant.ofEpochMilli;
import static java.time.temporal.ChronoUnit.MILLIS;
import static java.time.temporal.ChronoUnit.MINUTES;
import static java.util.Optional.ofNullable;

/**
 * Intercepts scheduled messages to handle periodic scheduling logic.
 * Framework initialization and rescheduling await STORED acknowledgement; framework cancellation retains SENT
 * acknowledgement. These internal completion requirements are independent of public convenience-method defaults.
 * <p>
 * This interceptor enables powerful scheduling features such as:
 * <ul>
 *     <li><strong>Initial scheduling of @Periodic types:</strong> When a handler method or its parameter type is annotated
 *     with {@link io.fluxzero.sdk.scheduling.Periodic}, this interceptor will automatically initialize the
 *     schedule at startup if {@code autoStart=true}.</li>
 *     <li><strong>Rescheduling on success or failure:</strong> Upon successful or failed invocation of a scheduled handler,
 *     this interceptor can reschedule the next invocation based on the result or according to cron/delay rules.</li>
 *     <li><strong>Metadata injection:</strong> Adds the {@code scheduleId} metadata to outgoing scheduled messages to
 *     support correlation and rescheduling.</li>
 *     <li><strong>Dynamic behavior based on handler return value:</strong> Supports dynamic rescheduling based on return
 *     types like {@link TemporalAmount}, {@link TemporalAccessor}, {@link Schedule}, or even a replacement payload object.</li>
 * </ul>
 *
 * <p>
 * Additionally, if the scheduled handler throws a {@link io.fluxzero.sdk.scheduling.CancelPeriodic} exception,
 * the schedule is permanently cancelled without logging an error.
 *
 * <p>
 * This interceptor is registered automatically with {@link Fluxzero}.
 *
 * @see io.fluxzero.sdk.scheduling.Periodic
 * @see io.fluxzero.sdk.scheduling.CancelPeriodic
 * @see io.fluxzero.sdk.scheduling.Schedule
 */
@Slf4j
public class SchedulingInterceptor implements DispatchInterceptor, HandlerInterceptor {

    @Override
    public Handler<DeserializingMessage> wrap(Handler<DeserializingMessage> handler) {
        return HandlerInterceptor.super.wrap(handler);
    }

    /** Initializes auto-start schedules for one handler in the namespace of the consumer it was assigned to. */
    public void initializePeriodicSchedules(Object target, String namespace) {
        Class<?> targetClass = target instanceof Handler<?> handler ? handler.getTargetClass() : asClass(target);
        List<Method> methods = getAnnotatedMethods(targetClass, HandleSchedule.class);
        Periodic selfPeriodic = null;
        for (Method method : methods) {
            Periodic periodic = method.getAnnotation(Periodic.class);
            if (method.getParameterCount() > 0) {
                Class<?> type = method.getParameters()[0].getType();
                periodic = periodic == null ? getTypeAnnotation(type, Periodic.class) : periodic;
                try {
                    initializePeriodicSchedule(type, periodic, namespace);
                } catch (Exception e) {
                    log.error("Failed to initialize periodic schedule on method {}. Continuing...", method, e);
                }
            } else if (selfPeriodic == null) {
                // Without a payload parameter, the method handles the @Periodic class that declares it.
                Periodic typePeriodic = getTypeAnnotation(targetClass, Periodic.class);
                selfPeriodic = typePeriodic == null ? null : periodic == null ? typePeriodic : periodic;
            }
        }
        if (selfPeriodic != null && autoStartsSelfHandlingPayloads(Fluxzero.get().propertySource())) {
            try {
                initializePeriodicSchedule(targetClass, selfPeriodic, namespace);
            } catch (Exception e) {
                log.error("Failed to initialize periodic schedule of {}. Continuing...", targetClass, e);
            }
        }
    }

    /**
     * Property that decides whether registering a {@link Periodic} payload class whose {@link HandleSchedule} method
     * has no payload parameter starts its schedule, and whether Spring applications discover such classes through
     * component scanning. Environment variable {@code FLUXZERO_SCHEDULING_AUTO_START_SELF_HANDLING}.
     * <p>
     * When absent, it is enabled from {@code fluxzero.defaults.version} {@code 2026.12.13}.
     */
    public static final String AUTO_START_SELF_HANDLING_PROPERTY = "fluxzero.scheduling.autoStartSelfHandling";

    private static final LocalDate AUTO_START_SELF_HANDLING_DEFAULTS_VERSION = LocalDate.of(2026, 12, 13);

    /**
     * Returns whether {@link Periodic} payloads that handle their own schedules start by themselves, as configured
     * by {@link #AUTO_START_SELF_HANDLING_PROPERTY} or, when it is absent, by the defaults version.
     *
     * @param propertySource the application's property source
     * @return {@code true} when such payloads start by themselves
     */
    public static boolean autoStartsSelfHandlingPayloads(PropertySource propertySource) {
        String configured = propertySource.get(AUTO_START_SELF_HANDLING_PROPERTY);
        return configured != null && !configured.isBlank() ? Boolean.parseBoolean(configured.trim())
                : ApplicationProperties.defaultsVersionAtLeast(propertySource, AUTO_START_SELF_HANDLING_DEFAULTS_VERSION);
    }

    protected void initializePeriodicSchedule(Class<?> payloadType, Periodic periodic) {
        initializePeriodicSchedule(payloadType, periodic, null);
    }

    protected void initializePeriodicSchedule(Class<?> payloadType, Periodic periodic, String namespace) {
        if (periodic == null) {
            return;
        }
        if (periodic.cron().isBlank() && periodic.delay() <= 0) {
            throw new IllegalStateException(FluxzeroErrors.periodicScheduleInvalid(payloadType).format());
        }
        if (periodic.autoStart()) {
            Fluxzero fluxzero = Fluxzero.get();
            Instant firstDeadline = firstDeadline(periodic, fluxzero.clock().instant());
            if (firstDeadline == null) {
                return; //cron schedule is disabled
            }
            String scheduleId = periodic.scheduleId().isEmpty() ? payloadType.getName() : periodic.scheduleId();
            Object payload;
            try {
                payload = ensureAccessible(payloadType.getConstructor()).newInstance();
            } catch (Exception e) {
                log.error("No default constructor found on @Periodic type: {}. "
                          + "Add a public default constructor or initialize this periodic schedule by hand",
                          payloadType, e);
                return;
            }
            Metadata metadata = ofNullable(fluxzero.userProvider()).flatMap(
                            p -> ofNullable(p.getSystemUser()).map(u -> p.addToMetadata(Metadata.empty(), u)))
                    .orElse(Metadata.empty());
            Schedule schedule = new Schedule(payload, markCron(metadata, periodic), scheduleId,
                                             firstDeadline.truncatedTo(MILLIS));
            initializePeriodicSchedule(fluxzero.messageScheduler().forNamespace(namespace), schedule, periodic);
        }
    }

    protected void initializePeriodicSchedule(MessageScheduler messageScheduler, Schedule schedule, Periodic periodic) {
        Optional<Schedule> currentSchedule = messageScheduler.getSchedule(schedule.getScheduleId());
        // A locally handled schedule lives in memory: a stored copy, e.g. from an earlier SDK version, is replaced
        if (currentSchedule.isEmpty() || messageScheduler instanceof DefaultMessageScheduler defaultScheduler
                                         && defaultScheduler.replaceStoredLocalSchedule(currentSchedule.get())) {
            AsyncCompletionScope.await(() -> messageScheduler.schedule(schedule, true, Guarantee.STORED));
        } else if (shouldReplacePeriodicSchedule(currentSchedule.get(), periodic)) {
            AsyncCompletionScope.await(() -> messageScheduler.schedule(schedule, false, Guarantee.STORED));
        }
    }

    protected boolean shouldReplacePeriodicSchedule(Schedule currentSchedule, Periodic periodic) {
        return wasCronScheduled(currentSchedule.getMetadata()) && !hasCronSchema(currentSchedule.getMetadata(), periodic);
    }

    protected Instant firstDeadline(Periodic periodic, Instant now) {
        return PeriodicSchedulingDefaults.firstDeadline(periodic, now);
    }

    protected Instant nextDeadline(Periodic periodic, Instant now) {
        return PeriodicSchedulingDefaults.nextDeadline(periodic, now);
    }

    @Override
    public Message interceptDispatch(Message message, MessageType messageType, String topic) {
        if (message instanceof Schedule schedule) {
            String branchId = "%s_%s".formatted(schedule.getScheduleId(), indexFromTimestamp(schedule.getDeadline()));
            message = message.withMetadata(
                    message.getMetadata()
                            .with(Schedule.scheduleIdMetadataKey, schedule.getScheduleId())
                            .withTrace("$branchId", branchId));
        }
        return message;
    }

    @Override
    public Function<DeserializingMessage, Object> interceptHandling(Function<DeserializingMessage, Object> function,
                                                                    HandlerInvoker invoker) {
        PreparedHandlerInterceptor prepared = prepare(invoker);
        return prepared.interceptHandling(function, invoker);
    }

    @Override
    public PreparedHandlerInterceptor prepare(HandlerDescriptor handler) {
        Periodic methodPeriodic = ofNullable(handler.getMethod())
                .map(method -> method.getAnnotation(Periodic.class)).orElse(null);
        return (schedule, descriptor, combiner, next) -> {
            if (schedule.getMessageType() == MessageType.SCHEDULE
                && !schedule.getMetadata().containsKey(Schedule.loggedLocallyMetadataKey)) {
                long deadline = millisFromIndex(schedule.getIndex());
                Periodic periodic = methodPeriodic == null
                        ? getTypeAnnotation(schedule.getPayloadClass(), Periodic.class) : methodPeriodic;
                if (periodic != null && PeriodicSchedulingDefaults.isDisabledCron(periodic)) {
                    log.warn("Periodic scheduling is disabled for {}. Ignoring schedule {}.",
                             schedule.getPayloadClass(), schedule.getMessageId());
                    return null; //schedule is disabled. Don't invoke handler anymore.
                }
                Object result;
                Instant now = ofEpochMilli(deadline);
                try {
                    result = next.apply(schedule, descriptor, combiner);
                } catch (Throwable e) {
                    return handleExceptionalResult(e, schedule, now, periodic);
                }
                return handleResult(result, schedule, now, periodic);
            }
            return next.apply(schedule, descriptor, combiner);
        };
    }

    @Override
    public boolean supportsPreparation() {
        return true;
    }

    protected Object handleResult(Object result, DeserializingMessage schedule, Instant now, Periodic periodic) {
        if (result instanceof CompletionStage<?> f) {
            f.whenComplete(ThreadLocalContext.capture().wrap((r, e) -> {
                if (e == null) {
                    handleResult(r, schedule, now, periodic);
                } else {
                    try {
                        handleExceptionalResult(e, schedule, now, periodic);
                    } catch (Throwable ignored) {
                    }
                }
            }));
            return result;
        } else if (result instanceof TemporalAmount delay) {
            scheduleOverride(schedule, now.plus(delay), periodic);
        } else if (result instanceof TemporalAccessor deadline) {
            scheduleOverride(schedule, Instant.from(deadline), periodic);
        } else if (result instanceof Schedule) {
            schedule((Schedule) result, schedule);
        } else if (result != null) {
            Metadata metadata = schedule.getMetadata();
            Object nextPayload = result;
            if (result instanceof Message) {
                metadata = ((Message) result).getMetadata();
                nextPayload = ((Message) result).getPayload();
            }
            if (nextPayload != null && schedule.getPayloadClass().isAssignableFrom(nextPayload.getClass())) {
                if (periodic == null) {
                    Instant dispatched = schedule.getTimestamp();
                    Duration previousDelay = between(dispatched, now);
                    if (previousDelay.compareTo(Duration.ZERO) > 0) {
                        schedule(nextPayload, metadata, now.plus(previousDelay), schedule);
                    } else {
                        log.info("Delay between the time this schedule was created and scheduled is <= 0, "
                                 + "rescheduling with delay of 1 minute");
                        schedule(nextPayload, metadata, now.plus(Duration.of(1, MINUTES)), schedule);
                    }
                } else {
                    schedule(nextPayload, metadata, nextDeadline(periodic, now), periodic, schedule);
                }
            } else if (periodic != null) {
                schedule(schedule, nextDeadline(periodic, now), periodic);
            }
        } else if (periodic != null) {
            schedule(schedule, nextDeadline(periodic, now), periodic);
        }
        return result;
    }

    @SneakyThrows
    protected Object handleExceptionalResult(Throwable result, DeserializingMessage schedule, Instant now,
                                             Periodic periodic) {
        if (result instanceof CancelPeriodic) {
            String scheduleId = ofNullable(schedule.getMetadata().get(Schedule.scheduleIdMetadataKey))
                    .or(() -> ofNullable(periodic).map(Periodic::scheduleId))
                    .orElseGet(() -> schedule.getPayloadClass().getName());
            log.info("Periodic schedule {} will be cancelled.", scheduleId);
            MessageScheduler scheduler = scheduler(schedule);
            if (scheduler.getClass() == DefaultMessageScheduler.class) {
                ((DefaultMessageScheduler) scheduler).cancelScheduleAndWait(scheduleId);
            } else {
                // Preserve custom schedulers and subclasses overriding the existing cancellation contract.
                scheduler.cancelSchedule(scheduleId);
            }
            return null;
        }
        if (periodic != null && periodic.continueOnError()) {
            if (periodic.delayAfterError() >= 0) {
                long delay = periodic.timeUnit().toMillis(periodic.delayAfterError());
                scheduleOverride(schedule, now.plusMillis(delay), periodic);
            } else {
                schedule(schedule, nextDeadline(periodic, now), periodic);
            }
        }
        throw result;
    }

    private void scheduleOverride(DeserializingMessage message, Instant instant, Periodic periodic) {
        // Explicit times override cron metadata. Only periodic chains keep the previous millisecond cadence.
        schedule(message.getPayload(), clearCron(message.getMetadata()),
                 periodic == null ? instant : instant.truncatedTo(MILLIS), message);
    }

    private void schedule(DeserializingMessage message, Instant instant, Periodic periodic) {
        schedule(message.getPayload(), message.getMetadata(), instant, periodic, message);
    }

    private void schedule(Object payload, Metadata metadata, Instant instant, DeserializingMessage source) {
        String id = metadata.getOrDefault(Schedule.scheduleIdMetadataKey, currentIdentityProvider().nextTechnicalId());
        scheduleInternal(new Schedule(payload, metadata, id, instant), source);
    }

    private void schedule(Object payload, Metadata metadata, Instant instant, Periodic periodic,
                          DeserializingMessage source) {
        if (instant != null) {
            schedule(payload, markCron(metadata, periodic), instant.truncatedTo(MILLIS), source);
        }
    }

    private void schedule(Schedule schedule, DeserializingMessage source) {
        scheduleInternal(schedule.withMetadata(clearCron(schedule.getMetadata())), source);
    }

    private void scheduleInternal(Schedule schedule, DeserializingMessage source) {
        try {
            AsyncCompletionScope.await(() -> scheduler(source).schedule(
                    ScheduleParents.inherit(schedule, source.getMetadata()), false, Guarantee.STORED));
        } catch (Exception e) {
            log.error("Failed to reschedule a {}", schedule.getPayloadClass(), e);
        }
    }

    private MessageScheduler scheduler(DeserializingMessage source) {
        return Fluxzero.get().messageScheduler().forNamespace(getConsumerNamespace(source));
    }

    private static Metadata markCron(Metadata metadata, Periodic periodic) {
        return PeriodicSchedulingDefaults.isCronBased(periodic)
                ? metadata.with(PeriodicSchedulingDefaults.CRON_SCHEMA_METADATA_KEY,
                                PeriodicSchedulingDefaults.cronSchema(periodic))
                : clearCron(metadata);
    }

    private static Metadata clearCron(Metadata metadata) {
        return metadata.without(PeriodicSchedulingDefaults.CRON_SCHEMA_METADATA_KEY);
    }

    private static boolean wasCronScheduled(Metadata metadata) {
        return metadata.containsKey(PeriodicSchedulingDefaults.CRON_SCHEMA_METADATA_KEY);
    }

    private static boolean hasCronSchema(Metadata metadata, Periodic periodic) {
        return PeriodicSchedulingDefaults.isCronBased(periodic)
               && Objects.equals(metadata.get(PeriodicSchedulingDefaults.CRON_SCHEMA_METADATA_KEY),
                                 PeriodicSchedulingDefaults.cronSchema(periodic));
    }
}
