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

package io.fluxzero.common.search;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.introspect.AnnotatedField;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.AnnotatedMethod;
import com.fasterxml.jackson.databind.introspect.AnnotatedParameter;
import com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.fluxzero.common.SearchUtils;
import io.fluxzero.common.ThrowingFunction;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.search.FacetEntry;
import io.fluxzero.common.api.search.SerializedDocument;
import io.fluxzero.common.api.search.SortableEntry;
import io.fluxzero.common.api.search.constraints.FacetConstraint;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.common.search.Document.Entry;
import io.fluxzero.common.search.Document.EntryType;
import io.fluxzero.common.search.Document.Path;
import io.fluxzero.common.serialization.JsonUtils;
import io.fluxzero.common.serialization.DecimalSerializer;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.AccessibleObject;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.SearchUtils.asIntegerOrString;
import static io.fluxzero.common.api.Data.DOCUMENT_FORMAT;
import static io.fluxzero.common.api.Data.JSON_FORMAT;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotation;
import static io.fluxzero.common.reflection.ReflectionUtils.getMemberAnnotation;
import static io.fluxzero.common.reflection.ReflectionUtils.getPropertyName;
import static io.fluxzero.common.reflection.ReflectionUtils.getTypeAnnotation;
import static io.fluxzero.common.reflection.ReflectionUtils.isLeafValue;
import static java.util.Collections.emptySet;
import static java.util.Optional.ofNullable;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static io.fluxzero.common.ObjectUtils.isBlank;

/**
 * Implementation of {@link Inverter} that uses Jackson to invert an Object into a {@link SerializedDocument} and back
 * into a {@link JsonNode}.
 */
@Slf4j
@Getter(AccessLevel.PROTECTED)
@AllArgsConstructor
public class JacksonInverter implements Inverter<JsonNode> {
    public static final String METADATA_PATH_PREFIX = "$metadata";

    private final JsonMapper objectMapper;
    private final ThrowingFunction<Object, String> summarizer;

    @Getter(value = AccessLevel.PRIVATE, lazy = true)
    private final boolean defaultSummary = getClass() == JacksonInverter.class
            || ReflectionUtils.getAllMethods(getClass()).stream()
            .filter(m -> m.getName().equals("summarize") && m.getParameterCount() == 1
                         && m.getParameterTypes()[0] == Object.class)
            .allMatch(m -> m.getDeclaringClass() == JacksonInverter.class);

    @SuppressWarnings("unused")
    public JacksonInverter() {
        this(JsonUtils.writer);
    }

    public JacksonInverter(JsonMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.summarizer = createSummarizer(this);
    }

    @Getter(value = AccessLevel.PRIVATE, lazy = true)
    private final ObjectWriter documentWriter = objectMapper.writer()
            .withAttribute(DecimalSerializer.NUMERIC_DOCUMENT, true);

    /*
        Summarize
     */

    protected static Function<AnnotatedMember, Boolean> searchIgnoreCache = memoize(
            m -> getMemberAnnotation(m.getDeclaringClass(), m.getName(), SearchExclude.class)
                    .or(() -> ofNullable(getTypeAnnotation(m.getDeclaringClass(), SearchExclude.class)))
                    .map(a -> a instanceof SearchExclude s
                            ? s : a.annotationType().getAnnotation(SearchExclude.class))
                    .map(SearchExclude::value).orElse(false));

    protected static ThrowingFunction<Object, String> createSummarizer(JacksonInverter inverter) {
        JacksonInverter summarizer = new JacksonInverter(inverter.objectMapper.rebuild().annotationIntrospector(
                new JacksonAnnotationIntrospector() {
                    @Override
                    public boolean hasIgnoreMarker(AnnotatedMember m) {
                        if (super.hasIgnoreMarker(m)) {
                            return true;
                        }
                        if (m instanceof AnnotatedField || m instanceof AnnotatedMethod
                            || m instanceof AnnotatedParameter) {
                            return searchIgnoreCache.apply(m);
                        }
                        return false;
                    }
                }).build(), o -> {
            throw new UnsupportedOperationException();
        });
        return new SearchSummarizer(summarizer);
    }

    private record SearchSummarizer(JacksonInverter inverter) implements ThrowingFunction<Object, String> {
        Map<Entry, List<Path>> entries(Object value) throws Exception {
            return inverter.invert(inverter.getDocumentWriter().writeValueAsBytes(value));
        }

