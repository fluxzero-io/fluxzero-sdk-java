/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.configuration;

import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.search.SearchCollectionType;
import io.fluxzero.common.application.ApplicationEnvironmentPropertiesSource;
import io.fluxzero.common.application.ApplicationPropertiesSource;
import io.fluxzero.common.application.DecryptingPropertySource;
import io.fluxzero.common.application.DefaultPropertySource;
import io.fluxzero.common.application.EnvironmentVariablesSource;
import io.fluxzero.common.application.FluxzeroAdditionalPropertiesSource;
import io.fluxzero.common.application.FluxzeroPropertiesSource;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.application.SystemPropertiesSource;
import io.fluxzero.common.encryption.Encryption;
import io.fluxzero.common.encryption.NoOpEncryption;
import io.fluxzero.sdk.Fluxzero;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Central utility for resolving configuration properties within a Fluxzero application.
 *
 * <p>This class delegates to a layered {@link PropertySource}, typically obtained from the active
 * {@link io.fluxzero.sdk.Fluxzero} instance. If no context-bound property source is present, it falls
 * back to a {@link DecryptingPropertySource} that wraps the default layered {@link DefaultPropertySource}.
 *
 * <p>Property sources are accessed in a prioritized order:
 * <ol>
 *   <li>{@link EnvironmentVariablesSource} – highest precedence</li>
 *   <li>{@link SystemPropertiesSource}</li>
 *   <li>{@link FluxzeroAdditionalPropertiesSource} – extra locations declared with
 *       {@code FLUXZERO_CONFIG_LOCATIONS}</li>
 *   <li>{@link ApplicationEnvironmentPropertiesSource} – e.g. application-dev.properties</li>
 *   <li>{@link ApplicationPropertiesSource} – fallback base configuration from application.properties</li>
 *   <li>{@link FluxzeroPropertiesSource} – Fluxzero-specific SDK defaults from fluxzero.properties or fluxzero.json</li>
 * </ol>
 *
 * <p>Property resolution supports typed access, default values, encryption, and template substitution.
 *
 * <p>Common usage:
 * <pre>{@code
 * String token = ApplicationProperties.getProperty("FLUXZERO_API_TOKEN");
 * boolean featureEnabled = ApplicationProperties.getBooleanProperty("my.feature.enabled", true);
 * }</pre>
 *
 * @see PropertySource
 * @see DefaultPropertySource
 * @see DecryptingPropertySource
 */
@Slf4j
public class ApplicationProperties {
    /**
     * Enables creation of managed keys and automatic command cleanup from defaults version 2026.12.20.
     * Writers still link existing managed keys when this switch is off.
     * Environment variable: {@code FLUXZERO_PROTECTED_DATA_MANAGE_LIFECYCLE}.
     */
    public static final String MANAGE_PROTECTED_DATA_LIFECYCLE_PROPERTY = "fluxzero.protectedData.manageLifecycle";

    /** Default deletion choice. Environment variable {@code FLUXZERO_PROTECTED_DATA_DROP_ON_MODEL_DELETION}. */
    public static final String DROP_ON_MODEL_DELETION_PROPERTY = "fluxzero.protectedData.dropOnModelDeletion";
    private static final LocalDate PROTECTED_DATA_DEFAULTS_VERSION = LocalDate.of(2026, 12, 20);

