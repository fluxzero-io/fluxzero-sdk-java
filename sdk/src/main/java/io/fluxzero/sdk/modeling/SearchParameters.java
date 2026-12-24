/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.configuration.Substitutable;
import io.fluxzero.sdk.persisting.search.Searchable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;
import lombok.With;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * Represents configuration options extracted from the
 * {@link io.fluxzero.sdk.persisting.search.Searchable @Searchable} annotation on a domain type. These
 * parameters determine how the entity should be indexed and queried within the {@code DocumentStore} and related search
 * infrastructure.
 *
 * <p>Instances of this class are typically created during reflective analysis of annotated classes and cached
 * for repeated lookups. They encapsulate metadata relevant to how documents are indexed, timestamped, and grouped
 * within collections.
 *
 * <h2>Fields:</h2>
 * <ul>
 *   <li>{@code searchable} – whether the type's ordinary search representation is enabled. For Models this controls
 *       exposure through unrestricted typed search.</li>
 *   <li>{@code collection} – name of the logical collection under which documents are grouped; if not specified,
 *       ordinary documents use the simple class name and Models use their resolved logical name.</li>
 *   <li>{@code timestampPath} – expression to extract the primary timestamp (start time) from the object.</li>
 *   <li>{@code endPath} – expression to extract the end timestamp (for ranged entities) from the object.</li>
 * </ul>
 *
 * @see io.fluxzero.sdk.persisting.search.Searchable
 * @see io.fluxzero.sdk.persisting.search.DocumentStore
 */
@Value
@AllArgsConstructor
@Builder(toBuilder = true)
public class SearchParameters implements Substitutable<SearchParameters> {
    /**
     * Default instance with {@code searchable=true}, and no collection/timestamp configuration.
     */
    public static final SearchParameters defaultSearchParameters = SearchParameters.builder().build();

    /**
     * Whether the type's ordinary search representation is enabled. Defaults to {@code true}. For Models this controls
     * exposure through unrestricted typed search; a non-searchable Model that participates in Graph composition may
     * still maintain the internal indexes required by explicitly bounded Graph and relationship queries.
     */
    @Builder.Default
    boolean searchable = true;

    /**
     * Optional name of the document collection to use. If not specified, ordinary documents use the simple class name
     * and Models use their resolved logical name.
     */
    @With
    String collection;

    /**
     * Optional property path expression that points to the document's start timestamp (e.g. {@code "createdAt"}). Used
     * to associate temporal metadata with the document.
     */
    String timestampPath;

    /**
     * Optional property path expression that points to the document's end timestamp (e.g. {@code "expiresAt"}). If
     * unspecified, the {@code timestampPath} is used as both start and end.
     */
    String endPath;

    /**
     * Resolves the effective search configuration for a model or searchable document type.
     *
     * <p>Models own their direct-document projection through {@link Model#searchSettings()}; other document types continue
     * to use {@link Searchable}. An unspecified collection resolves to the simple name for an ordinary document and
     * the resolved logical name for a Model.</p>
     */
    public static SearchParameters forType(Class<?> type) {
        EntityMetadata.RootConfiguration model = EntityMetadata.rootConfiguration(type)
                .filter(configuration -> configuration.kind() == EntityMetadata.RootKind.MODEL)
                .orElse(null);
        if (model != null) {
            String prefix = ApplicationProperties.getProperty(ApplicationProperties.MODEL_NAME_PREFIX_PROPERTY, "");
            boolean hasIdentity = !io.fluxzero.common.reflection.ReflectionUtils.getTypeMetadata(type)
                    .annotatedProperties(EntityId.class).isEmpty();
            return new SearchParameters(
                    model.publicDocument() || hasIdentity && EntityMetadata.of(type).isSearchable(),
                    model.collection().isEmpty()
                            ? io.fluxzero.common.api.modeling.ModelDocumentMutation.privateModelDocumentCollection(
                                    ModelNames.name(type, prefix))
                            : model.resolvedCollection(type, prefix),
                    model.timestampPath(), model.endPath());
        }
        return io.fluxzero.common.reflection.ReflectionUtils
                .getAnnotationAs(type, Searchable.class, SearchParameters.class)
                .map(SearchParameters::substituteProperties)
                .map(parameters -> parameters.getCollection() == null
                        ? parameters.withCollection(type.getSimpleName()) : parameters)
                .orElseGet(() -> new SearchParameters(true, type.getSimpleName(), null, null));
    }

    /**
     * Returns the retention time declared by a type without resolving its properties, or an empty string if there is
     * none. For internal use.
     */
    public static String declaredRetention(Class<?> type) {
        return EntityMetadata.rootConfiguration(type)
                .filter(configuration -> configuration.kind() == EntityMetadata.RootKind.MODEL)
                .map(EntityMetadata.RootConfiguration::retention)
                .or(() -> io.fluxzero.common.reflection.ReflectionUtils
                        .getAnnotationAs(type, Searchable.class, Map.class)
                        .map(attributes -> (String) attributes.get("retention"))).orElse("");
    }

    /**
     * Parses a declared retention time, returning {@code null} if it disables retention. For internal use.
     */
    public static Duration parseRetention(@NonNull String value) {
        if (value.equals("-")) {
            return null;
        }
        try {
            Duration result = Duration.parse(value);
            if (result.getSeconds() >= 1) {
                return result;
            }
        } catch (DateTimeParseException ignored) {
            // reported below
        }
        throw new IllegalArgumentException(
                "Search retention should be an ISO-8601 duration of at least one second, or \"-\": " + value);
    }

    @Override
    public SearchParameters substituteProperties() {
        return toBuilder()
                .collection(ApplicationProperties.substituteProperties(collection))
                .build();
    }
}
