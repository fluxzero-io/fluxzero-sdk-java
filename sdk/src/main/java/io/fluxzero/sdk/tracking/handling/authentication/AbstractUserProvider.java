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

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.fluxzero.sdk.configuration.ApplicationProperties.DEFAULTS_VERSION_PROPERTY;

/**
 * Abstract base class for implementing {@link UserProvider}s that resolve user identities via a metadata key.
 * <p>
 * This implementation provides a reusable foundation for extracting, injecting, and managing {@link User} instances
 * within {@link Metadata}, commonly used in message handling scenarios. Most concrete {@code UserProvider}
 * implementations can extend this class to inherit standard behavior for:
 * <ul>
 *   <li>Retrieving a user or resolving a user ID from message metadata via a configured key</li>
 *   <li>Checking whether a user is present in metadata</li>
 *   <li>Inserting or removing user entries in metadata</li>
 * </ul>
 *
 * <h2>Metadata key</h2>
 * The default metadata key is {@link #DEFAULT_USER_KEY}, which resolves to {@code "$user"}. With compatibility
 * defaults, this key stores a serialized user object. With defaults version {@code 2026.08.04} or newer, or when
 * {@link #USE_USER_ID_METADATA_PROPERTY} is enabled, it stores {@link User#id()} for regular users and
 * {@link #SYSTEM_USER_ID} for the system user. Regular IDs resolve through {@link #getUserById(Object)} and the system
 * ID resolves through {@link #getSystemUser()}. With defaults version {@code 2026.12.11} or newer, IDs are only written
 * by a provider that implements {@link ResolvesUsersById}; other providers write the serialized user object again. The
 * property overrides that choice in both directions, and IDs that are already stored stay readable.
 * Custom keys can also be provided via the constructor for flexibility across different application contexts.
 *
 * @see User
 * @see UserProvider
 * @see Metadata
 * @see io.fluxzero.sdk.common.HasMessage
 */
@Slf4j
public abstract class AbstractUserProvider implements UserProvider {

    private static final LocalDate USER_ID_METADATA_DEFAULTS_VERSION = LocalDate.of(2026, 8, 4);
    private static final LocalDate USER_ID_REQUIRES_RESOLVER_DEFAULTS_VERSION = LocalDate.of(2026, 12, 11);

    /**
     * Default key used in {@link Metadata} to store user information.
     */
    public static final String DEFAULT_USER_KEY = "$user";

    /**
     * Property that explicitly selects whether user metadata is written as user IDs instead of serialized user objects
     * (environment: {@code FLUXZERO_AUTH_USE_USER_ID_METADATA}). When absent, the defaults version and
     * {@link ResolvesUsersById} decide. Enabling it also enables reading user IDs below defaults version
     * {@code 2026.08.04}; from that version stored user IDs are always readable.
     */
    public static final String USE_USER_ID_METADATA_PROPERTY = "fluxzero.auth.useUserIdMetadata";

    /**
     * Reserved user ID that resolves to the system user.
     */
    public static final String SYSTEM_USER_ID = "$system";


    private final String metadataKey;
    private final Class<? extends User> userClass;
    private volatile UserMetadataConfiguration userMetadataConfiguration;
    private final AtomicBoolean unresolvedSenderLogged = new AtomicBoolean();

    /**
     * Constructs an {@code AbstractUserProvider} using a custom metadata key.
     *
     * @param metadataKey the key that stores the user or user ID
     * @param userClass   the concrete user class this provider resolves
     */
    public AbstractUserProvider(String metadataKey, Class<? extends User> userClass) {
        this.metadataKey = metadataKey;
        this.userClass = userClass;
    }

    /**
     * Constructs an {@code AbstractUserProvider} using the default metadata key {@link #DEFAULT_USER_KEY}.
     *
     * @param userClass the concrete user class this provider resolves
     */
    public AbstractUserProvider(Class<? extends User> userClass) {
        this(DEFAULT_USER_KEY, userClass);
    }