    static boolean protectedDataDefault(PropertySource source, String property) {
        String configured = source.get(property);
        return configured == null ? defaultsVersionAtLeast(source, PROTECTED_DATA_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Identity of the platform task that hosts the application, configured by {@code fluxzero.task.id}. The environment name is
     * {@code FLUXZERO_TASK_ID}; {@code FLUX_TASK_ID} remains supported as a legacy alias.
     */
    public static final String TASK_ID_PROPERTY = "FLUXZERO_TASK_ID";

    /** Legacy alias for {@link #TASK_ID_PROPERTY}. */
    public static final String LEGACY_TASK_ID_PROPERTY = "FLUX_TASK_ID";

    /**
     * Optional unique client-instance ID, configured by {@code fluxzero.client.id}. The environment name is
     * {@code FLUXZERO_CLIENT_ID}; {@code FLUX_CLIENT_ID} remains supported as a legacy alias.
     */
    public static final String CLIENT_ID_PROPERTY = "FLUXZERO_CLIENT_ID";

    /** Legacy alias for {@link #CLIENT_ID_PROPERTY}. */
    public static final String LEGACY_CLIENT_ID_PROPERTY = "FLUX_CLIENT_ID";

    /**
     * Optional version of the deployed application. When configured, Fluxzero adds the value to the correlation
     * metadata of every outgoing message under {@code $applicationVersion}. The default environment-variable alias is
     * {@code FLUXZERO_APPLICATION_VERSION}.
     */
    public static final String APPLICATION_VERSION_PROPERTY = "fluxzero.application.version";

    /**
     * Optional literal prefix for every persisted logical {@code @Model} name in one application.
     * <p>
     * Fluxzero does not insert a separator. For example, prefix {@code billing} and Model name {@code Invoice}
     * resolve to {@code billingInvoice}. Applications that share a Runtime namespace can use this to avoid Model-name
     * collisions. Changing the prefix changes durable Model identity and requires an application-managed data
     * transition.
     */
    public static final String MODEL_NAME_PREFIX_PROPERTY = "fluxzero.model.namePrefix";

    /**
     * Application delivery default for outgoing SDK operations. The conventional environment
     * variable is {@code FLUXZERO_PUBLISHING_DEFAULT_GUARANTEE}. Values are {@code NONE}, {@code SENT}, and
     * {@code STORED}; an explicit value overrides the SDK major-version default.
     */
    public static final String DEFAULT_DELIVERY_GUARANTEE_PROPERTY = "fluxzero.publishing.defaultGuarantee";


    /**
     * Resolves request/reply delivery from the shared {@link #DEFAULT_DELIVERY_GUARANTEE_PROPERTY}.
     * Without an override SDK 2.x uses {@link Guarantee#STORED} and SDK 1.x retains {@link Guarantee#SENT}.
     * The defaults version has no effect. Explicit NONE, SENT and STORED are all honored.
     * Business responses remain independent of publication acknowledgments.
     *
     * @param propertySource application-local properties
     * @return a concrete delivery guarantee
     * @throws IllegalArgumentException if an explicit guarantee is invalid
     */
    public static Guarantee getRequestDeliveryGuarantee(PropertySource propertySource) {
        return getDefaultDeliveryGuarantee(propertySource);
    }

    /**
     * Resolves the application delivery default using the owning component's property source.
     * SDK 2.x uses {@link Guarantee#STORED} without an override; SDK 1.x normally uses {@link Guarantee#NONE}, retaining stronger legacy operation defaults when unconfigured.
     * This setting is independent of the defaults date. Invalid values, including unresolved {@code DEFAULT}, fail.
     *
     * @param propertySource application-local properties
     * @return a concrete delivery guarantee
     */
    public static Guarantee getDefaultDeliveryGuarantee(PropertySource propertySource) {
        String configured = propertySource.get(DEFAULT_DELIVERY_GUARANTEE_PROPERTY);
        if (configured != null) {
            try {
                Guarantee result = Guarantee.valueOf(configured.trim().toUpperCase(java.util.Locale.ROOT));
                if (result != Guarantee.DEFAULT) {
                    return result;
                }
            } catch (IllegalArgumentException ignored) {
                // Report the accepted values consistently, including for DEFAULT and blank overrides.
            }
            throw new IllegalArgumentException("Property `" + DEFAULT_DELIVERY_GUARANTEE_PROPERTY
                                               + "` must be NONE, SENT, or STORED");
        }
        return Guarantee.STORED;
    }

    /**
     * Requires exact historical values in Graph views instead of using current DOCUMENT-only values when history
     * is unavailable. Environment variable: {@code FLUXZERO_MODEL_GRAPH_STRICT}. Defaults to false, independently
     * of {@code fluxzero.defaults.version}. Mutations, assertions and replay always remain strict.
     */
    public static final String GRAPH_STRICT_PROPERTY = "fluxzero.model.graph.strict";

    /** Resolves Graph strictness from the application's own property source. */
    public static boolean graphStrict(PropertySource propertySource) {
        return propertySource.getBoolean(GRAPH_STRICT_PROPERTY);
    }

    /**
     * Selects whether a {@code User} parameter of a replayed Model event falls back to the active user, that is, the
     * user that triggers the replay, when the event itself identifies no user. Environment variable:
     * {@code FLUXZERO_MODEL_REPLAY_ACTIVE_USER_FALLBACK}. Defaults to {@code false}, independently of
     * {@code fluxzero.defaults.version}: the user then comes from the user or user ID in the event's metadata and is
     * {@code null} when it has neither. Set it to {@code true} to restore the fallback.
     */
    public static final String MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY = "fluxzero.model.replayActiveUserFallback";

    /**
     * Same choice as {@link #MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY} for events of legacy aggregates. Environment
     * variable: {@code FLUXZERO_AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK}. Defaults to {@code true}, which retains the
     * fallback to the user that triggers the replay; set it to {@code false} to resolve the user from the event only.
     */
    public static final String AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY =
            "fluxzero.aggregate.replayActiveUserFallback";

    /** Resolves the replay fallback for Models from the owning application's source at configuration time. */
    public static boolean modelReplayActiveUserFallback(PropertySource source) {
        return replayActiveUserFallback(source, MODEL_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, false);
    }

    /** Resolves the replay fallback for legacy aggregates from the owning application's source. */
    public static boolean aggregateReplayActiveUserFallback(PropertySource source) {
        return replayActiveUserFallback(source, AGGREGATE_REPLAY_ACTIVE_USER_FALLBACK_PROPERTY, true);
    }

    private static boolean replayActiveUserFallback(PropertySource source, String property, boolean defaultValue) {
        String configured = source.get(property);
        return configured == null ? defaultValue : Boolean.parseBoolean(configured.trim());
    }

    /** Interceptor input validation override; environment variable FLUXZERO_INTERCEPT_APPLY_ASSERT_CURRENT. */
    public static final String ASSERT_CURRENT_PROPERTY = "fluxzero.interceptApply.assertCurrent";
    private static final LocalDate ASSERT_CURRENT_DEFAULTS_VERSION = LocalDate.of(2026, 10, 4);

    /** Resolves interceptor input validation from the active application at configuration time. */
    public static boolean assertCurrent() { return assertCurrent(getPropertySource()); }

    /** Resolves interceptor input validation from the owning application's source at configuration time. */
    public static boolean assertCurrent(PropertySource source) {
        String configured = source.get(ASSERT_CURRENT_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, ASSERT_CURRENT_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /** Annotation-independent search profile; environment variable FLUXZERO_SEARCH_COLLECTION_VALUES. */
    public static final String COLLECTION_VALUES_PROPERTY = "fluxzero.search.collectionValues";
    private static final LocalDate COLLECTION_VALUES_DEFAULTS_VERSION = LocalDate.of(2026, 10, 9);

    /** Resolves the search profile once from the owning application's property source. */
    public static boolean collectionValues(PropertySource source) {
        String configured = source.get(COLLECTION_VALUES_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, COLLECTION_VALUES_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Selects whether typed identifiers are stored and matched as {@link io.fluxzero.common.search.Facet facets} by
     * functional ID, without prefix, from defaults version 2027.01.01. Without it they are stored by {@code toString()},
     * so {@code matchFacet} does not find an identifier that has a prefix. An existing application with such facets
     * sets this to {@code false} to keep the old behavior, or stores its documents again. Until then only a search by
     * typed identifier finds them; text searches and facet counts see the old value.
     * Environment variable: {@code FLUXZERO_SEARCH_FUNCTIONAL_ID_FACETS}.
     */
    public static final String FUNCTIONAL_ID_FACETS_PROPERTY = "fluxzero.search.functionalIdFacets";
    private static final LocalDate FUNCTIONAL_ID_FACETS_DEFAULTS_VERSION = LocalDate.of(2027, 1, 1);

    /** Resolves the form of identifier facets once from the owning application's property source. */
    public static boolean functionalIdFacets(PropertySource source) {
        String configured = source.get(FUNCTIONAL_ID_FACETS_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, FUNCTIONAL_ID_FACETS_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Prefix of the retention time of a single search collection, followed by the exact name of that collection. For
     * example {@code fluxzero.search.retention.minutes=P7D}, or {@code "-"} to disable retention. This replaces the
     * retention time in annotations of types that are stored in the collection. A blank value counts as not
     * configured, but also hides values from sources with a lower precedence. A retention time is rejected if the
     * collection holds the state of Models that are not event-sourced, or if the first write contains such an
     * Aggregate. Do not write those to it later.
     * <p>
     * Environment variable: {@code FLUXZERO_SEARCH_RETENTION_MINUTES}. Like any property in Spring Boot, it can also
     * apply to a collection whose name only differs in case or punctuation.
     */
    public static final String COLLECTION_RETENTION_PROPERTY_PREFIX = "fluxzero.search.retention.";

    /**
     * Prefix of the storage type of a single search collection, followed by the exact name of that collection. For
     * example {@code fluxzero.search.storage.logins=auditTrail}. The default is {@code regular}. This only has an effect
     * on collections that do not exist yet. It is ignored if the collection stores Models, or if the first write
     * contains an Aggregate or stateful handler, because those documents have to be updated. Writes fail as long as the
     * value is invalid. A blank value counts as not configured.
     * Environment variable: {@code FLUXZERO_SEARCH_STORAGE_LOGINS}.
     */
    public static final String COLLECTION_STORAGE_PROPERTY_PREFIX = "fluxzero.search.storage.";

    /** Returns the configured retention time of the given search collection, or {@code null} if there is none. */
    public static String collectionRetention(PropertySource source, String collection) {
        return getNonBlankProperty(source, COLLECTION_RETENTION_PROPERTY_PREFIX + collection);
    }

    /** Returns the configured storage type of the given search collection, which is regular by default. */
    public static SearchCollectionType collectionStorage(PropertySource source, String collection) {
        String name = COLLECTION_STORAGE_PROPERTY_PREFIX + collection;
        String configured = getNonBlankProperty(source, name);
        return configured == null ? SearchCollectionType.regular
                : Stream.of(SearchCollectionType.regular, SearchCollectionType.auditTrail)
                        .filter(type -> type.name().equalsIgnoreCase(configured)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Property `%s` must be regular or auditTrail".formatted(name)));
    }

    private static String getNonBlankProperty(PropertySource source, String name) {
        String value = source.get(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** Property-aware Model identity selection override. Requires a Runtime advertising identity selection version 1. */
    public static final String MODEL_ALIAS_TARGETS_PROPERTY = "fluxzero.model.aliasTargets";
    private static final LocalDate MODEL_ALIAS_TARGETS_DEFAULTS_VERSION = LocalDate.of(2026, 10, 18);

    /** Resolves Model identity selection from the owning application's property source. */
    public static boolean modelAliasTargets(PropertySource source) {
        String configured = source.get(MODEL_ALIAS_TARGETS_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, MODEL_ALIAS_TARGETS_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Reports a missing Model or entity as a {@link io.fluxzero.sdk.tracking.handling.NotFoundException}, which the
     * default web response mapper answers with 404; environment variable FLUXZERO_ERRORS_NOT_FOUND_EXCEPTION.
     * Applications that receive the error as a request result need an SDK that contains that class.
     */
    public static final String NOT_FOUND_EXCEPTION_PROPERTY = "fluxzero.errors.notFoundException";
    /**
     * Answers an {@link io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException} with 403 Forbidden
     * instead of 401 in the default web response mapper; environment variable FLUXZERO_WEB_FORBIDDEN_STATUS.
     */
    public static final String WEB_FORBIDDEN_STATUS_PROPERTY = "fluxzero.web.forbiddenStatus";
    private static final LocalDate ERROR_STATUS_DEFAULTS_VERSION = LocalDate.of(2026, 12, 10);

    /**
     * Makes {@link #encryptValue(String)} fail when no encryption key is configured, instead of returning a value that
     * is marked as encrypted but holds the plaintext; environment variable FLUXZERO_ENCRYPTION_REQUIRE_KEY. Reading
     * values is not affected.
     */
    public static final String REQUIRE_ENCRYPTION_KEY_PROPERTY = "fluxzero.encryption.requireKey";
    private static final LocalDate REQUIRE_ENCRYPTION_KEY_DEFAULTS_VERSION = LocalDate.of(2026, 12, 12);

    /** Resolves the missing-Model error type from the active application. */
    public static boolean notFoundException() { return notFoundException(getPropertySource()); }

    /** Resolves the missing-Model error type from the owning application's property source. */
    public static boolean notFoundException(PropertySource source) {
        String configured = source.get(NOT_FOUND_EXCEPTION_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, ERROR_STATUS_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /** Resolves the status for an unauthorized web request from the active application. */
    public static boolean webForbiddenStatus() { return webForbiddenStatus(getPropertySource()); }

    /** Resolves the status for an unauthorized web request from the owning application's property source. */
    public static boolean webForbiddenStatus(PropertySource source) {
        String configured = source.get(WEB_FORBIDDEN_STATUS_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, ERROR_STATUS_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    private static final DateTimeFormatter DEFAULTS_VERSION_FORMAT = DateTimeFormatter.ofPattern("uuuu.MM.dd");

    /**
     * Selects the versioned Fluxzero default behavior profile for applications that do not configure each default
     * explicitly.
     * <p>
     * Existing applications can omit this property to keep compatibility defaults. New applications can set a value in
     * {@code yyyy.MM.dd} format to opt into all default changes introduced on or before that date. Each default can
     * still be overridden by its own dedicated property.
     * <table>
     *     <caption>Versioned defaults</caption>
     *     <tr>
     *         <th>Defaults version</th>
     *         <th>Equivalent property</th>
     *         <th>Behavior</th>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.05.20}</td>
     *         <td>{@code fluxzero.tracking.unconfiguredHandlerConsumerMode = perHandler}</td>
     *         <td>Handlers without an explicit consumer get an isolated generated default consumer per handler class,
     *         instead of joining the shared application default consumer for the message type.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.05.21}</td>
     *         <td>{@code fluxzero.scheduling.periodic.useDefaultInitialDelay = true}</td>
     *         <td>{@code @Periodic} schedules without an explicit {@code initialDelay} use their natural first
     *         deadline: fixed-delay schedules first run after {@code delay}, and cron schedules first run at the next
     *         cron match. Use {@code initialDelay = 0} for an immediate first run.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.05.25}</td>
     *         <td>{@code fluxzero.cache.mode = adaptive}</td>
     *         <td>The default aggregate cache uses a count-bounded hard-reference cache. Applications can keep the old
     *         behavior with {@code fluxzero.cache.mode = softRef}. Tracking caches are not changed by this defaults
     *         version and require an explicit {@code fluxzero.tracking.cache.mode} setting.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.06.09}</td>
     *         <td>{@code fluxzero.aggregate.commitPolicy = async_after_handler_await_after_batch}<br>
     *         {@code fluxzero.model.commitPolicy = async_after_handler_await_after_batch}</td>
     *         <td>Aggregates and independent models using their default commit policy start commits after their
     *         handlers and wait for all started commits together at the end of the current message batch. Existing
     *         aggregate applications can retain compatibility behavior with
     *         {@code fluxzero.aggregate.commitPolicy = sync_after_batch}. Independent models use the new behavior
     *         regardless of the defaults version and can opt out explicitly.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.06.20}</td>
     *         <td>{@code fluxzero.tracking.defaultHandlingMode.webrequest = async}</td>
     *         <td>Web request handlers assigned through default consumers are invoked on worker threads by default.
     *         Existing applications can keep synchronous handling with
     *         {@code fluxzero.tracking.defaultHandlingMode.webrequest = sync} or by configuring the web request default
     *         consumer with {@code handlingMode = SYNC}.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.07.27}</td>
     *         <td>{@code fluxzero.tracking.unconfiguredHandlerConsumerMode = perPackage}</td>
     *         <td>Handlers without an explicit consumer share one generated consumer per exact handler package and
     *         message type. Explicit class/package consumers and custom configurations remain more specific.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.08.04}</td>
     *         <td>{@code fluxzero.auth.useUserIdMetadata = true}</td>
     *         <td>{@link io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider} writes {@code $system}
     *         for the system user and {@link io.fluxzero.sdk.tracking.handling.authentication.User#id()} for regular
     *         users. It resolves
     *         {@code $system} to the system user and other values through {@code getUserById}. Existing applications can
     *         keep serialized user objects with {@code fluxzero.auth.useUserIdMetadata = false}.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.08.26}</td>
     *         <td>{@code fluxzero.web.defaultRedirectPolicy = SAME_ORIGIN}</td>
     *         <td>Outbound web requests using {@link io.fluxzero.sdk.web.RedirectPolicy#DEFAULT} only follow
     *         redirects within the original scheme, host, and effective port. Existing applications can retain normal
     *         JDK redirects with {@code fluxzero.web.defaultRedirectPolicy = ALLOW}; {@code NEVER} disables
     *         redirects explicitly.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.09.09}</td>
     *         <td>{@code fluxzero.websocket.reconnectBackoff.enabled = true}</td>
     *         <td>WebSocket reconnects use equal jitter over a capped exponential delay instead of retrying every
     *         second. Existing applications can retain the fixed interval with
     *         {@code fluxzero.websocket.reconnectBackoff.enabled = false}.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.09.10}</td>
     *         <td>{@code fluxzero.eventsourcing.maxFetchBytes = 104857600}</td>
     *         <td>Aggregate-history pages request at most 100 MiB of serialized event payload. Existing applications
     *         can retain count-only pages with {@code fluxzero.eventsourcing.maxFetchBytes = 0}.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.09.10}</td>
     *         <td>{@code fluxzero.model.automaticRouting = true}</td>
     *         <td>Commands with one statically unambiguous Model apply and single-Model events use the canonical
     *         Model ID as routing fallback. Explicit segments and routing declarations always take precedence.
     *         Set the property to {@code false} to retain compatibility behavior.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.10.04}</td>
     *         <td>{@code fluxzero.interceptApply.assertCurrent = true}</td>
     *         <td>Validating apply operations also check the input of each selected interceptor before transformation.
     *         Set the property to false to preserve replacement-only validation; explicit interceptor overrides win.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.10.09}</td>
     *         <td>{@code fluxzero.search.collectionValues = true}</td>
     *         <td>Ranges use min/max interval overlap; ascending field sorting uses MIN, descending MAX, missing values last.
     *         Requires a compatible Runtime; incomplete indexed extrema retain legacy behavior until application reindexing.
     *         This fallback includes explicit MIN/MAX. Set false for legacy behavior.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.10.18}</td>
     *         <td>{@code fluxzero.model.aliasTargets = true}</td>
     *         <td>Model mutation ID properties select primary IDs; matching alias properties select canonical owners.
     *         Requires Runtime identity-selection version 1. Set false to retain compatibility selection.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.10}</td>
     *         <td>{@code fluxzero.errors.notFoundException = true}<br>{@code fluxzero.web.forbiddenStatus = true}</td>
     *         <td>A missing Model or entity is reported as a {@code NotFoundException} (an
     *         {@code IllegalCommandException}), which the default web response mapper answers with 404 instead of 403.
     *         An {@code UnauthorizedException} is answered with 403 instead of 401; an unauthenticated request stays
     *         401. Applications that receive a {@code NotFoundException} as a request result need an SDK that contains
     *         the class. Set a property to false to retain the previous behavior.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.11}</td>
     *         <td>{@code fluxzero.auth.useUserIdMetadata} follows the user provider</td>
     *         <td>{@link io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider} writes the sender of a
     *         message as a user ID only when the provider implements
     *         {@link io.fluxzero.sdk.tracking.handling.authentication.ResolvesUsersById}, and as a complete user
     *         otherwise. User IDs that are already stored stay readable through {@code getUserById}. Set
     *         {@code fluxzero.auth.useUserIdMetadata = true} to keep writing IDs without the interface, or
     *         {@code false} to write complete users.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.12}</td>
     *         <td>{@code fluxzero.encryption.requireKey = true}</td>
     *         <td>{@link #encryptValue(String)} fails when no encryption key is configured, instead of returning
     *         {@code encrypted|no-op|<value>} with the value in readable form. Existing values, including that form,
     *         stay readable. Set the property to false to retain the previous behavior.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.17}</td>
     *         <td>{@code fluxzero.web.native.honorRetryAfter = true}</td>
     *         <td>Eligible native HTTP retries respect the server's minimum delay. The override accepts
     *         {@code true} or {@code false}. Set
     *         {@code FLUXZERO_WEB_NATIVE_HONOR_RETRY_AFTER=false} to retain local delays.
     *         This setting only affects the native HTTP client.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.20}</td>
     *         <td>{@code fluxzero.protectedData.manageLifecycle=true} and
     *             {@code fluxzero.protectedData.dropOnModelDeletion=true}</td>
     *         <td>Create managed keys and release unused automatic command inputs. Existing managed keys
     *         still receive links when reused. Independently choose whether permanent deletion removes
     *         values losing their last reference. On older peers
     *         these defaults preserve ordinary storage and retain values. An explicit true for deletion
     *         requires Runtime support.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.21}</td>
     *         <td>{@code fluxzero.auth.broadMethodSelection=true}</td>
     *         <td>Let the sender choose between equally specific handler methods across declarations.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2026.12.22}</td>
     *         <td>{@code fluxzero.test.isolateTestHandlers=true}</td>
     *         <td>In a {@code TestFixture}, give handler classes from test sources that have no consumer
     *         configuration a default consumer apart from the application's handlers.</td>
     *     </tr>
     *     <tr>
     *         <td>{@code >= 2027.01.01}</td>
     *         <td>{@code fluxzero.search.functionalIdFacets = true}</td>
     *         <td>A {@code @Facet} on a typed ID is stored by functional ID instead of with its prefix, and
     *         {@code matchFacet} finds it by typed ID. An existing application with such facets sets this to
     *         {@code false} to keep the old behavior, or stores its documents again.</td>
     *     </tr>
     * </table>
     * <p>
     * Consumer delivery filtering and fifteen-minute idle reads are enabled automatically on supporting Runtime
     * connections, independently of this date. Override with {@code fluxzero.tracking.consumerFiltering} or
     * {@code fluxzero.tracking.maxWaitDuration}; unsupported peers retain broad delivery and the historic scan wait.
     * <p>
     * EVENT trackers can share one extra WebSocket for catch-up reads regardless of this date.
     * Set {@code fluxzero.tracking.event.replaySessions} ({@code FLUXZERO_TRACKING_EVENT_REPLAY_SESSIONS})
     * to zero to disable isolation or two to allow a second connection.
     * <p>
     * Independent Model conflict handling defaults to {@code RETRY} for updates and creations regardless of this
     * version. Override it with {@code fluxzero.model.conflictPolicy} ({@code FLUXZERO_MODEL_CONFLICT_POLICY})
     * or explicit builder/Model/Apply configuration. Create-only compatibility remains a separate check.
     * <p>
     * Outgoing delivery defaults to STORED in SDK 2.x and normally NONE in SDK 1.x, independently of this date.
     * Unconfigured 1.x scheduling clients and cancellation retain SENT.
     * Override it with {@link #DEFAULT_DELIVERY_GUARANTEE_PROPERTY}.
     * Remote request/reply separately defaults to STORED in SDK 2.x and SENT in SDK 1.x.
     * The same {@link #DEFAULT_DELIVERY_GUARANTEE_PROPERTY} overrides request/reply; the defaults date has no effect.
     * <p>
     * Memory-aware cache pressure can be tuned with
     * {@code fluxzero.cache.memoryPressure.heapThresholdPercent},
     * {@code fluxzero.cache.memoryPressure.gcTimeThresholdPercent}, and
     * {@code fluxzero.cache.memoryPressure.trimRatioPercent}. The amount evicted in a single pass is also capped by
     * {@code fluxzero.cache.memoryPressure.maxTrimWeight}.
     */
    public static final String DEFAULTS_VERSION_PROPERTY = "fluxzero.defaults.version";

    private static final LocalDate BROAD_METHOD_SELECTION_VERSION = LocalDate.of(2026, 12, 21);

    /**
     * Resolves {@code fluxzero.auth.broadMethodSelection} ({@code FLUXZERO_AUTH_BROAD_METHOD_SELECTION})
     * against the application's own properties. An explicit setting takes precedence over versioned defaults.
     */
    public static boolean broadMethodSelection(PropertySource source) {
        String configured = source.get("fluxzero.auth.broadMethodSelection");
        return configured == null ? defaultsVersionAtLeast(source, BROAD_METHOD_SELECTION_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Returns the active Fluxzero defaults version, or {@code null} when compatibility defaults are used.
     */
    public static LocalDate getDefaultsVersion() {
        return getDefaultsVersion(getPropertySource());
    }

    /**
     * Returns the Fluxzero defaults version from the given source, or {@code null} when compatibility defaults are used.
     *
     * @throws IllegalArgumentException if {@link #DEFAULTS_VERSION_PROPERTY} is not in {@code yyyy.MM.dd} format
     */
    public static LocalDate getDefaultsVersion(PropertySource propertySource) {
        String value = propertySource.get(DEFAULTS_VERSION_PROPERTY);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim(), DEFAULTS_VERSION_FORMAT);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Property `%s` must use format `yyyy.MM.dd`, but found `%s`"
                                                       .formatted(DEFAULTS_VERSION_PROPERTY, value), e);
        }
    }

    /**
     * Returns whether the active defaults version opts into behavior introduced on or before the given date.
     */
    public static boolean defaultsVersionAtLeast(LocalDate version) {
        return defaultsVersionAtLeast(getPropertySource(), version);
    }

    /**
     * Returns whether the given source opts into behavior introduced on or before the given date.
     */
    public static boolean defaultsVersionAtLeast(PropertySource propertySource, LocalDate version) {
        LocalDate defaultsVersion = getDefaultsVersion(propertySource);
        return defaultsVersion != null && !defaultsVersion.isBefore(version);
    }

    /**
     * Returns the raw string property for the given key, or {@code null} if not found.
     */
    public static String getProperty(String name) {
        return getPropertySource().get(name);
    }

    /**
     * Maps a property value identified by its name to a desired type using the provided mapping function.
     * If the property is not available, the method returns {@code null}.
     */
    public static <T> T mapProperty(String name, Function<String, T> mapper) {
        return Optional.ofNullable(getProperty(name)).map(mapper).orElse(null);
    }

    /**
     * Maps a property value identified by its name to a desired type using the provided mapping function.
     * If the property is not found, the method returns a default value supplied by the given supplier.
     */
    public static <T> T mapProperty(String name, Function<String, T> mapper, Supplier<T> defaultValueSupplier) {
        var stringValue = getProperty(name);
        return stringValue == null ? defaultValueSupplier.get() : mapper.apply(stringValue);
    }

    /**
     * Maps the first configured value from the preferred name and its ordered fallback names.
     * Names are tried across the configured source chain in order; only the selected value is parsed.
     * Empty values count as configured. The default supplier runs only when every name is absent.
     */
    public static <T> T mapProperty(String name, Function<String, T> mapper, Supplier<T> defaultValueSupplier,
                                    String... fallbackNames) {
        String value = getProperty(name, null, fallbackNames);
        return value == null ? defaultValueSupplier.get() : mapper.apply(value);
    }

    /**
     * Returns the first configured value from the preferred name and its ordered fallback names, or the default.
     * This is explicit name fallback, not normalization: each name uses the existing property-source contract.
     * Empty values count as configured; lower-priority names are not read once a value is found.
     */
    public static String getProperty(String name, String defaultValue, String... fallbackNames) {
        PropertySource source = getPropertySource();
        String value = source.get(name);
        if (value != null) {
            return value;
        }
        for (String fallback : fallbackNames) {
            value = source.get(fallback);
            if (value != null) {
                return value;
            }
        }
        return defaultValue;
    }

    /**
     * Resolves the first configured name as a boolean, with the same parser as {@link #getBooleanProperty(String)}.
     * Only absent values fall through to the next name or the default.
     */
    public static boolean getBooleanProperty(String name, boolean defaultValue, String... fallbackNames) {
        return mapProperty(name, "true"::equalsIgnoreCase, () -> defaultValue, fallbackNames);
    }

    /**
     * Resolves the first configured name as an integer, or the default if all names are absent.
     * @throws NumberFormatException if the selected value is not a valid integer
     */
    public static Integer getIntegerProperty(String name, Integer defaultValue, String... fallbackNames) {
        return mapProperty(name, Integer::valueOf, () -> defaultValue, fallbackNames);
    }

    /**
     * Resolves the first configured name as a long, or the default if all names are absent.
     * @throws NumberFormatException if the selected value is not a valid long
     */
    public static Long getLongProperty(String name, Long defaultValue, String... fallbackNames) {
        return mapProperty(name, Long::valueOf, () -> defaultValue, fallbackNames);
    }

    /**
     * Returns an {@link Optional} containing the first non-null property value
     * among the provided property names, if any exist. If no properties are resolved,
     * returns an empty {@link Optional}.
     */
    public static String getFirstAvailableProperty(String... propertyNames) {
        var source = getPropertySource();
        return Arrays.stream(propertyNames)
                .map(source::get).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Returns the configured platform task ID, or {@code null} when the application does not run as a known task.
     */
    public static String getTaskId() {
        return getTaskId(getPropertySource());
    }

    /**
     * Returns the platform task ID from the given property source, or {@code null} when absent or blank.
     */
    public static String getTaskId(PropertySource propertySource) {
        return Arrays.stream(new String[]{"fluxzero.task.id", TASK_ID_PROPERTY, "flux.task.id",
                LEGACY_TASK_ID_PROPERTY})
                .map(propertySource::get).filter(Objects::nonNull).map(String::strip)
                .filter(value -> !value.isEmpty()).findFirst().orElse(null);
    }

    /**
     * Creates a unique ID for a client instance. An explicitly configured {@code FLUXZERO_CLIENT_ID} is used when
     * present. Otherwise, a random UUID is generated and prefixed with {@code FLUXZERO_TASK_ID} when available.
     * Callers should create this ID once and retain it across reconnects.
     */
    public static String createClientId() {
        return createClientId(getPropertySource());
    }

    /**
     * Creates a unique ID for a client instance from the given property source.
     */
    public static String createClientId(PropertySource propertySource) {
        Objects.requireNonNull(propertySource, "propertySource");
        String configuredClientId = Arrays.stream(new String[]{"fluxzero.client.id", CLIENT_ID_PROPERTY,
                "flux.client.id", LEGACY_CLIENT_ID_PROPERTY})
                .map(propertySource::get).filter(Objects::nonNull).map(String::strip)
                .filter(value -> !value.isEmpty()).findFirst().orElse(null);
        if (configuredClientId != null) {
            return configuredClientId;
        }
        String instanceId = UUID.randomUUID().toString();
        String taskId = getTaskId(propertySource);
        return taskId == null ? instanceId : taskId + "_" + instanceId;
    }

    /**
     * Resolves a boolean property by key, returning {@code false} if not present.
     * <p>Accepts case-insensitive "true" as {@code true}, otherwise returns {@code false}.
     */
    public static boolean getBooleanProperty(String name) {
        return getBooleanProperty(name, false);
    }

    /**
     * Resolves a boolean property by key, returning a default if the property is not present.
     */
    public static boolean getBooleanProperty(String name, boolean defaultValue) {
        return Optional.ofNullable(getProperty(name)).map("true"::equalsIgnoreCase).orElse(defaultValue);
    }

    /**
     * Resolves an integer property by key, or {@code null} if not found.
     *
     * @throws NumberFormatException if the property value is not a valid integer
     */
    public static Integer getIntegerProperty(String name) {
        return getIntegerProperty(name, null);
    }

    /**
     * Resolves an integer property by key, or returns the given default value if not found.
     *
     * @throws NumberFormatException if the property value is not a valid integer
     */
    public static Integer getIntegerProperty(String name, Integer defaultValue) {
        return Optional.ofNullable(getProperty(name)).map(Integer::valueOf).orElse(defaultValue);
    }

    /**
     * Resolves a long property by key, or {@code null} if not found.
     *
     * @throws NumberFormatException if the property value is not a valid long
     */
    public static Long getLongProperty(String name) {
        return getLongProperty(name, null);
    }

    /**
     * Resolves a long property by key, or returns the given default value if not found.
     *
     * @throws NumberFormatException if the property value is not a valid long
     */
    public static Long getLongProperty(String name, Long defaultValue) {
        return Optional.ofNullable(getProperty(name)).map(Long::valueOf).orElse(defaultValue);
    }

    /**
     * Returns the string property value for the given key, or the specified default if not found.
     */
    public static String getProperty(String name, String defaultValue) {
        return Optional.ofNullable(getProperty(name)).orElse(defaultValue);
    }

    /**
     * Returns the string property for the given key, throwing an {@link IllegalStateException} if not found.
     */
    public static String requireProperty(String name) {
        return Optional.ofNullable(getProperty(name)).orElseThrow(
                () -> new IllegalStateException(String.format("Property for %s is missing", name)));
    }

    /**
     * Returns {@code true} if a property with the given name exists.
     */
    public static boolean containsProperty(String name) {
        return getProperty(name) != null;
    }

    /**
     * Substitutes placeholders in the given template using current property values.
     * <p>Placeholders use the syntax {@code ${propertyName}}.
     */
    public static String substituteProperties(String template) {
        return getPropertySource().substituteProperties(template);
    }

    /**
     * Substitutes placeholders in the properties using current property values.
     * <p>Placeholders use the syntax {@code ${propertyName}}.
     */
    public static Properties substituteProperties(Properties properties) {
        return getPropertySource().substituteProperties(properties);
    }

    /**
     * Returns the currently active {@link Encryption} instance.
     * <p>By default, wraps the encryption from the current {@link PropertySource}.
     */
    public static Encryption getEncryption() {
        return getPropertySource().getEncryption();
    }

    /**
     * Encrypts the given value using the configured {@link Encryption} strategy.
     * <p>
     * Without an encryption key ({@code ENCRYPTION_KEY}) there is nothing to encrypt with. When
     * {@link #REQUIRE_ENCRYPTION_KEY_PROPERTY} applies, this method then fails. Otherwise it returns
     * {@code encrypted|no-op|<value>}, which holds the given value in readable form, and logs a warning unless the
     * property is explicitly false. A {@code TestFixture} does not require a key.
     *
     * @throws IllegalStateException if an encryption key is required and none is configured
     */
    public static String encryptValue(String value) {
        DecryptingPropertySource source = getPropertySource();
        Encryption encryption = source.getEncryption();
        if (NoOpEncryption.INSTANCE.getAlgorithm().equals(encryption.getAlgorithm())) {
            if (requireEncryptionKey(source)) {
                throw new IllegalStateException(
                        "Cannot encrypt a value: no valid encryption key is configured. Provide the key as "
                        + "ENCRYPTION_KEY; generate one with DefaultEncryption.generateNewEncryptionKey().");
            }
            if (source.get(REQUIRE_ENCRYPTION_KEY_PROPERTY) == null) {
                log.warn("No valid encryption key is configured (ENCRYPTION_KEY): the value returned by "
                         + "encryptValue is marked as encrypted but holds the given value in readable form. "
                         + "Set {}=true to fail instead.", REQUIRE_ENCRYPTION_KEY_PROPERTY);
            }
        }
        return encryption.encrypt(value);
    }

    /** Resolves whether {@link #encryptValue(String)} needs an encryption key, from the given property source. */
    public static boolean requireEncryptionKey(PropertySource source) {
        String configured = source.get(REQUIRE_ENCRYPTION_KEY_PROPERTY);
        return configured == null ? defaultsVersionAtLeast(source, REQUIRE_ENCRYPTION_KEY_DEFAULTS_VERSION)
                : Boolean.parseBoolean(configured.trim());
    }

    /**
     * Decrypts the given encrypted value using the configured {@link Encryption} strategy.
     * <p>Returns the original value if decryption is not applicable.
     */
    public static String decryptValue(String encryptedValue) {
        return getEncryption().decrypt(encryptedValue);
    }

    /** Parent notifications (DIRECTORY, default) or file-only checks (FILE). FLUXZERO_CONFIG_WATCH_MODE. */
    public static final String CONFIG_WATCH_MODE_PROPERTY = "fluxzero.config.watchMode";

    /**
     * ISO-8601 check interval ({@code FLUXZERO_CONFIG_REFRESH_INTERVAL}). In FILE mode and during
     * fallback this sets the single polling interval (default PT10S). With directory notifications
     * it enables an extra periodic check, disabled by default.
     */
    public static final String CONFIG_REFRESH_INTERVAL_PROPERTY = "fluxzero.config.refreshInterval";

    /**
     * Delay before reporting a persistent reload failure. PT10S by default, PT0S for WARN only.
     * Environment variable FLUXZERO_CONFIG_RELOAD_ERROR_AFTER. The last accepted values never expire.
     */
    public static final String CONFIG_RELOAD_ERROR_AFTER_PROPERTY = "fluxzero.config.reloadErrorAfter";

    /**
     * Immediately checks the current application's watched files. Returns true if any change was
     * applied, including removal of an optional layer. Each file is accepted as a unit. A failed
     * consumer validation preserves the last accepted version of that entire file. Separate files
     * and lookups do not form a transaction.
     */
    public static boolean refresh() {
        return watchedProperties().map(WatchedProperties::refresh).orElse(false);
    }

    /**
     * Returns the last content outcome for each watched file in this application, indexed from one
     * in configured order. Fixed entries are skipped. The result is empty without live configuration.
     * Unchanged checks and notification availability do not replace the last content outcome.
     * <p>
     * This local snapshot contains no paths, property values or hashes. Calling it never reads the
     * filesystem, logs or publishes a metric. Here {@code appliedAt} records property activation.
     * Initial files share one activation time after joint validation. Rejection preserves this time.
     * A direct file subscription instead records when its own consumer accepted the delivery.
     *
     * @see #refresh()
     * @see FileWatcher.Update
     */
    public static Map<Integer, FileWatcher.Update> reloadMetrics() {
        return watchedProperties().map(WatchedProperties::metrics).orElseGet(Map::of);
    }

    private static Optional<WatchedProperties> watchedProperties() {
        return Fluxzero.getOptionally().map(Fluxzero::propertySource)
                .filter(WatchedProperties.class::isInstance).map(WatchedProperties.class::cast);
    }

    /**
     * Internal marker shared with the test JAR. Only the initial successful file loads of a
     * {@code TestFixture} use DEBUG. Later changes and failures retain their usual levels.
     */
    public interface FixtureSource extends PropertySource.Decorator {}

    static DecryptingPropertySource liveSource(PropertySource source) {
        var base = source instanceof DecryptingPropertySource dps ? dps : new DecryptingPropertySource(source);
        try {
            var sources = FluxzeroAdditionalPropertiesSource.liveFiles(base);
            return sources == null ? base : new WatchedProperties(sources, base, source instanceof FixtureSource);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid watched configuration. Expected one list of distinct files per instance");
        }
    }

    static FileWatcher.Settings watchSettings(PropertySource source) {
        var limits = source instanceof WatchedProperties watched ? watched.limits()
                : FluxzeroAdditionalPropertiesSource.readLimits(source);
        var defaults = FileWatcher.Settings.DEFAULTS;
        try {
            var mode = source.get(CONFIG_WATCH_MODE_PROPERTY, defaults.mode().name()).trim().toUpperCase(Locale.ROOT);
            String interval = source.get(CONFIG_REFRESH_INTERVAL_PROPERTY);
            String errorAfter = source.get(CONFIG_RELOAD_ERROR_AFTER_PROPERTY, defaults.errorAfter().toString());
            return new FileWatcher.Settings(FileWatcher.Mode.valueOf(mode),
                                            interval == null ? null : Duration.parse(interval.trim()),
                                            Duration.parse(errorAfter.trim()), limits);
        } catch (RuntimeException e) {
            ConfigurationDiagnostics.warn("Invalid file watch settings, using FILE mode every 10 seconds");
            return new FileWatcher.Settings(FileWatcher.Mode.FILE, null, defaults.errorAfter(), limits);
        }
    }

    static DecryptingPropertySource getPropertySource() {
        PropertySource source = Fluxzero.getOptionally().map(Fluxzero::propertySource)
                .orElseGet(DefaultPropertySource::getInstance);
        return switch (source) {
            case WatchedProperties watched -> watched.snapshot();
            case DecryptingPropertySource decrypted -> decrypted;
            default -> new DecryptingPropertySource(source);
        };
    }
}
