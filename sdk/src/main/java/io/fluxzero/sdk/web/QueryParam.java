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
package io.fluxzero.sdk.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Injects an HTTP query parameter into a handler method parameter.
 * <p>
 * Standard validation annotations such as {@code @NotBlank}, {@code @Min}, or {@code @Pattern} may be declared
 * directly on the injected parameter.
 * </p>
 * <p>
 * Use a collection or array such as {@code Set<UserId>} to receive every value of a repeated parameter, converted to the
 * declared element type.
 * </p>
 *
 * <h2>Example:</h2>
 * <pre>{@code
 * @HandleGet("/search")
 * public List<User> search(@QueryParam @NotBlank String keyword) { ... }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@WebParam(type = WebParameterSource.QUERY)
public @interface QueryParam {
    /**
     * Query parameter name. If left empty, it defaults to the method parameter's name;
     */
    String value() default "";
}
