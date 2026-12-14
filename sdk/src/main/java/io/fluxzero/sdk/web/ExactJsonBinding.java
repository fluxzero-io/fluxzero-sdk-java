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
import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBase;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBuilder;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.SettableBeanProperty;
import com.fasterxml.jackson.databind.deser.ValueInstantiator;
import com.fasterxml.jackson.databind.deser.impl.PropertyValueBuffer;
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.type.ArrayType;
import io.fluxzero.sdk.common.serialization.DeserializationException;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.UUID;

/** A separate reader for original web input. Never change the message serializer or its cached deserializers. */
final class ExactJsonBinding {
    private static final JsonMapper mapper = createMapper();

    private static JsonMapper createMapper() {
        var module = new SimpleModule("Exact web input");
        module.setDeserializerModifier(new Properties());
        var factory = new JsonFactoryBuilder().disable(JsonFactory.Feature.CHARSET_DETECTION).build();
        var builder = JsonMapper.builder(factory);
        for (Module discovered : JsonMapper.findModules()) {
            builder.addModule(exactModule(discovered));
        }
        return builder.addModule(module)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                        DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT, DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                .build();
    }

    private static Module exactModule(Module module) {
        var type = module.getClass();
        if (!type.getName().equals("com.fasterxml.jackson.module.kotlin.KotlinModule")) {
            return module;
        }
        try {
            var loader = type.getClassLoader();
            var feature = loader.loadClass("com.fasterxml.jackson.module.kotlin.KotlinFeature");
            var builder = loader.loadClass(type.getName() + "$Builder").getConstructor().newInstance();
            builder.getClass().getMethod("enable", feature).invoke(builder, feature.getField("StrictNullChecks").get(null));
            return (Module) builder.getClass().getMethod("build").invoke(builder);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Exact Kotlin binding requires KotlinFeature.StrictNullChecks", e);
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
            if (bean.getBeanClass().isRecord()) {
                builder.setValueInstantiator(new ValueInstantiator.Delegating(builder.getValueInstantiator()) {
                    @Override
                    public Object createFromObjectWith(DeserializationContext context, SettableBeanProperty[] properties,
                                                       PropertyValueBuffer buffer) throws IOException {
                        for (var property : properties) {
                            if (!buffer.hasParameter(property) && !property.isRequired()
                                && !property.getType().isPrimitive() && property.getMetadata().getValueNulls() == Nulls.FAIL) {
                                buffer.assignParameter(property, null);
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
