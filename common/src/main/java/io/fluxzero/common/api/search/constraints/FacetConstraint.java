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

package io.fluxzero.common.api.search.constraints;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fluxzero.common.api.HasId;
import io.fluxzero.common.api.search.Constraint;
import io.fluxzero.common.api.search.FacetEntry;
import io.fluxzero.common.api.search.NoOpConstraint;
import io.fluxzero.common.api.search.SearchQuery;
import io.fluxzero.common.search.Document;
import lombok.EqualsAndHashCode;
import lombok.NonNull;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.fluxzero.common.SearchUtils.normalizePath;
import static java.util.stream.Collectors.toList;

/**
 * A constraint that matches documents containing a specific {@link FacetEntry}.
 * <p>
 * Facets are indexed fields marked using {@code @Facet} annotations. Using this constraint allows for efficient lookups
 * because the facet matching is typically executed directly by the backing search store. This can make it significantly
 * faster than using a general {@link MatchConstraint} for the same purpose.
 *
 * <p>
 * Example usage to match a single facet:
 * <pre>{@code
 * Constraint facetMatch = FacetConstraint.matchFacet("country", "Netherlands");
 * }</pre>
 *
 * @see Constraint
 * @see io.fluxzero.common.search.Facet
 * @see FacetEntry
 */
@Value
public class FacetConstraint implements Constraint {

    /**
     * Factory method to create a constraint that matches documents with the given facet name and value.
     * <p>
     * If the value is a {@link Collection}, multiple facets are matched using an {@link AnyConstraint} over the
     * individual values.
     * <p>
     * A typed identifier matches the facet of an equal identifier and a text facet with its {@link HasId#getId() ID},
     * if the application stores facets by functional ID ({@code fluxzero.search.functionalIdFacets=true}). That includes
     * documents that were stored with the identifier's {@code toString()} before this was enabled. Otherwise a single
     * identifier only matches its ID, and an identifier in a collection its {@code toString()}.
     *
     * @param name  the facet field name (normalized internally)
     * @param value the expected facet value
     * @return a {@code FacetConstraint} or a composite constraint if {@code value} is a collection, or
     * {@link NoOpConstraint} if the name is null or the value is null/empty.
     */
    public static Constraint matchFacet(String name, Object value) {
        if (name == null) {
            return NoOpConstraint.instance;
        }
        var normalizedName = normalizePath(name);
        switch (value) {
            case Collection<?> objects -> {
                List<Constraint> constraints =
                        objects.stream().filter(Objects::nonNull)
                                .map(v -> matchValue(normalizedName, v.toString(), v))
                                .collect(toList());
                return switch (constraints.size()) {
                    case 0 -> NoOpConstraint.instance;
                    case 1 -> constraints.getFirst();
                    default -> AnyConstraint.any(constraints);
                };
            }
            case HasId id -> {
                return matchValue(normalizedName, id.getId(), id);
            }
            case null -> {
                return NoOpConstraint.instance;
            }
            default -> {
                return matchValue(normalizedName, value.toString(), value);
            }
        }
    }

    private static Constraint matchValue(String name, String text, Object value) {
        List<String> idValues = (switch (value) {
            case Enum<?> e -> Stream.of(facetValue(e), text);
            case HasId id -> Stream.of(facetValue(id), id.getId(), id.toString());
            default -> Stream.of(text);
        }).filter(Objects::nonNull).distinct().toList();
        return new FacetConstraint(new FacetEntry(name, text), idValues.equals(List.of(text)) ? null : idValues);
    }

    /**
     * Returns the text under which a value is stored as facet by applications that store facets by functional ID: the
     * {@link HasId#facetValue() facet value} of an identifier, and {@code toString()} for enums and all other values.
     */
    public static String facetValue(Object value) {
        return value instanceof HasId id && !(value instanceof Enum<?>) ? id.facetValue() : value.toString();
    }

