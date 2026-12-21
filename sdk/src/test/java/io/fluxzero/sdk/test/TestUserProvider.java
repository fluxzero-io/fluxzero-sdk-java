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

import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.tracking.handling.authentication.DelegatingUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;

import java.util.function.Supplier;


/**
 * Default {@link UserProvider} used in test fixtures.
 * <p>
 * This provider wraps another {@link UserProvider} (typically the production default), but ensures that a non-null
 * user is always returned. If no active user is available via the delegate, it will return the
 * {@linkplain UserProvider#getSystemUser() system user} instead.
 * <p>
 * This behavior simplifies tests involving user authentication (such as web requests or @TrackSelf handlers),
 * since it removes the need to explicitly provide user context in most scenarios.
 *
 * <p><strong>Usage in Test Fixtures:</strong><br>
 * This provider is active by default in {@link io.fluxzero.sdk.test.TestFixture} instances.
 * If you wish to test behavior with unauthenticated users (e.g., as they would be seen in a real web request),
 * call {@link io.fluxzero.sdk.test.TestFixture#withProductionUserProvider()} to re-enable the production
 * default provider instead.
 *
 * <pre>{@code
 * // Uses TestUserProvider by default:
 * TestFixture fixture = TestFixture.create(MyHandler.class);
 *
 * // Use the actual production default provider instead (e.g., for unauthenticated behavior):
 * fixture = fixture.withDefaultUserProvider();
 * }</pre>
 *
 * @see UserProvider
 * @see io.fluxzero.sdk.test.TestFixture#withProductionUserProvider()
 */
public class TestUserProvider extends DelegatingUserProvider {

    /**
     * Delegate provider, usually the production default.
     * <p>
     * All calls except {@link #getActiveUser()} are forwarded directly to this delegate.
     */
    public TestUserProvider(UserProvider delegate) {
        super(delegate);
    }

    private final ThreadLocal<DeserializingMessage> handledMessage = new ThreadLocal<>();

    /**
     * Runs an action while the fixture selects or invokes a handler for the given message, so that
     * {@link #getActiveUser()} recognizes a message that was sent without a sender even before that message has
     * become the {@linkplain DeserializingMessage#getCurrent() current message}.
     */
    static <T> T whileHandling(UserProvider provider, DeserializingMessage message, Supplier<T> action) {
        if (!(provider instanceof TestUserProvider test)) {
            return action.get();
        }
        var handledMessage = test.handledMessage;
        DeserializingMessage previous = handledMessage.get();
        handledMessage.set(message);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                handledMessage.remove();
            } else {
                handledMessage.set(previous);
            }
        }
    }

    /**
     * Returns the currently active user.
     * <p>
     * If the delegate returns {@code null}, this method returns the {@linkplain #getSystemUser() system user}
     * instead, so an identity is available in test scenarios without providing one.
     *
     * <p>The exception is a message that was explicitly sent without a sender, such as
     * {@code whenCommandByUser(null, command)}: its metadata carries an empty user entry, and while it is being
     * handled this method returns {@code null}, as the production provider would.
     * A message that the handler of such a web request sends is sent without a sender as well, unless the handler
     * gives it one, so its handler sees no user either.
     *
     * @return the active user, the system user if none is active, or {@code null} while handling a message that
     * was sent without a sender
     */
    @Override
    public User getActiveUser() {
        User active = delegate.getActiveUser();
        if (active != null) {
            return active;
        }
        DeserializingMessage current = DeserializingMessage.getCurrent();
        if (current == null) {
            // Some local paths authorize a message before it becomes the current message.
            current = handledMessage.get();
        }
        if (current != null && delegate.containsUser(current.getMetadata())) {
            // The message was explicitly sent without a sender, e.g. whenCommandByUser(null, ...).
            return null;
        }
        return delegate.getSystemUser();
    }
}
