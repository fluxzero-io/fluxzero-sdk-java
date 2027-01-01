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

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.test.TestFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.DEFAULT_USER_KEY;
import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.SYSTEM_USER_ID;
import static io.fluxzero.sdk.tracking.handling.authentication.AbstractUserProvider.USE_USER_ID_METADATA_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AbstractUserProviderTest {

    private static final String LEGACY_DEFAULTS_VERSION = "2026.08.03";
    private static final String USER_ID_DEFAULTS_VERSION = "2026.08.04";
    private static final String RESOLVER_DEFAULTS_VERSION = "2026.12.11";

    private final MockUser resolvedUser = new MockUser("resolved");
    private final MockUser systemUser = new MockUser("system");
    private final TestUserProvider provider = new TestUserProvider();
    private final ResolvingUserProvider resolvingProvider = new ResolvingUserProvider();

    @Test
    void legacyDefaultsStoreAndDeserializeCompleteUser() {
        withConfiguration(LEGACY_DEFAULTS_VERSION, null, () -> {
            MockUser metadataUser = new MockUser("metadata");
            Metadata metadata = provider.addToMetadata(Metadata.empty(), metadataUser);

            assertEquals(metadataUser, metadata.get(DEFAULT_USER_KEY, MockUser.class));
            assertFalse(Metadata.objectMapper.valueToTree(metadata.get(DEFAULT_USER_KEY, MockUser.class)).has("id"));
            assertEquals(metadataUser, provider.fromMessage(message(metadata)));
            assertNull(provider.requestedUserId);
        });
    }

    @Test
    void defaultPrincipalNameUsesExplicitIdentity() {
        User user = new User() {
            public String id() { return "stable-id"; }
            public boolean hasRole(String role) { return false; }
        };
        assertEquals("stable-id", user.getName());
    }

    @Test
    void missingDefaultsVersionUsesCompatibilityBehavior() {
        withConfiguration(null, null, () -> {
            MockUser metadataUser = new MockUser("metadata");
            Metadata metadata = provider.addToMetadata(Metadata.empty(), metadataUser);

            assertEquals(metadataUser, metadata.get(DEFAULT_USER_KEY, MockUser.class));
            assertEquals(metadataUser, provider.fromMessage(message(metadata)));
        });
    }

    @Test
    void legacyDefaultsRejectUserIdMetadata() {
        withConfiguration(LEGACY_DEFAULTS_VERSION, null, () -> {
            assertThrows(IllegalStateException.class,
                         () -> provider.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "user-123"))));
            assertNull(provider.requestedUserId);
        });
    }

    @Test
    void newDefaultsStoreUserIdAndResolveItById() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            MockUser metadataUser = new MockUser("metadata");
            Metadata metadata = provider.addToMetadata(Metadata.empty(), metadataUser);

            assertEquals(metadataUser.id(), metadata.get(DEFAULT_USER_KEY));
            assertSame(resolvedUser, provider.fromMessage(message(metadata)));
            assertEquals(metadataUser.id(), provider.requestedUserId);
        });
    }

    @Test
    void newDefaultsStoreExplicitUserIdInsteadOfPrincipalName() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            User metadataUser = new User() {
                @Override
                public String id() {
                    return "user-123";
                }

                @Override
                public String getName() {
                    return "Display name";
                }

                @Override
                public boolean hasRole(String role) {
                    return false;
                }
            };

            Metadata metadata = provider.addToMetadata(Metadata.empty(), metadataUser);

            assertEquals("user-123", metadata.get(DEFAULT_USER_KEY));
            assertSame(resolvedUser, provider.fromMessage(message(metadata)));
            assertEquals("user-123", provider.requestedUserId);
        });
    }

    @Test
    void newDefaultsResolveSystemUserWithoutRegularLookup() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            Metadata metadata = provider.addToMetadata(Metadata.empty(), systemUser);

            assertEquals(SYSTEM_USER_ID, metadata.get(DEFAULT_USER_KEY));
            assertSame(systemUser, provider.fromMessage(message(metadata)));
            assertNull(provider.requestedUserId);
        });
    }

    @Test
    void idMetadataDoesNotConsultPrincipalName() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            User identity = new User() {
                public String id() { return "stable-123"; }
                public String getName() { throw new AssertionError("No name lookup for identity"); }
                public boolean hasRole(String role) { return false; }
            };
            assertEquals("stable-123", provider.addToMetadata(Metadata.empty(), identity).get(DEFAULT_USER_KEY));
        });
    }

    @Test
    void newDefaultsReadUnchangedLegacyJsonWithoutAnIdProperty() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            String legacy = """
                    {"@class":"io.fluxzero.sdk.tracking.handling.authentication.MockUser",
                     "roles":["legacy"],"name":"mockUser"}
                    """;
            User restored = provider.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, legacy)));
            assertEquals("mockUser", restored.id());
            assertEquals(new MockUser("legacy"), restored);
            assertNull(provider.requestedUserId);
        });
    }

    @Test
    void mixedVersionIdMetadataIsResolvedByExplicitProviderAliases() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            AbstractUserProvider aliases = new AbstractUserProvider(MockUser.class) {
                @Override
                public User getUserById(Object id) {
                    return java.util.Map.of("old-principal", resolvedUser, "stable-123", resolvedUser).get(id);
                }

                @Override
                public User getSystemUser() { return systemUser; }
            };
            assertSame(resolvedUser, aliases.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "old-principal"))));
            assertSame(resolvedUser, aliases.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "stable-123"))));
            assertNull(aliases.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "new-display-name"))));
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {SYSTEM_USER_ID, "null"})
    void regularUserIdsCannotImpersonateSystemOrAnonymousUsers(String id) {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            User regularUser = new User() {
                @Override
                public String id() {
                    return id;
                }

                @Override
                public String getName() {
                    return "Not the system user";
                }

                @Override
                public boolean hasRole(String role) {
                    return false;
                }
            };

            assertThrows(IllegalArgumentException.class,
                         () -> provider.addToMetadata(Metadata.empty(), regularUser));
        });
    }

    @Test
    void aSystemUserThatIsCreatedAgainIsRecognized() {
        TestUserProvider recreating = new TestUserProvider() {
            @Override
            public User getSystemUser() {
                return new MockUser("system");
            }
        };
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            Metadata metadata = recreating.addToMetadata(Metadata.empty(), recreating.getSystemUser());
            assertEquals(SYSTEM_USER_ID, metadata.get(DEFAULT_USER_KEY));
            assertEquals(systemUser, recreating.fromMessage(message(metadata)));

            // Lombok and Kotlin can generate an equals method that leaves out an inherited ID.
            assertEquals("alice", recreating.addToMetadata(Metadata.empty(), new EqualToSystemUser("alice"))
                    .get(DEFAULT_USER_KEY));
            // A provider with a fixed system user keeps telling a regular user with the same ID apart.
            assertEquals("mockUser", provider.addToMetadata(Metadata.empty(), new EqualToSystemUser("mockUser"))
                    .get(DEFAULT_USER_KEY));
        });
    }

    private record EqualToSystemUser(String id) implements User {
        @Override
        public String getName() {
            return id;
        }

        @Override
        public boolean hasRole(String role) {
            return false;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof MockUser;
        }

        @Override
        public int hashCode() {
            return 0;
        }
    }

    @Test
    void newDefaultsRemainCompatibleWithSerializedUsersAndObjectShapedIds() {
        withConfiguration(USER_ID_DEFAULTS_VERSION, null, () -> {
            MockUser metadataUser = new MockUser("metadata");
            Metadata metadata = Metadata.of(DEFAULT_USER_KEY, metadataUser);

            assertEquals(metadataUser, provider.fromMessage(message(metadata)));
            assertNull(provider.requestedUserId);

            assertSame(resolvedUser, provider.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "{invalid"))));
            assertEquals("{invalid", provider.requestedUserId);
            assertSame(resolvedUser, provider.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, "{invalid}"))));
            assertEquals("{invalid}", provider.requestedUserId);
        });
    }

    @Test
    void explicitPropertyOverridesDefaultsVersion() {
        withConfiguration(LEGACY_DEFAULTS_VERSION, true, () -> {
            Metadata metadata = provider.addToMetadata(Metadata.empty(), new MockUser("metadata"));
            assertEquals("mockUser", metadata.get(DEFAULT_USER_KEY));
        });
        withConfiguration(USER_ID_DEFAULTS_VERSION, false, () -> {
            MockUser metadataUser = new MockUser("metadata");
            Metadata metadata = provider.addToMetadata(Metadata.empty(), metadataUser);
            assertEquals(metadataUser, metadata.get(DEFAULT_USER_KEY, MockUser.class));
        });
    }

    @Test
    void beforeTheResolverThresholdTheInterfaceMakesNoDifference() {
        for (String defaultsVersion : new String[]{null, LEGACY_DEFAULTS_VERSION}) {
            withConfiguration(defaultsVersion, null, () -> {
                MockUser user = new MockUser("metadata");
                assertEquals(user, resolvingProvider.addToMetadata(Metadata.empty(), user)
                        .get(DEFAULT_USER_KEY, MockUser.class));
            });
        }
        for (String defaultsVersion : new String[]{USER_ID_DEFAULTS_VERSION, "2026.12.10"}) {
            withConfiguration(defaultsVersion, null, () -> {
                assertEquals("mockUser", provider.addToMetadata(Metadata.empty(), new MockUser("metadata"))
                        .get(DEFAULT_USER_KEY));
                assertEquals("mockUser", resolvingProvider.addToMetadata(Metadata.empty(), new MockUser("metadata"))
                        .get(DEFAULT_USER_KEY));
            });
        }
    }

    @Test
    void fromTheResolverThresholdOnlyAResolvingProviderStoresTheUserId() {
        for (String defaultsVersion : new String[]{RESOLVER_DEFAULTS_VERSION, "2027.01.01"}) {
            withConfiguration(defaultsVersion, null, () -> {
                MockUser user = new MockUser("metadata");
                Metadata complete = provider.addToMetadata(Metadata.empty(), user);
                assertEquals(user, complete.get(DEFAULT_USER_KEY, MockUser.class));
                assertEquals(user, provider.fromMessage(message(complete)));
                assertNull(provider.requestedUserId);

                Metadata id = resolvingProvider.addToMetadata(Metadata.empty(), user);
                assertEquals("mockUser", id.get(DEFAULT_USER_KEY));
                assertSame(resolvedUser, resolvingProvider.fromMessage(message(id)));
                assertEquals(SYSTEM_USER_ID, resolvingProvider.addToMetadata(Metadata.empty(), systemUser)
                        .get(DEFAULT_USER_KEY));
            });
        }
    }

    @Test
    void explicitPropertyOverridesTheInterfaceInBothDirections() {
        withConfiguration(RESOLVER_DEFAULTS_VERSION, true, () -> assertEquals(
                "mockUser", provider.addToMetadata(Metadata.empty(), new MockUser("metadata")).get(DEFAULT_USER_KEY)));
        withConfiguration(RESOLVER_DEFAULTS_VERSION, false, () -> {
            MockUser user = new MockUser("metadata");
            assertEquals(user, resolvingProvider.addToMetadata(Metadata.empty(), user)
                    .get(DEFAULT_USER_KEY, MockUser.class));
        });
    }

    @Test
    void userIdsWrittenEarlierStayReadableAfterTheProviderStopsWritingThem() {
        Metadata stored = Metadata.of(DEFAULT_USER_KEY, "user-123");
        withConfiguration(RESOLVER_DEFAULTS_VERSION, null, () -> {
            assertSame(resolvedUser, provider.fromMessage(message(stored)));
            assertEquals("user-123", provider.requestedUserId);
            assertSame(systemUser, provider.fromMessage(message(Metadata.of(DEFAULT_USER_KEY, SYSTEM_USER_ID))));
        });
        for (String defaultsVersion : new String[]{USER_ID_DEFAULTS_VERSION, RESOLVER_DEFAULTS_VERSION}) {
            withConfiguration(defaultsVersion, false,
                              () -> assertSame(resolvedUser, provider.fromMessage(message(stored))));
        }
        withConfiguration(LEGACY_DEFAULTS_VERSION, false, () -> assertThrows(
                IllegalStateException.class, () -> provider.fromMessage(message(stored))));
    }

    @Test
    void aSenderThatCannotBeResolvedIsReportedAsAbsentOrFailing() {
        Metadata stored = Metadata.of(DEFAULT_USER_KEY, "user-123");
        withConfiguration(RESOLVER_DEFAULTS_VERSION, null, () -> {
            assertNull(new ResolvingUserProvider() {
                @Override
                public User getUserById(Object userId) {
                    return null;
                }
            }.fromMessage(message(stored)));
            var failure = assertThrows(IllegalStateException.class, () -> new ResolvingUserProvider() {
                @Override
                public User getUserById(Object userId) {
                    throw new IllegalStateException("user store unavailable");
                }
            }.fromMessage(message(stored)));
            assertEquals("user store unavailable", failure.getMessage());
        });
    }

    private static Message message(Metadata metadata) {
        return Message.asMessage("payload").withMetadata(metadata);
    }

    private static void withConfiguration(String defaultsVersion, Boolean useUserIdMetadata, Runnable test) {
        TestFixture fixture = TestFixture.create();
        if (defaultsVersion != null) {
            fixture.withProperty(ApplicationProperties.DEFAULTS_VERSION_PROPERTY, defaultsVersion);
        }
        if (useUserIdMetadata != null) {
            fixture.withProperty(USE_USER_ID_METADATA_PROPERTY, useUserIdMetadata);
        }
        fixture.whenApplying(fc -> {
            test.run();
            return null;
        }).expectNoResult();
    }

    private class TestUserProvider extends AbstractUserProvider {
        private Object requestedUserId;

        private TestUserProvider() {
            super(MockUser.class);
        }

        @Override
        public User getUserById(Object userId) {
            requestedUserId = userId;
            return resolvedUser;
        }

        @Override
        public User getSystemUser() {
            return systemUser;
        }
    }

    private class ResolvingUserProvider extends TestUserProvider implements ResolvesUsersById {
    }
}