        @Override
        public String apply(Object value) throws Exception {
            return summarizeEntries(entries(value));
        }
    }

    private static String summarizeEntries(Map<Entry, List<Path>> entries) {
        return entries.keySet().stream().map(Entry::asPhrase).distinct().collect(joining(" "));
    }

    /**
     * Produces the document summary using this inverter's configured summarizer.
     */
    @SneakyThrows
    public String summarize(Object value) {
        return summarizer.apply(value);
    }

    /*
        Inversion
     */

    @Override
    @SneakyThrows
    public SerializedDocument toDocument(Object value, String type, int revision, String id, String collection,
                                         Instant timestamp, Instant end, Metadata metadata) {
        byte[] data = getDocumentWriter().writeValueAsBytes(value);
        Map<Entry, List<Path>> entries = new LinkedHashMap<>(invert(data));
        var searchableEntries = summarizer instanceof SearchSummarizer s && isDefaultSummary()
                ? s.entries(value) : null;
        // Reuse the filtered inversion while retaining custom constructors and virtual summarize() overrides.
        String valueSummary = searchableEntries == null ? summarize(value) : summarizeEntries(searchableEntries);
        metadata = metadata == null ? Metadata.empty() : metadata;
        if (metadata.containsKey(SearchExclusions.METADATA_KEY)) {
            metadata = metadata.without(SearchExclusions.METADATA_KEY);
        }
        Set<String> exclusions = new LinkedHashSet<>();
        if (searchableEntries != null) {
            entries.forEach((entry, paths) -> {
                var included = searchableEntries.get(entry);
                if (paths.equals(included)) {
                    return;
                }
                Set<Path> includedPaths = included == null ? Set.of()
                        : included.isEmpty() ? Set.of(Path.EMPTY_PATH) : new HashSet<>(included);
                for (Path path : paths.isEmpty() ? List.of(Path.EMPTY_PATH) : paths) {
                    if (!includedPaths.contains(path)) {
                        exclusions.add(path.getValue());
                    }
                }
            });
        }
        addMetadataEntries(entries, metadata);
        String summary = combineSummary(valueSummary, summarizeMetadata(metadata));
        SearchExclusions.addTo(entries, exclusions);
        return new SerializedDocument(new Document(id, type, revision, collection,
                                                   timestamp, end, entries, () -> summary,
                                                   getFacets(value),
                                                   getSortables(value)));
    }

    /*
        Facets
     */

    private static final ScopedValue<Boolean> functionalIdFacets = ScopedValue.newInstance();

    /**
     * Runs a task in which created documents store typed identifiers as facets by functional ID if {@code enabled}, or
     * else by {@code toString()}. The choice belongs to the application that stores the document. It is not a setting
     * of the inverter, because applications can share a serializer.
     */
    public static <T> T withFunctionalIdFacets(boolean enabled, Supplier<T> task) {
        return ScopedValue.where(functionalIdFacets, enabled).call(task::get);
    }

