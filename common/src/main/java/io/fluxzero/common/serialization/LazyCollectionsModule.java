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

package io.fluxzero.common.serialization;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.BeanDeserializerBuilder;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.deser.SettableBeanProperty;
import com.fasterxml.jackson.databind.deser.impl.SetterlessProperty;
import com.fasterxml.jackson.databind.module.SimpleModule;
import io.fluxzero.common.reflection.ReflectionUtils;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a collection of Kotlin's {@code by lazy} as it was written. Jackson adds what it reads to a collection without a
 * setter, so that it would also keep what the property itself computes, usually the same content. A collection that
 * cannot be changed always is what the property computes.
 */
class LazyCollectionsModule extends SimpleModule {
    LazyCollectionsModule() {
        setDeserializerModifier(new BeanDeserializerModifier() {
            @Override
            public BeanDeserializerBuilder updateBuilder(DeserializationConfig config, BeanDescription type,
                                                         BeanDeserializerBuilder builder) {
                List<SettableBeanProperty> properties = new ArrayList<>();
                builder.getProperties().forEachRemaining(properties::add);
                properties.stream()
                        .filter(property -> property instanceof SetterlessProperty && !property.hasValueDeserializer()
                                            && isLazy(type.getBeanClass(), property))
                        .forEach(property -> builder.addOrReplaceProperty(
                                property.withValueDeserializer(new ComputedCollection(null)), true));
                return builder;
            }
        });
    }

    private static boolean isLazy(Class<?> type, SettableBeanProperty property) {
        return property.getMember().getMember() instanceof Method getter
               && ReflectionUtils.getField(type, ReflectionUtils.getPropertyName(getter) + "$delegate")
                       .filter(field -> field.getType().getName().equals("kotlin.Lazy")).isPresent();
    }

    private static class ComputedCollection extends JsonDeserializer<Object> implements ContextualDeserializer {
        private final JsonDeserializer<Object> delegate;

        ComputedCollection(JsonDeserializer<Object> delegate) { this.delegate = delegate; }

        @Override
        public JsonDeserializer<?> createContextual(DeserializationContext context, BeanProperty property)
                throws JsonMappingException {
            JavaType type = property.getType();
            // The type of the property itself may have no constructor.
            return new ComputedCollection(context.findContextualValueDeserializer(type.isMapLikeType()
                    ? context.getTypeFactory().constructMapType(LinkedHashMap.class, type.getKeyType(), type.getContentType())
                    : context.getTypeFactory().constructCollectionType(ArrayList.class, type.getContentType()), property));
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            return delegate.deserialize(parser, context);
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public Object deserialize(JsonParser parser, DeserializationContext context, Object computed) throws IOException {
            Object written = delegate.deserialize(parser, context);
            try {
                // Adding comes first: it fails if this is a view of another collection.
                switch (computed) {
                    case Map map when !map.equals(written) -> {
                        map.putAll((Map<?, ?>) written);
                        map.keySet().retainAll(((Map<?, ?>) written).keySet());
                    }
                    case Set set when !set.equals(new HashSet<>((List<?>) written)) -> {
                        set.addAll((List<?>) written);
                        set.retainAll(new HashSet<>((List<?>) written));
                    }
                    case List list when !list.equals(written) -> {
                        int size = list.size();
                        list.addAll((List<?>) written);
                        list.subList(0, size).clear();
                    }
                    case Collection collection when !(collection instanceof Set || collection instanceof List) -> {
                        List<?> before = new ArrayList<>(collection);
                        if (!before.equals(written)) {
                            collection.addAll((List<?>) written);
                            before.forEach(collection::remove);
                        }
                    }
                    default -> {}
                }
            } catch (UnsupportedOperationException ignored) {
                // The property computes it.
            }
            return computed;
        }
    }
}