    /**
     * Chooses how the query matches facets of typed identifiers, before it is sent. The result holds plain facets only,
     * which every search store understands. The given query does not change.
     *
     * @param query         the query of the application
     * @param functionalIds {@code true} to find identifiers that were stored as facet by functional ID as well as
     *                      those stored by {@code toString()}; {@code false} to match the {@code facet} only
     */
    public static SearchQuery resolveIds(SearchQuery query, boolean functionalIds) {
        var resolved = resolveIds(query.getConstraints(), functionalIds);
        return resolved == query.getConstraints() ? query
                : query.toBuilder().clearConstraints().constraints(resolved).build();
    }

    private static List<Constraint> resolveIds(List<Constraint> constraints, boolean functionalIds) {
        List<Constraint> resolved = constraints.stream().map(c -> resolveIds(c, functionalIds)).toList();
        // Compare instances, because constraints are equal regardless of their idValues.
        return IntStream.range(0, resolved.size()).allMatch(i -> resolved.get(i) == constraints.get(i))
                ? constraints : resolved;
    }

    /**
     * Leaves out empty and repeated constraints. Equal constraints that stand for different typed identifiers are kept.
     */
    static List<Constraint> distinct(Collection<Constraint> constraints) {
        List<Constraint> result = constraints.stream().filter(c -> !NotConstraint.isEmpty(c)).collect(toList());
        if (new HashSet<>(result).size() == result.size()) {
            return result;
        }
        var seen = new HashSet<List<Constraint>>();
        return result.stream().filter(c -> seen.add(List.of(c, resolveIds(c, true)))).collect(toList());
    }

    private static Constraint resolveIds(Constraint constraint, boolean functionalIds) {
        return switch (constraint) {
            case FacetConstraint c when c.idValues != null -> functionalIds
                    ? AnyConstraint.any(c.idValues.stream().map(v -> matchFacet(new FacetEntry(c.facet.getName(), v)))
                                                .toList())
                    : matchFacet(c.facet);
            case AllConstraint c -> {
                var resolved = resolveIds(c.getAll(), functionalIds);
                yield resolved == c.getAll() ? c : AllConstraint.all(resolved);
            }
            case AnyConstraint c -> {
                var resolved = resolveIds(c.getAny(), functionalIds);
                yield resolved == c.getAny() ? c : AnyConstraint.any(resolved);
            }
            case NotConstraint c -> {
                var resolved = resolveIds(c.getNot(), functionalIds);
                yield resolved == c.getNot() ? c : NotConstraint.not(resolved);
            }
            case CollectionValuesConstraint c -> {
                var resolved = resolveIds(c.getCollectionValues(), functionalIds);
                yield resolved == c.getCollectionValues() ? c : new CollectionValuesConstraint(resolved);
            }
            default -> constraint;
        };
    }

    /**
     * Factory method to create a constraint that matches a single {@link FacetEntry}.
     *
     * @param facet the facet to match
     * @return a {@code FacetConstraint} for the provided facet or a {@link NoOpConstraint} if the facet is null
     */
    public static Constraint matchFacet(FacetEntry facet) {
        return facet == null ? NoOpConstraint.instance : new FacetConstraint(facet, null);
    }

    /**
     * The facet that must be present in the document for this constraint to match.
     */
    @NonNull FacetEntry facet;

    // All texts under which a typed identifier can be stored. Kept until the application chooses how to match facets.
    // Not part of equality: without functional ID facets, a typed identifier matches the same as its text.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @EqualsAndHashCode.Exclude
    List<String> idValues;

    @ConstructorProperties({"facet", "idValues"})
    private FacetConstraint(@NonNull FacetEntry facet, List<String> idValues) {
        this.facet = facet;
        // Object mappers can turn an absent list into an empty one, which would match every document.
        this.idValues = idValues == null || idValues.isEmpty() ? null : idValues;
    }

    @Override
    public boolean matches(Document document) {
        return document.getFacets().contains(facet);
    }

    /**
     * This constraint does not apply to specific document paths, so this always returns {@code false}.
     */
    @Override
    public boolean hasPathConstraint() {
        return false;
    }
}