    protected Set<FacetEntry> getFacets(Object value) {
        return getFacetsStream(value).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    protected Stream<FacetEntry> getFacetsStream(Object value) {
        if (value == null) {
            return Stream.empty();
        }
        var properties = ReflectionUtils.getAnnotatedProperties(value.getClass(), Facet.class);
        return properties.stream().flatMap(p -> ofNullable(ReflectionUtils.getValue(p, value)).stream()
                .flatMap(o -> getFacets(p, o)));
    }

    protected Stream<FacetEntry> getFacets(AccessibleObject holder, Object propertyValue) {
        return switch (propertyValue) {
            case null -> Stream.empty();
            case Collection<?> collection -> collection.stream().flatMap(v -> getFacets(holder, v));
            case Map<?, ?> map -> map.entrySet().stream().flatMap(e -> getFacets(holder, e.getValue()).map(
                    f -> f.toBuilder().name("%s/%s".formatted(f.getName(), String.valueOf(e.getKey()))).build()));
            default -> {
                String name = getAnnotation(holder, Facet.class).map(Facet::value).filter(s -> !s.isBlank())
                        .orElseGet(() -> getPropertyName(holder));
                if (isLeafValue(propertyValue)
                    || ReflectionUtils.getTypeAnnotation(propertyValue.getClass(), Facet.class) != null) {
                    String stringValue = functionalIdFacets.orElse(false)
                            ? FacetConstraint.facetValue(propertyValue) : propertyValue.toString();
                    yield isBlank(stringValue) ? Stream.empty() : Stream.of(new FacetEntry(name, stringValue));
                }
                yield getFacetsStream(propertyValue).map(
                        f -> f.toBuilder().name("%s/%s".formatted(name, f.getName())).build());
            }
        };
    }

    protected void addMetadataEntries(Map<Entry, List<Path>> valueMap, Metadata metadata) {
        if (metadata == null || metadata.getEntries().isEmpty()) {
            return;
        }
        metadata.getEntries().forEach((key, value) -> {
            try {
                JsonNode metadataNode = parseMetadataValue(value);
                Map<Entry, List<Path>> metadataEntries = invert(objectMapper.writeValueAsBytes(metadataNode));
                String root = metadataPath(key);
                metadataEntries.forEach((entry, paths) -> {
                    List<Path> locations = valueMap.computeIfAbsent(entry, ignored -> new ArrayList<>());
                    if (paths.isEmpty()) {
                        locations.add(new Path(root));
                    } else {
                        paths.stream().map(path -> new Path(root + "/" + path.getValue())).forEach(locations::add);
                    }
                });
            } catch (Exception e) {
                log.warn("Failed to index document metadata entry {}", key, e);
            }
        });
    }

    protected String summarizeMetadata(Metadata metadata) {
        if (metadata == null || metadata.getEntries().isEmpty()) {
            return "";
        }
        return metadata.getEntries().values().stream().map(this::parseMetadataValue)
                .flatMap(node -> invert(writeJson(node)).keySet().stream())
                .map(Entry::asPhrase)
                .distinct()
                .collect(joining(" "));
    }

    @SneakyThrows
    private byte[] writeJson(JsonNode node) {
        return objectMapper.writeValueAsBytes(node);
    }

    protected String combineSummary(String summary, String metadataSummary) {
        if (metadataSummary == null || metadataSummary.isBlank()) {
            return summary;
        }
        if (summary == null || summary.isBlank()) {
            return metadataSummary;
        }
        return summary + " " + metadataSummary;
    }

    protected JsonNode parseMetadataValue(String value) {
        if (value == null) {
            return NullNode.getInstance();
        }
        try {
            return objectMapper.readTree(value);
        } catch (Exception ignored) {
            return TextNode.valueOf(value);
        }
    }

    /**
     * Returns the reserved metadata path for the key, escaping it as a search field name.
     */
    public static String metadataPath(String key) {
        return METADATA_PATH_PREFIX + "/" + SearchUtils.escapeFieldName(key);
    }

    /**
     * Returns whether the path is the reserved metadata root or one of its descendants; null returns false.
     */
    public static boolean isMetadataPath(String path) {
        return path != null && (path.equals(METADATA_PATH_PREFIX) || path.startsWith(METADATA_PATH_PREFIX + "/"));
    }

    /**
     * Reconstructs metadata from entries beneath the reserved metadata root, preserving structured values as JSON
     * strings.
     */
    @SuppressWarnings("unchecked")
    public static Metadata extractMetadata(Map<Entry, List<Path>> entries) {
        SortedMap<Object, Object> tree = null;
        for (Map.Entry<Entry, List<Path>> entry : entries.entrySet()) {
            for (Path location : entry.getValue()) {
                String path = location.getValue();
                if (!isMetadataPath(path) || path.equals(METADATA_PATH_PREFIX)) {
                    continue;
                }
                if (tree == null) {
                    tree = new TreeMap<>();
                }
                String relativePath = path.substring(METADATA_PATH_PREFIX.length() + 1);
                SortedMap<Object, Object> parent = tree;
                Iterator<String> iterator = Path.split(relativePath).iterator();
                while (iterator.hasNext()) {
                    String rawSegment = iterator.next();
                    Object segment = parent == tree
                            ? SearchUtils.unescapeFieldName(rawSegment)
                            : asIntegerOrString(rawSegment);
                    if (iterator.hasNext()) {
                        parent = (SortedMap<Object, Object>) parent.computeIfAbsent(segment, s -> new TreeMap<>());
                    } else {
                        parent.put(segment, toJsonNode(entry.getKey()));
                    }
                }
            }
        }
        if (tree == null) {
            return Metadata.empty();
        }
        Map<String, String> result = new LinkedHashMap<>();
        tree.forEach((key, value) -> {
            JsonNode node = toJsonNode(value);
            result.put(key.toString(),
                       node.isTextual() ? node.asText() : Metadata.objectMapper.valueToTree(node).toString());
        });
        return Metadata.of(result);
    }

    private static JsonNode toJsonNode(Object struct) {
        if (struct instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked") SortedMap<Object, Object> map = (SortedMap<Object, Object>) struct;
            if (map.isEmpty()) {
                return NullNode.getInstance();
            }
            if (map.firstKey() instanceof Integer) {
                List<JsonNode> values = new ArrayList<>(map.size());
                for (Object value : map.values()) {
                    values.add(toJsonNode(value));
                }
                return new ArrayNode(JsonUtils.writer.getNodeFactory(), values);
            }
            Map<String, JsonNode> values = new HashMap<>();
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                String key = SearchUtils.unescapeFieldName(entry.getKey().toString());
                JsonNode value = toJsonNode(entry.getValue());
                JsonNode previous = values.putIfAbsent(key, value);
                if (previous != null) {
                    throw new IllegalStateException("Duplicate key %s (attempted merging values %s and %s)"
                                                            .formatted(key, previous, value));
                }
            }
            return new ObjectNode(JsonUtils.writer.getNodeFactory(), values);
        }
        if (struct instanceof JsonNode node) {
            return node;
        }
        throw new IllegalArgumentException("Unrecognized structure: " + struct);
    }

