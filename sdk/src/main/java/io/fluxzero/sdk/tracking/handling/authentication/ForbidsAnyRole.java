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

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Indicates that a handler method, class, package, or payload should not be invoked or processed if the current user
 * has any of the specified roles.
 *
 * <h2>Usage</h2>
 * The same policy applies to handler methods, classes, packages, and payloads. With a nonempty role list, an absent user causes
 * {@link UnauthenticatedException}; a user with a forbidden role causes {@link UnauthorizedException}.
 * With {@link #throwIfUnauthorized()} set to {@code false}, the handler or payload is skipped instead.
 * Other eligible handlers can respond, but a denied payload is not passed to any handler.
 * <p>
 * A handler class may declare several methods that match a message equally well and that differ in who may call
 * them: methods of the same class, both public or both not, with the same parameter types and an equal handler
 * annotation, or methods for the same web route. The sender then gets a method that itself declares who may call it and that the sender may call,
 * otherwise a method without such a declaration, whatever their order in the class. A requirement that the methods
 * inherit from their class or package does not tell them apart. A method that matches less well, such as one for a
 * supertype of the payload, never takes over. If the sender may call none of the equally matching methods, the
 * message is refused as usual. If several methods remain for a sender, the first by name handles the message. This
 * does not apply to a stateful handler, a socket endpoint or a class with WebSocket routes: there the order in which
 * the JVM lists the methods decides, as it does between methods that differ in another way, such as a static and an
 * instance method or a local and a tracked method.
 *
 * <p>
 * This is useful in scenarios where certain roles (e.g. admins) should receive different behavior or be excluded from
 * specific processing paths.
 *
 * <h2>Example: Preventing admin users from handling a message</h2>
 * <pre>{@code
 * @ForbidsAnyRole("admin")
 * @HandleCommand
 * void handle(UserRequest request) {
 * }
 * }</pre>
 *
 * <h2>Notes</h2>
 * <ul>
 *   <li>Role checks are performed via the configured {@link io.fluxzero.sdk.tracking.handling.authentication.UserProvider}.</li>
 *   <li>An authenticated user without any forbidden role passes this check; anonymous access is not granted.</li>
 *   <li>This annotation supports usage as a meta-annotation for reusable constraints.</li>
 * </ul>
 *
 * @see RequiresAnyRole
 * @see io.fluxzero.sdk.tracking.handling.authentication.User
 */
@Documented
@Target({ElementType.TYPE, ElementType.CONSTRUCTOR, ElementType.METHOD, ElementType.ANNOTATION_TYPE, ElementType.PACKAGE})
@Retention(RetentionPolicy.RUNTIME)
@Inherited
public @interface ForbidsAnyRole {
    /**
     * One or more roles that should be excluded. If the user has any of these roles, the handler or payload will not be
     * used. An empty list allows every authenticated user and silently skips anonymous users, regardless of
     * {@link #throwIfUnauthorized()}.
     */
    String[] value() default {};

    /**
     * Determines whether an exception should be thrown when the authorization check fails.
     * <p>
     * If {@code true} (the default), an exception will be thrown when the user is unauthorized:
     * <ul>
     *   <li>{@link UnauthenticatedException} – if no authenticated user is present and the role list is nonempty</li>
     *   <li>{@link UnauthorizedException} – if the user is present but has forbidden roles</li>
     * </ul>
     * <p>
     * If {@code false}, the annotated handler or message will be silently skipped instead.
     * This opt-out strategy is useful for conditionally invoked handlers where fallback behavior is preferred.
     * <p>
     * Defaults to {@code true}.
     */
    boolean throwIfUnauthorized() default true;
}
