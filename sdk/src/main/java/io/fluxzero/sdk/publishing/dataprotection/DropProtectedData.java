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

package io.fluxzero.sdk.publishing.dataprotection;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Indicates that a message handler method or constructor is the final usage point for protected data.
 * <p>
 * When a handler is annotated with {@code @DropProtectedData}, any {@link ProtectData}-annotated fields in the
 * payload are injected for this invocation and deleted from persistence before the handler body runs.
 * The SDK deletes the stored values even when payload validation rejects the command before invocation.
 * On a custom handler calling {@code Fluxzero.assertAndApply(command)}, this annotation consumes the
 * command reference. The resulting event has its own protected references.
 * <p>
 * A passive command handler drops values only when explicitly annotated with {@code @DropProtectedData}.
 * It does not inherit a drop from the command type or its package. An explicit drop also affects other
 * consumers of the same key. Conversely, an active handler can remove the value before the passive
 * handler receives the command, even on its first delivery.
 * <p>
 * This annotation is useful to ensure that sensitive data does not linger longer than needed, satisfying
 * data minimization principles and privacy requirements (e.g. GDPR).
 *
 * <h2>Example</h2>
 * <pre>{@code
 * @HandleEvent
 * @DropProtectedData
 * void handle(RegisterCitizen event) {
 *     // Use sensitive data for validation or audit
 *     audit(event.getSocialSecurityNumber());
 *     // The retained copy was already removed before invocation.
 * }
 * }</pre>
 *
 * @see ProtectData
 */
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
@Retention(RetentionPolicy.RUNTIME)
public @interface DropProtectedData {
}
