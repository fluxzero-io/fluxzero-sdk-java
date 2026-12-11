/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking.handling.authentication;

/**
 * Marks a {@link UserProvider} that can rebuild every user it has written to message metadata from that user's ID.
 * <p>
 * With defaults version {@code 2026.12.11} or newer, an {@link AbstractUserProvider} stores only {@link User#id()} as
 * the sender of a message when it implements this interface, and the complete user otherwise. A sender stored as an ID
 * is resolved through {@link #getUserById(Object)} whenever the message is handled, including later replays and
 * messages handled by another application that shares the provider. Implement this interface only when
 * {@code getUserById} returns the complete user, with the roles that authorization needs, for every ID the application
 * writes. A provider whose {@code getUserById} is a stub or a test aid must not implement it.
 * <p>
 * {@link AbstractUserProvider#USE_USER_ID_METADATA_PROPERTY} overrides this selection in both directions.
 *
 * @see AbstractUserProvider
 */
public interface ResolvesUsersById extends UserProvider {

    /**
     * Returns the complete user for an ID that this provider wrote as the sender of a message, or {@code null} when
     * that user no longer exists.
     */
    @Override
    User getUserById(Object userId);
}
