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

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.IllegalCommandException;
import io.fluxzero.sdk.tracking.handling.NotFoundException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Customer-facing errors for SDK-provided Model checks. */
public final class ModelErrors {
    private ModelErrors() {}

    /** Existing Entity creation rejection, retained as the same instance. */
    public static final IllegalCommandException ALREADY_EXISTS_EXCEPTION = Entity.ALREADY_EXISTS_EXCEPTION;
    /** Existing Entity lookup rejection, retained as the same instance. */
    public static final IllegalCommandException NOT_FOUND_EXCEPTION = Entity.NOT_FOUND_EXCEPTION;
    private static final NotFoundException TYPED_NOT_FOUND_EXCEPTION =
            new NotFoundException(Entity.NOT_FOUND_EXCEPTION.getMessage());

    /**
     * The rejection for a Model or entity that does not exist: a shared {@link NotFoundException} when
     * {@link ApplicationProperties#NOT_FOUND_EXCEPTION_PROPERTY} is enabled for the active application, otherwise
     * {@link #NOT_FOUND_EXCEPTION}. Both are {@link IllegalCommandException}s with the same message.
     */
    public static IllegalCommandException notFound() {
        return ApplicationProperties.notFoundException() ? TYPED_NOT_FOUND_EXCEPTION : NOT_FOUND_EXCEPTION;
    }

    /** The same rejection with an application-configured message. */
    static IllegalCommandException notFound(String message) {
        return ApplicationProperties.notFoundException()
                ? new NotFoundException(message) : new IllegalCommandException(message);
    }

    /** Required reference is absent. */
    public static IllegalCommandException parentRequired(Class<?> parentType) {
        String name = label(parentType);
        return new IllegalCommandException(name == null ? "A related item is required."
                : article(name) + " " + name + " is required.");
    }

    /** Required referenced parent does not exist in the final mutation state. */
    public static IllegalCommandException parentNotFound(Class<?> parentType) {
        String name = label(parentType);
        return new IllegalCommandException(name == null ? "The related item does not exist."
                : "The " + name + " does not exist.");
    }

    /** Mutation would grow a child scope beyond its capacity. */
    public static IllegalCommandException maxChildrenExceeded(Class<?> parentType, Class<?> childType) {
        String parent = label(parentType), child = label(childType);
        return new IllegalCommandException(parent == null || child == null
                ? "The maximum number of related items has been reached."
                : "Cannot add another " + child + " to this " + parent + ".");
    }

    /** A deletion-protected child survives parent deletion. */
    public static IllegalCommandException parentDeletionBlocked(Class<?> parentType, Class<?> childType) {
        String parent = label(parentType), child = label(childType);
        return new IllegalCommandException(parent == null || child == null
                ? "This item cannot be deleted while dependent items exist."
                : "Cannot delete this " + parent + " while a dependent " + child + " exists.");
    }

    /** A Model would be written under a blank ID. Stored data with blank references remains readable. */
    public static ValidationException blankId() {
        return new ValidationException("Id value should not be blank", Set.of());
    }

    /**
     * A request addresses a required Model but carries no ID for it.
     *
     * @param modelType the Model type the request has to identify
     */
    public static ValidationException missingId(Class<?> modelType) {
        String name = label(modelType);
        return new ValidationException(
                name == null ? "An ID is required." : "The ID of the %s is required.".formatted(name), Set.of());
    }

    /**
     * A mutation targets an ID under which a Model of another type is already stored. IDs are shared by all Model
     * types of an application unless an {@link Id} prefix separates them.
     *
     * @param modelId    the ID as stored, including any prefix
     * @param storedName the stored Model's logical name or class, or {@code null} when it is unknown
     */
    public static IllegalCommandException idUsedByOtherModel(String modelId, String storedName) {
        String name = label(storedName);
        return new IllegalCommandException(name == null ? "ID '%s' is already in use.".formatted(modelId)
                : "ID '%s' is already used by %s %s.".formatted(modelId, article(name).toLowerCase(Locale.ROOT), name));
    }

    /**
     * A mutation gives a Model an {@link Alias} that already identifies another Model.
     *
     * @param alias      the alias as stored
     * @param storedName the other Model's logical name or class, or {@code null} when it is unknown
     */
    public static IllegalCommandException aliasUsedByOtherModel(String alias, String storedName) {
        String name = label(storedName);
        return new IllegalCommandException(name == null ? "'%s' is already in use.".formatted(alias)
                : "'%s' is already used by %s %s.".formatted(alias, article(name).toLowerCase(Locale.ROOT), name));
    }

    /** A mutation would make a Model its own parent, directly or through its other parents. */
    public static IllegalCommandException ownAncestor(Class<?> modelType) {
        String name = label(modelType);
        return new IllegalCommandException(name == null ? "An item cannot be placed below itself."
                : article(name) + " " + name + " cannot be placed below itself.");
    }

    private static String label(Class<?> type) {
        return type == null ? null : label(type.getSimpleName());
    }

    private static String label(String simpleName) {
        if (simpleName == null || simpleName.isBlank()) { return null; }
        return Arrays.stream(simpleName.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"))
                .map(word -> word.length() > 1 && word.equals(word.toUpperCase(Locale.ROOT))
                        ? word : word.toLowerCase(Locale.ROOT))
                .collect(Collectors.joining(" "));
    }

    private static String article(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("user") || lower.startsWith("uni") || lower.startsWith("euro")) { return "A"; }
        return "aeiou".indexOf(lower.charAt(0)) >= 0 ? "An" : "A";
    }
}
