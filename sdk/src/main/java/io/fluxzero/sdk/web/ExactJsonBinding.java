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

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonFactoryBuilder;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.json.DupDetector;
import com.fasterxml.jackson.core.util.JsonParserDelegate;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.MapperConfig;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBase;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBuilder;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.SettableBeanProperty;
import com.fasterxml.jackson.databind.deser.ValueInstantiator;
import com.fasterxml.jackson.databind.deser.impl.PropertyValueBuffer;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedParameter;
import com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.type.ArrayType;
import io.fluxzero.common.reflection.KotlinReflectionUtils;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.io.IOException;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** A separate reader for original web input. Never change the message serializer or its cached deserializers. */
final class ExactJsonBinding {
    private static final JsonMapper mapper = createMapper();

    private static JsonMapper createMapper() {
        var module = new SimpleModule("Exact web input");
        module.setDeserializerModifier(new Properties());
        var factory = new JsonFactoryBuilder().disable(JsonFactory.Feature.CHARSET_DETECTION).build();
        return JsonMapper.builder(factory)
                .annotationIntrospector(new JacksonAnnotationIntrospector() {
                    @Override
                    public JsonIgnoreProperties.Value findPropertyIgnoralByName(MapperConfig<?> config, Annotated member) {
                        // Jackson applies property overrides after configuring the bean deserializer.
                        return super.findPropertyIgnoralByName(config, member).withoutIgnoreUnknown();
                    }

                    @Override
                    public JsonSetter.Value findSetterInfo(Annotated member) {
                        var settings = super.findSetterInfo(member);
                        // Jackson can enforce a uniform rule while reading, before e.g. JsonNode substitutes a value.
                        if (settings.getContentNulls() == Nulls.DEFAULT && member instanceof AnnotatedParameter p
                            && p.getType().isContainerType()) {
                            var nullable = elementNullability(p);
                            if (!nullable.isEmpty() && !nullable.getFirst()
                                && (!p.getType().getContentType().isContainerType() || !nullable.contains(true))) {
                                return settings.withContentNulls(Nulls.FAIL);
                            }
                        }
                        return settings;
                    }
                })
                .findAndAddModules()
                .addModule(module)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                        DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT, DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                .build();
    }

    static void requireJson(HasMessage message) {
        boolean socket = HttpRequestMethod.WS_MESSAGE.equals(message.getMetadata().get(WebRequest.methodKey));
        String format;
        if (socket && message instanceof DefaultSocketSession.RequestMessage request) {
            format = request.format;
        } else if (socket && message instanceof DeserializingMessage wire
                   && wire.getSerializedObjectIfPresent().isPresent()) {
            format = wire.getSerializedObject().getData().getFormat();
        } else {
            format = DefaultWebRequestContext.contentType(message);
        }
        if (!WebUtils.isJsonContentType(format) && !(socket && "unknown".equals(format))) {
            throw new DeserializationException("Expected a JSON content type");
        }
    }

    private static boolean isKotlin(Class<?> type) {
        return ReflectionUtils.isKotlinReflectionSupported() && ReflectionUtils.getAnnotations(type).stream()
                .anyMatch(a -> a.annotationType().getName().equals("kotlin.Metadata"));
    }

    private static List<Boolean> elementNullability(AnnotatedParameter parameter) {
        return parameter.getMember() instanceof Executable creator
                ? elementNullability(creator.getParameters()[parameter.getIndex()]) : List.of();
    }

    static List<Boolean> elementNullability(Parameter parameter) {
        if (!isKotlin(parameter.getDeclaringExecutable().getDeclaringClass())) {
            return List.of();
        }
        var result = new ArrayList<Boolean>();
        var kotlin = KotlinReflectionUtils.asKotlinParameter(parameter);
        var type = kotlin == null ? null : kotlin.getType();
        while (type != null && !type.getArguments().isEmpty()) {
            type = type.getArguments().getLast().getType();
            if (type != null) {
                result.add(type.isMarkedNullable());
            }
        }
        return result;
    }

