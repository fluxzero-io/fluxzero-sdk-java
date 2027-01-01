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
 * Injects an individual form field or multipart part into a handler method parameter.
 * <p>
 * The request must use {@code application/x-www-form-urlencoded} or {@code multipart/form-data}.
 * Standard validation annotations may be declared directly on the injected parameter.
 * </p>
 * <p>
 * Multipart parts can be injected as {@link WebFormPart} to access headers, filename, content type, and bytes. Text
 * fields can be injected as {@code String} or any type that can be read from text, such as {@code Integer} or a custom
 * ID, as in a URL-encoded form; file contents can be injected as {@code byte[]} or
 * {@code java.io.InputStream}. Use a collection or array such as {@code List<WebFormPart>} or {@code UserId[]} to
 * receive every value of a repeated field.
 * </p>
 * <p>
 * A form with a malformed part or encoded value is refused with a
 * {@link io.fluxzero.sdk.common.serialization.DeserializationException}, which the default response mapper answers with
 * 400 Bad Request. A multipart body without its boundary is read as an empty form.
 * </p>
 *
 * The handler's {@link HandleWeb#maxBodyBytes()} can limit the entire encoded form body before binding,
 * including multipart boundaries and headers. {@link BodyBinding#EXACT} cannot be used with form parameters.
 *
 * <h2>Examples:</h2>
 * <pre>{@code
 * @HandlePost("/newsletter")
 * void subscribe(@FormParam @NotBlank String email) { ... }
 *
 * @HandlePost("/user")
 * UserId createUser(@FormParam UserForm form) { ... }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@WebParam(type = WebParameterSource.FORM)
public @interface FormParam {

    /**
     * Form parameter name. If left empty, it defaults to the method parameter's name;
     */
    String value() default "";
}
