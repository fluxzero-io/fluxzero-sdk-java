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
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a field or type within a message payload as containing sensitive information that should be protected.
 * <p>
 * When a field is annotated with {@code @ProtectData}, Fluxzero does <strong>not</strong> always protect the entire
 * object graph rooted at that field. Instead, it applies the following rules:
 * <p>
 * 1) The field value is protected as a whole if the value is a leaf value as determined by
 * {@link io.fluxzero.common.reflection.ReflectionUtils#isLeafValue(Object)}, a
 * {@link com.fasterxml.jackson.databind.JsonNode}, a {@link io.fluxzero.common.api.Data}, an {@link Iterable}, a
 * {@link java.util.Map}, or a type annotated with {@code @ProtectData}.
 * <p>
 * 2) Otherwise, Fluxzero only traverses into nested properties that are themselves explicitly annotated with
 * {@code @ProtectData}.
 * <p>
 * 3) For nested paths, every property in the path must therefore be explicitly annotated with {@code @ProtectData}.
 * If any intermediate property is not annotated, traversal stops at that point and nested values below it are not
 * protected.
 * <p>
 * This makes the behavior explicit and opt-in: sensitive nested values are only protected when each step in the path
 * is marked for protection, while scalar or container-like values are offloaded as a single protected value.
 * <p>
 * When a message is later deserialized and passed to a handler, Fluxzero will automatically reinject the protected
 * information into the payload prior to invoking the handler method.
 * <p>
 * To permanently remove protected data after it is no longer needed, consider using the {@link DropProtectedData}
 * annotation on a handler method.
 *
 * <p>Updates committed through {@link io.fluxzero.sdk.modeling.Model} also retain only redacted event payloads.
 * Reconstruction restores values that are still available; erased values remain absent and vault read failures
 * fail reconstruction. This does not redact values copied into Model state, documents or snapshots. Durable Model
 * updates require vault storage even when their commands are handled locally.</p>
 *
 * <p>Opt into {@code fluxzero.protectedData.manageLifecycle=true} ({@code FLUXZERO_PROTECTED_DATA_MANAGE_LIFECYCLE})
 * on producers and Model applications with a supporting Runtime. The independent deletion setting
 * {@code fluxzero.protectedData.dropOnModelDeletion} controls removal at the last Model reference.
 * Both default to true from defaults version 2026.12.20 and false earlier or without a version.
 * Older peers retain ordinary storage and version-derived deletions keep the values. An explicit
 * deletion setting of true requires support. Upgrade all writing SDKs and Runtime nodes before enabling
 * producers. The SDK reports same-namespace keys explicitly, including already managed keys on replay.
 * Automatic Model commands release unused inputs after final handling, including handled technical errors.
 * Tracked commands wait for position acknowledgement. An unresolved Model submission prevents release.
 * Other command consumers may then receive null. Explicit handlers control their own last use with
 * {@link DropProtectedData}. Existing unmarked values are unaffected.</p>
 *
 * <p>Safe record editing and Model-event redaction require a supported
 * {@link io.fluxzero.sdk.common.serialization.Serializer#serializedPropertyPaths(Object, String) serialized property
 * mapping}. Custom wire shapes must supply this capability explicitly; unsupported mappings prevent publication.</p>
 *
 * <h2>Example</h2>
 * <pre>{@code
 * public record RegisterCitizen(
 *     String name,
 *     @ProtectData String socialSecurityNumber
 * ) {
 * }
 * }</pre>
 *
 * <h2>Nested Example</h2>
 * <pre>{@code
 * public record RegisterCitizen(
 *     @ProtectData SensitiveDetails details
 * ) {
 * }
 *
 * public record SensitiveDetails(
 *     @ProtectData String socialSecurityNumber,
 *     String displayName
 * ) {
 * }
 * }</pre>
 *
 * In this example, {@code details/socialSecurityNumber} is protected, while {@code details/displayName} remains part
 * of the regular payload because it is not annotated.
 *
 * @see DropProtectedData
 */
@Target({ElementType.FIELD, ElementType.TYPE})
@Inherited
@Retention(RetentionPolicy.RUNTIME)
public @interface ProtectData {
}