    static Object checkElements(Parameter parameter, Object body, Function<Parameter, List<Boolean>> nullability) {
        if (body instanceof Collection<?> || body instanceof Map<?, ?> || body instanceof Object[]) {
            checkElements(body, nullability.apply(parameter), 0);
        }
        return body;
    }

    private static void checkElements(Object body, List<Boolean> nullable, int depth) {
        if (body == null || depth == nullable.size()) {
            return;
        }
        Collection<?> elements = switch (body) {
            case Map<?, ?> map -> map.values();
            case Object[] array -> Arrays.asList(array);
            case Collection<?> collection -> collection;
            default -> List.of();
        };
        for (var element : elements) {
            // Nested readers may already have converted an explicit JSON null.
            if (element == null || element instanceof NullNode || element instanceof Optional<?> o && o.isEmpty()) {
                if (!nullable.get(depth)) {
                    throw new DeserializationException("Expected non-null JSON elements");
                }
            } else {
                checkElements(element, nullable, depth + 1);
            }
        }
    }

    private record Envelope<T>(@JsonProperty(required = true) @JsonSetter(nulls = Nulls.FAIL) T request) {}

    static Object bind(byte[] bytes, Type type, boolean envelope) {
        if (bytes == null) {
            throw new DeserializationException("Expected a non-null JSON request body");
        }
        return bind(bytes, 0, bytes.length, type, envelope);
    }

    static Object bind(byte[] bytes, int offset, int length, Type type, boolean envelope) {
        try (JsonParser parser = mapper.createParser(bytes, offset, length)) {
            if (parser.nextToken() == null || parser.hasToken(JsonToken.VALUE_NULL)) {
                throw new DeserializationException("Expected a non-null JSON request body");
            }
            var body = mapper.constructType(type);
            var target = envelope ? mapper.getTypeFactory().constructParametricType(Envelope.class, body) : body;
            Object decoded = mapper.readValue(parser, target);
            Object result = decoded instanceof Envelope<?> wrapped ? wrapped.request() : decoded;
            if (result == null || parser.nextToken() != null) {
                throw new DeserializationException("Expected one non-null JSON request body");
            }
            return result;
        } catch (IOException e) {
            throw new DeserializationException("Could not deserialize web request body", e);
        }
    }

    private static final class AliasCheckingParser extends JsonParserDelegate {
        private final BeanDeserializerBase bean;
        private final DupDetector assigned;
        private int depth;

        AliasCheckingParser(JsonParser parser, BeanDeserializerBase bean) {
            super(parser);
            this.bean = bean;
            this.assigned = DupDetector.rootDetector(parser);
        }

        @Override
        public JsonToken nextToken() throws IOException {
            if (depth == 0 && hasToken(JsonToken.FIELD_NAME)) {
                var property = bean.findProperty(currentName());
                if (property != null && assigned.isDup(property.getName())) {
                    throw new DeserializationException("Multiple JSON names for the same property");
                }
            }
            var next = super.nextToken();
            if (next != null) {
                depth += next.isStructStart() ? 1 : next.isStructEnd() ? -1 : 0;
            }
            return next;
        }

        @Override
        public JsonParser skipChildren() throws IOException {
            if (isExpectedStartObjectToken() || isExpectedStartArrayToken()) {
                depth--;
            }
            return super.skipChildren();
        }
    }

    private static final class Properties extends BeanDeserializerModifier {
        private record ElementCheck(SettableBeanProperty property, List<Boolean> nullable) {}

        // Jackson's content null policy propagates to nested containers. Kotlin declares it per level.
        // Resolve the types once per deserializer and check the values before invoking the DTO constructor.
        private List<ElementCheck> elementChecks(SettableBeanProperty[] arguments) {
            if (arguments == null) {
                return List.of();
            }
            var checks = new ArrayList<ElementCheck>();
            for (var property : arguments) {
                if (property.getType().isContainerType() && property.getType().getContentType().isContainerType()
                    && property.getMember() instanceof AnnotatedParameter p) {
                    var nullable = elementNullability(p);
                    if (nullable.contains(false) && nullable.contains(true)) {
                        checks.add(new ElementCheck(property, nullable));
                    }
                }
            }
            return checks;
        }