    /**
     * Extracts a {@link User} from the metadata of a message.
     * <p>
     * Uses the configured {@code metadataKey} to locate the user in the metadata of the given message. Compatibility
     * defaults only accept a serialized user object. New defaults also accept user IDs while continuing to deserialize
     * user objects written before migration. IDs are resolved through {@link #getUserById(Object)}, except for
     * {@link #SYSTEM_USER_ID}, which resolves through {@link #getSystemUser()}.
     *
     * @param message the message containing metadata
     * @return the resolved {@link User}, or {@code null} if not found
     */
    @Override
    public User fromMessage(HasMessage message) {
        Metadata metadata = message.getMetadata();
        if (!userMetadataConfiguration().readUserIds()) {
            return metadata.get(metadataKey, userClass);
        }
        return metadata.get(metadataKey, userClass,
                            userId -> SYSTEM_USER_ID.equals(userId) ? getSystemUser() : resolveSender(userId));
    }

    /**
     * Resolves a stored sender ID and logs the first failed lookup for this provider.
     */
    private User resolveSender(String userId) {
        User user;
        try {
            user = getUserById(userId);
        } catch (RuntimeException | Error e) {
            if (unresolvedSenderLogged.compareAndSet(false, true)) {
                log.warn("{} failed to resolve the sender of a message from user ID `{}`. "
                         + "Further failures of this provider are not logged.",
                         getClass().getName(), userId, e);
            }
            throw e;
        }
        if (user == null && unresolvedSenderLogged.compareAndSet(false, true)) {
            log.warn("{} found no user for the user ID `{}` that a message carries as its sender. "
                     + "getUserById must return the complete user for every stored sender ID. "
                     + "Set {}=false to store complete users instead. Further unresolved senders are not logged.",
                     getClass().getName(), userId, USE_USER_ID_METADATA_PROPERTY);
        }
        return user;
    }

    /**
     * Reads the sender's {@link User#id()} from the metadata without resolving the user by ID. A stored user ID is
     * returned as is, {@link #SYSTEM_USER_ID} yields the ID of {@link #getSystemUser()}, and a serialized user object
     * written with compatibility defaults is deserialized to obtain its ID.
     * <p>
     * Metadata without a user entry is passed to {@link #fromMessage(HasMessage)}, so a subclass that identifies
     * users from another part of the message, such as a web request header, yields the same ID as the user it
     * resolves. A subclass that maps the stored entry itself to another user should override this method as well.
     */
    @Override
    public String getUserId(HasMessage message) {
        Metadata metadata = message.getMetadata();
        if (!metadata.containsKey(metadataKey)) {
            return UserProvider.super.getUserId(message);
        }
        Object value = metadata.<Object>get(metadataKey, userClass, id -> id);
        if (value instanceof User user) {
            return user.id();
        }
        if (SYSTEM_USER_ID.equals(value)) {
            User systemUser = getSystemUser();
            return systemUser == null ? null : systemUser.id();
        }
        return (String) value;
    }

    /**
     * Returns {@code true} if the metadata contains a user entry under the configured key.
     *
     * @param metadata the metadata to inspect
     * @return {@code true} if a user is present, otherwise {@code false}
     */
    @Override
    public boolean containsUser(Metadata metadata) {
        return metadata.containsKey(metadataKey);
    }

    /**
     * Removes the user entry from the metadata.
     *
     * @param metadata the original metadata
     * @return a new {@link Metadata} instance without the user entry
     */
    @Override
    public Metadata removeFromMetadata(Metadata metadata) {
        return metadata.without(metadataKey);
    }