    private static JsonNode toJsonNode(Entry entry) {
        return switch (entry.getType()) {
            case TEXT -> new TextNode(entry.getValue());
            case NUMERIC -> new DecimalNode(new BigDecimal(entry.getValue()));
            case BOOLEAN -> BooleanNode.valueOf(Boolean.parseBoolean(entry.getValue()));
            case NULL -> NullNode.getInstance();
            case EMPTY_ARRAY -> new ArrayNode(JsonUtils.writer.getNodeFactory());
            case EMPTY_OBJECT -> new ObjectNode(JsonUtils.writer.getNodeFactory());
        };
    }

    /*
        Indexed entries
     */

    protected Set<SortableEntry> getSortables(Object value) {
        if (value == null) {
            return emptySet();
        }
        return new TreeSet<>(getSortableEntries(value).filter(e -> e.getValue() != null).collect(
                toMap(e -> e.getPath().getShortValue(), identity(), SortableEntry::merge)).values());
    }

    protected Stream<SortableEntry> getSortableEntries(Object value) {
        if (value == null) {
            return Stream.empty();
        }
        var properties = ReflectionUtils.getAnnotatedProperties(value.getClass(), Sortable.class);
        return properties.stream().flatMap(p -> ofNullable(ReflectionUtils.getValue(p, value)).stream()
                .flatMap(o -> getSortableEntries(p, o)));
    }

    protected Stream<SortableEntry> getSortableEntries(AccessibleObject holder, Object propertyValue) {
        return switch (propertyValue) {
            case null -> Stream.empty();
            case Collection<?> collection -> collection.stream().flatMap(v -> getSortableEntries(holder, v));
            case Map<?, ?> map -> map.entrySet().stream().flatMap(e -> getSortableEntries(holder, e.getValue()).map(
                    f -> f.withName("%s/%s".formatted(f.getName(), String.valueOf(e.getKey())))));
            default -> {
                String name = getAnnotation(holder, Sortable.class).map(Sortable::value).filter(s -> !s.isBlank())
                        .orElseGet(() -> getPropertyName(holder));
                if (isLeafValue(propertyValue)
                    || ReflectionUtils.getTypeAnnotation(propertyValue.getClass(), Sortable.class) != null) {
                    yield Stream.of(new SortableEntry(name, propertyValue));
                }
                yield getSortableEntries(propertyValue).map(f -> f.withName("%s/%s".formatted(name, f.getName())));
            }
        };
    }

    @SneakyThrows
    protected Map<Entry, List<Path>> invert(byte[] json) {
        Map<Entry, List<Path>> valueMap = new LinkedHashMap<>();
        try (JsonParser parser = objectMapper.getFactory().createParser(json)) {
            JsonToken token = parser.nextToken();
            if (token != null) {
                processToken(token, valueMap, "", parser);
            }
        }
        return valueMap;
    }