        @Override
        public JsonDeserializer<?> modifyEnumDeserializer(DeserializationConfig config, JavaType type,
                                                          BeanDescription bean, JsonDeserializer<?> deserializer) {
            return ExactScalars.guard(type.getRawClass(), deserializer);
        }

        @Override
        public JsonDeserializer<?> modifyDeserializer(DeserializationConfig config, BeanDescription bean,
                                                       JsonDeserializer<?> deserializer) {
            if (deserializer instanceof BeanDeserializerBase dto
                && bean.findProperties().stream().anyMatch(p -> !p.findAliases().isEmpty())) {
                return checkAliases(dto);
            }
            return ExactScalars.guard(bean.getBeanClass(), deserializer);
        }

        private JsonDeserializer<?> checkAliases(BeanDeserializerBase bean) {
            return new DelegatingDeserializer(bean) {
                @Override
                protected JsonDeserializer<?> newDelegatingInstance(JsonDeserializer<?> delegate) {
                    return delegate instanceof BeanDeserializerBase dto ? checkAliases(dto) : delegate;
                }

                @Override
                public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                    return super.deserialize(new AliasCheckingParser(parser, bean), context);
                }
            };
        }

        @Override
        public JsonDeserializer<?> modifyArrayDeserializer(DeserializationConfig config, ArrayType type,
                                                            BeanDescription bean, JsonDeserializer<?> deserializer) {
            return ExactScalars.guard(type.getRawClass(), deserializer);
        }

        @Override
        public KeyDeserializer modifyKeyDeserializer(DeserializationConfig config, JavaType type, KeyDeserializer delegate) {
            if (!type.isTypeOrSubTypeOf(Number.class) && !type.hasRawClass(UUID.class)) {
                return delegate;
            }
            return new KeyDeserializer() {
                @Override
                public Object deserializeKey(String key, DeserializationContext context) throws IOException {
                    Object value = delegate.deserializeKey(key, context);
                    if (value == null || !key.equals(value.toString()) || value instanceof Double d && !Double.isFinite(d)
                        || value instanceof Float f && !Float.isFinite(f)) {
                        throw new DeserializationException("Expected a canonical UUID or finite numeric map key");
                    }
                    return value;
                }
            };
        }

        @Override
        public BeanDeserializerBuilder updateBuilder(DeserializationConfig config, BeanDescription bean,
                                                     BeanDeserializerBuilder builder) {
            builder.setIgnoreUnknownProperties(bean.getBeanClass() == Envelope.class);
            boolean isRecord = bean.getBeanClass().isRecord();
            List<ElementCheck> checks = isKotlin(bean.getBeanClass())
                    ? elementChecks(builder.getValueInstantiator().getFromObjectArguments(config)) : List.of();
            if (isRecord || !checks.isEmpty()) {
                builder.setValueInstantiator(new ValueInstantiator.Delegating(builder.getValueInstantiator()) {
                    @Override
                    public Object createFromObjectWith(DeserializationContext context, SettableBeanProperty[] properties,
                                                       PropertyValueBuffer buffer) throws IOException {
                        if (isRecord) {
                            for (var property : properties) {
                                if (!buffer.hasParameter(property) && !property.isRequired()
                                    && !property.getType().isPrimitive()
                                    && property.getMetadata().getValueNulls() == Nulls.FAIL) {
                                    buffer.assignParameter(property, null);
                                }
                            }
                        }
                        for (var check : checks) {
                            if (buffer.hasParameter(check.property())) {
                                checkElements(buffer.getParameter(check.property()), check.nullable(), 0);
                            }
                        }
                        return super.createFromObjectWith(context, properties, buffer);
                    }
                });
            }
            return builder;
        }
    }
}
