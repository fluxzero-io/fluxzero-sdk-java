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

import io.fluxzero.common.reflection.ReflectionUtils;

import java.lang.reflect.Executable;
import java.util.Map;

/**
 * Binding rules for a typed web request body, applied before validation and handler invocation.
 * {@link HandleWeb#strictBody()} only affects {@link #DEFAULT}. An explicit {@link #STRICT} or
 * {@link #EXACT} applies regardless of that flag. When opting in, use the same effective binding
 * for every route on the method. Conflicting bindings fail handler registration.
 */
public enum BodyBinding {
    /** Use the configured serializer. With {@code strictBody = true}, this is equivalent to {@link #STRICT}. */
    DEFAULT,

    /**
     * Require a single JSON value without duplicate keys, including in nested objects.
     * The configured serializer still binds the value and controls type conversions.
     * Raw bodies, forms and non-JSON formats retain their usual behavior.
     */
    STRICT,

    /**
     * Require one non-null JSON body with unique keys, known properties and matching scalar types.
     * Accept JSON and structured {@code +json} media types. Bind from the original input using an isolated
     * Jackson reader. This includes the syntax checks of {@link #STRICT}.
     * A {@code long} requires a JSON integer within range. Floating-point values may round to the nearest
     * representable value, but overflow and underflow from a nonzero number to zero are rejected.
     * A property may appear only once, whether by its primary name or a {@code @JsonAlias}.
     * Numeric and UUID map keys must match the key type's {@code toString()} representation.
     * Numeric keys must also be finite.
     * Supply {@link java.time.Instant} as an ISO-8601 string and use strings for URI and UUID values.
     * Other module-defined types follow their Jackson deserializers. Explicit property and content deserializers
     * control the tokens they accept. DTO constructors can still normalize the values they receive.
     * A JSON null cannot represent the whole body, even for an optional or tree type.
     * Java references can be null unless the DTO forbids it, e.g. with {@code @JsonSetter(nulls = Nulls.FAIL)}.
     * Use {@code @JsonProperty(required = true)} to require the presence of a creator property independently
     * of whether that property permits null.
     * Kotlin collection element nullability is checked for DTO properties with the Jackson Kotlin module
     * and for whole body parameters with Kotlin reflection.
     *
     * @see WebRequest.Builder#rawJson(String)
     * @see WebRequest.Builder#rawJson(byte[])
     */
    EXACT;

    static BodyBinding forHandler(Executable method) {
        var binding = of(method);
        var routes = WebUtils.bodyAnnotations(method);
        if (routes.size() > 1) {
            boolean explicit = false, conflict = false;
            for (var route : routes) {
                var options = ReflectionUtils.getAnnotationAs(route, HandleWeb.class, Map.class).orElseThrow();
                explicit |= options.get("bodyBinding") instanceof BodyBinding mode && mode != DEFAULT;
                conflict |= of(options) != binding;
            }
            if (explicit && conflict) {
                throw new IllegalArgumentException("Use separate methods for different body bindings on " + method);
            }
        }
        return binding;
    }

    static BodyBinding of(Executable method) {
        return of(ReflectionUtils.getAnnotationAs(method, HandleWeb.class, Map.class).orElse(Map.of()));
    }

    private static BodyBinding of(Map<?, ?> options) {
        if (options.get("bodyBinding") instanceof BodyBinding binding && binding != DEFAULT) {
            return binding;
        }
        return Boolean.TRUE.equals(options.get("strictBody")) ? STRICT : DEFAULT;
    }
}
