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
 * Marks the last use of a message's {@link ProtectData protected values}.
 * <p>
 * An explicit handler keeps the values through validation and invocation, including completion of a returned
 * {@link java.util.concurrent.CompletionStage}. Cleanup also runs on failure or cancellation, including validation
 * that rejects a restored message before the method runs. A retry or another consumer may then receive null.
 * A custom handler calling {@code Fluxzero.assertAndApply(command)} consumes the command references only.
 * The resulting event has separate references. A deletion failure is logged and leaves the handler outcome
 * unchanged so that cleanup alone cannot cause a retry of the business action.
 * <p>
 * For commands the first applicable declaration wins: handler method or constructor, command type, then the
 * command's package and its ancestors, nearest first. Declarations may be composed on other annotations.
 * A composed annotation can expose its own boolean {@code disabled} attribute to override the underlying value.
 * Use {@code @DropProtectedData(disabled = true)} to retain values and a closer {@code @DropProtectedData}
 * to opt back in. Other message types use only the method or constructor declaration.
 * <p>
 * Passive handlers and passive consumers ignore command and package settings. They can still drop values
 * explicitly on the handler. An active handler can remove values before a passive handler's first delivery.
 * <p>
 * Custom handlers retain values by default. With {@code fluxzero.protectedData.manageLifecycle} enabled,
 * automatic Model handling releases unused managed command values by default after definitive processing.
 * Disabling command cleanup does not affect Model links or erasure on permanent Model deletion.
 *
 * <h2>Example</h2>
 * <pre>{@code
 * @HandleEvent
 * @DropProtectedData
 * void handle(RegisterCitizen event) {
 *     audit(event.getSocialSecurityNumber());
 * }
 * }</pre>
 *
 * @see ProtectData
 */
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.TYPE, ElementType.PACKAGE, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface DropProtectedData {
    /** Retain the protected values even if a broader declaration or automatic handling would drop them. */
    boolean disabled() default false;
}
