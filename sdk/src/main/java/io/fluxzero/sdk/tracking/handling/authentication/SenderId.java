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
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Injects the stable identifier of the user that sent the handled or applied message, without resolving the complete
 * {@link User}.
 * <p>
 * The value is the sender's {@link User#id()} as obtained by {@link UserProvider#getUserId}. A {@code String}
 * parameter receives it unchanged; any other parameter type, such as an application's typed
 * {@link io.fluxzero.sdk.modeling.Id}, is converted from that string.
 * <pre>{@code
 * @Apply
 * Project apply(@SenderId String ownerId) { ... }
 * }</pre>
 * <p>
 * The annotation may also be placed on the application's ID class to declare that this type identifies senders.
 * Parameters of that type are then injected without a parameter annotation, in handlers as well as in
 * {@code @Apply}, {@code @AssertLegal} and {@code @InterceptApply} methods:
 * <pre>{@code
 * @SenderId
 * public class UserId extends Id<UserProfile> { ... }
 *
 * @Apply
 * Project apply(UserId senderId) { ... }
 * }</pre>
 * Declare the tag on the ID class itself or on an interface it implements; it is not inherited from a superclass.
 * A parameter of a tagged type keeps its own meaning in three cases: when another annotation on it, such as a web
 * path or query parameter, selects its value; when the handled payload is itself such an ID; and when it is the first
 * parameter of a handler that is not declared by the payload, where it remains the payload parameter. Annotate the
 * parameter with {@code @SenderId} to receive the sender ID there too.
 * <p>
 * A message without a sender yields {@code null}, so declare the parameter nullable where that can occur. While a
 * stored event is replayed, the value comes from that event only: the user ID in its metadata, or the ID of the
 * complete user stored by compatibility defaults. This holds for Models and legacy aggregates alike; the replay
 * fallback to the active user that can be configured for {@link User} parameters never applies to the sender ID.
 * Because no user is looked up, replay does not depend on the user still being resolvable.
 * Message handlers are not replays, whatever {@code @HandleMessage} annotation they carry: there a message without a
 * sender yields the ID of the active user.
 *
 * @see SenderIdParameterResolver
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.TYPE})
public @interface SenderId {
}