    @SneakyThrows
    protected JsonToken processToken(JsonToken token, Map<Entry, List<Path>> valueMap, String path,
                                     JsonParser parser) {
        switch (token) {
            case START_ARRAY -> parseArray(parser, valueMap, path);
            case START_OBJECT -> parseObject(parser, valueMap, path);
            default -> registerValue(getEntryType(token), parser.getText(), path, valueMap);
        }
        return parser.nextToken();
    }

    protected EntryType getEntryType(JsonToken token) {
        return switch (token) {
            case VALUE_STRING -> EntryType.TEXT;
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> EntryType.NUMERIC;
            case VALUE_TRUE, VALUE_FALSE -> EntryType.BOOLEAN;
            case VALUE_NULL -> EntryType.NULL;
            default -> throw new IllegalArgumentException("Unsupported value token: " + token);
        };
    }

    protected void registerValue(EntryType type, String value, String path, Map<Entry, List<Path>> valueMap) {
        List<Path> locations = valueMap.computeIfAbsent(new Entry(type, value), key -> new ArrayList<>());
        if (!isBlank(path)) {
            locations.add(new Path(path));
        }
    }

    @SneakyThrows
    private void parseArray(JsonParser parser, Map<Entry, List<Path>> valueMap, String root) {
        JsonToken token = parser.nextToken();
        if (token.isStructEnd()) {
            registerValue(EntryType.EMPTY_ARRAY, "[]", root, valueMap);
        } else {
            root = root.isEmpty() ? root : root + "/";
            for (int i = 0; !token.isStructEnd(); i++) {
                token = processToken(token, valueMap, root + i, parser);
            }
        }
    }

    @SneakyThrows
    protected void parseObject(JsonParser parser, Map<Entry, List<Path>> valueMap, String root) {
        JsonToken token = parser.nextToken();
        if (token.isStructEnd()) {
            registerValue(EntryType.EMPTY_OBJECT, "{}", root, valueMap);
        } else {
            root = root.isEmpty() ? root : root + "/";
            String path = root;
            while (!token.isStructEnd()) {
                if (token == JsonToken.FIELD_NAME) {
                    String fieldName = parser.currentName();
                    fieldName = SearchUtils.escapeFieldName(fieldName);
                    path = root + fieldName;
                    token = parser.nextToken();
                    continue;
                }
                token = processToken(token, valueMap, path, parser);
            }
        }
    }

    /*
        Reversion
     */

    @Override
    public Class<JsonNode> getOutputType() {
        return JsonNode.class;
    }

    @Override
    public Data<JsonNode> convert(Data<byte[]> data) {
        return fromData(data);
    }

    @Override
    public Data<?> convertFormat(Data<byte[]> data) {
        if (DOCUMENT_FORMAT.equals(data.getFormat())) {
            return convert(data);
        }
        return data;
    }

    /**
     * Optional read-only input capability for entries decoded from the exact backing document bytes. Callers must
     * own an immutable snapshot of both bytes and entries. Type/revision changes may retain this capability;
     * replacing or mapping the payload must drop it. Converters still process the ordinary Data envelope.
     */
    public interface DocumentBytes extends Data.ByteArrayView {
        /**
         * Returns the inverted entries and the document paths where each entry occurs.
         */
        Map<Entry, List<Path>> entries();
    }