    /**
     * Adds a {@link User} to the metadata using the configured key. Compatibility defaults serialize the complete user;
     * new defaults store {@link User#id()} so the receiving provider can resolve a regular user by ID, or
     * {@link #SYSTEM_USER_ID} when {@link #isSystemUser(User)} identifies the user as the system user.
     *
     * @param metadata the original metadata
     * @param user     the user to add, or {@code null} to mark the message as explicitly anonymous
     * @param ifAbsent whether to only add the user if it is not already present
     * @return updated metadata including the user
     * @throws IllegalArgumentException if a regular user ID is null, {@code "null"} or {@link #SYSTEM_USER_ID}
     */
    @Override
    public Metadata addToMetadata(Metadata metadata, User user, boolean ifAbsent) {
        if (ifAbsent && metadata.containsKey(metadataKey)) {
            return metadata;
        }
        Object metadataUser = user;
        if (user != null && userMetadataConfiguration().writeUserIds()) {
            if (isSystemUser(user)) {
                metadataUser = SYSTEM_USER_ID;
            } else {
                metadataUser = user.id();
                if (metadataUser == null || "null".equals(metadataUser)) {
                    throw new IllegalArgumentException("A user ID cannot be null or the anonymous marker `null`");
                }
                if (SYSTEM_USER_ID.equals(metadataUser)) {
                    throw new IllegalArgumentException("User ID `%s` is reserved for the system user"
                                                               .formatted(SYSTEM_USER_ID));
                }
            }
        }
        return user == null ? metadata.withNull(metadataKey) : metadata.with(metadataKey, metadataUser);
    }

    /**
     * Determines whether a user should be represented by {@link #SYSTEM_USER_ID} in metadata.
     * <p>
     * The default implementation checks whether the supplied user is the same instance as {@link #getSystemUser()}. If
     * the provider returns a new system user on every call, the supplied user must equal it and have the same
     * {@link User#id()} instead. That ID must not belong to a regular user.
     * <p>
     * Override this method if the users do not implement {@link Object#equals(Object)}, or if the system user depends on
     * the context or differs between applications that handle each other's messages: {@link #SYSTEM_USER_ID} resolves to
     * the system user of the application and context in which the message is handled.
     *
     * @param user the non-null user being added to metadata
     * @return {@code true} if the user represents the system identity
     */
    protected boolean isSystemUser(User user) {
        User systemUser = getSystemUser();
        return user == systemUser
               // With a fixed system user only that instance counts, so that a regular user with its ID stays distinct.
               || systemUser != null && user.id() != null && user.id().equals(systemUser.id())
                  && systemUser != getSystemUser() && user.equals(systemUser);
    }

    private UserMetadataConfiguration userMetadataConfiguration() {
        String configured = ApplicationProperties.getProperty(USE_USER_ID_METADATA_PROPERTY);
        String defaultsVersion = ApplicationProperties.getProperty(DEFAULTS_VERSION_PROPERTY);
        UserMetadataConfiguration cached = userMetadataConfiguration;
        if (cached != null && Objects.equals(cached.configured(), configured)
            && Objects.equals(cached.defaultsVersion(), defaultsVersion)) {
            return cached;
        }
        boolean idDefaults = ApplicationProperties.defaultsVersionAtLeast(USER_ID_METADATA_DEFAULTS_VERSION);
        boolean resolverRequired = idDefaults
                                   && ApplicationProperties.defaultsVersionAtLeast(
                                           USER_ID_REQUIRES_RESOLVER_DEFAULTS_VERSION);
        boolean resolver = this instanceof ResolvesUsersById;
        Boolean explicit = configured == null ? null : Boolean.parseBoolean(configured.trim());
        boolean write = explicit != null ? explicit : resolverRequired ? resolver : idDefaults;
        // IDs written under an earlier configuration stay readable after the application stops writing them.
        boolean read = idDefaults || Boolean.TRUE.equals(explicit);
        if (Boolean.TRUE.equals(explicit) && resolverRequired && !resolver) {
            log.warn("{}=true stores the sender of a message as a user ID, but {} does not implement {}. Senders "
                     + "resolve through getUserById; implement the interface once it returns the complete user for "
                     + "every stored ID.", USE_USER_ID_METADATA_PROPERTY, getClass().getName(),
                     ResolvesUsersById.class.getSimpleName());
        }
        return userMetadataConfiguration = new UserMetadataConfiguration(configured, defaultsVersion, write, read);
    }

    private record UserMetadataConfiguration(String configured, String defaultsVersion, boolean writeUserIds,
                                             boolean readUserIds) {
    }
}