    @SuppressWarnings("unchecked")
    protected Data<JsonNode> fromData(Data<byte[]> data) {
        if (JSON_FORMAT.equals(data.getFormat())) {
            return data.map(d -> getObjectMapper().readTree(d));
        }
        Map<Entry, List<Path>> entries = DOCUMENT_FORMAT.equals(data.getFormat())
                && data.byteArrayView() instanceof DocumentBytes cached
                ? cached.entries() : DefaultDocumentSerializer.INSTANCE.deserializePayload(data);
        if (entries.isEmpty()) {
            return toJsonData(NullNode.getInstance(), data);
        }
        Map<Object, Object> tree = new TreeMap<>();
        PathSegments segments = null;
        for (Map.Entry<Entry, List<Path>> entry : entries.entrySet()) {
            JsonNode valueNode = toJsonNode(entry.getKey());
            List<Path> paths = entry.getValue();
            if (paths.isEmpty()) {
                return toJsonData(valueNode, data);
            }
            if (segments == null) {
                segments = new PathSegments();
            }
            PathSegments pathSegments = segments;
            paths.forEach(path -> {
                if (isMetadataPath(path.getValue())) {
                    return;
                }
                Map<Object, Object> parent = tree;
                // The common, unescaped case needs neither a segment list nor a stream/iterator for every leaf.
                if (path.getValue().indexOf('\\') < 0) {
                    String pointer = path.getValue();
                    int start = 0;
                    int separator;
                    while ((separator = pointer.indexOf('/', start)) >= 0) {
                        Object segment = pathSegments.parse(pointer, start, separator);
                        parent = (Map<Object, Object>) parent.computeIfAbsent(segment, s -> new TreeMap<>());
                        start = separator + 1;
                    }
                    putValue(parent, pathSegments.parse(pointer, start, pointer.length()), valueNode);
                    return;
                }
                Iterator<String> iterator = Path.split(path.getValue()).iterator();
                while (iterator.hasNext()) {
                    var segment = asIntegerOrString(iterator.next());
                    if (iterator.hasNext()) {
                        parent = (Map<Object, Object>) parent.computeIfAbsent(segment, s -> new TreeMap<>());
                    } else {
                        putValue(parent, segment, valueNode);
                    }
                }
            });
        }
        return toJsonData(toJsonNode(tree), data);
    }

    private static void putValue(Map<Object, Object> parent, Object segment, JsonNode value) {
        Object existing = parent.put(segment, value);
        if (existing != null) {
            log.warn("Multiple entries share the same pointer: {} and {}", existing, value);
        }
    }

    /* Repeated field names share strings within this conversion only. A direct-mapped cache holds at most 32
       short names; collisions replace a slot without probing. Array indices need no intermediate substring. */
    private static final class PathSegments {
        private String[] names;

        Object parse(String path, int start, int end) {
            if (start == 0 && end == path.length()) {
                return asIntegerOrString(path);
            }
            int length = end - start;
            if (length > 0 && length <= 9) {
                int number = 0;
                int i = start;
                for (; i < end; i++) {
                    char c = path.charAt(i);
                    if (c < '0' || c > '9') {
                        break;
                    }
                    number = number * 10 + c - '0';
                }
                if (i == end) {
                    return number;
                }
            }
            if (length > 64) {
                return asIntegerOrString(path.substring(start, end));
            }
            if (names == null) {
                names = new String[32];
            }
            // A short suffix keeps lookup work bounded even for long, unique field names.
            int hash = length;
            for (int i = Math.max(start, end - 4); i < end; i++) {
                hash = 31 * hash + path.charAt(i);
            }
            int slot = (hash * 0x9E3779B9) >>> 27; // Spread the suffix over the 32 slots.
            String name = names[slot];
            if (name != null && name.length() == length && path.regionMatches(start, name, 0, length)) {
                return name;
            }
            String segment = path.substring(start, end);
            Object result = asIntegerOrString(segment);
            if (result instanceof String) {
                names[slot] = segment;
            }
            return result;
        }
    }

    protected Data<JsonNode> toJsonData(JsonNode node, Data<byte[]> data) {
        return new Data<>(node, data.getType(), data.getRevision(), JSON_FORMAT);
    }

    protected JsonNode toJsonNodeInstance(Object struct) {
        if (struct instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked") SortedMap<Object, Object> map = (SortedMap<Object, Object>) struct;
            return map.keySet().stream().findFirst().<JsonNode>map(firstKey -> firstKey instanceof Integer
                    ? new ArrayNode(objectMapper.getNodeFactory(),
                                    map.values().stream().map(this::toJsonNodeInstance).collect(toList()))
                    : new ObjectNode(objectMapper.getNodeFactory(), map.entrySet().stream().collect(
                    toMap(e -> {
                        String key = e.getKey().toString();
                        key = SearchUtils.unescapeFieldName(key);
                        return key;
                    }, e -> toJsonNodeInstance(e.getValue()))))).orElse(NullNode.getInstance());
        }
        if (struct instanceof JsonNode) {
            return (JsonNode) struct;
        }
        throw new IllegalArgumentException("Unrecognized structure: " + struct);
    }
}
