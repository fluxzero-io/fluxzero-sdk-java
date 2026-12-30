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

import io.fluxzero.common.MessageType;
import io.fluxzero.sdk.publishing.dataprotection.MissingProtectedDataPolicy;
import io.fluxzero.sdk.tracking.handling.HandleMessage;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method or meta-annotation as a handler for incoming web requests ({@link MessageType#WEBREQUEST}).
 * <p>
 * Web requests received by the Fluxzero Runtime are logged. Connected client applications can route these requests using
 * this annotation or one of its specific variants, like {@link HandleGet}, {@link HandlePost}, etc.
 * </p>
 *
 * <p>
 * This annotation can be used directly to handle any method (GET, POST, etc.), or indirectly via more specific
 * annotations like {@link HandleGet}, {@link HandlePost}, {@link HandleSocketOpen}, etc.
 * </p>
 *
 * <p>
 * By default, a handler will return a result which is published to the {@code WebResponse} log. To suppress this
 * behavior, set {@code passive = true}.
 * </p>
 *
 * @see MessageType#WEBREQUEST
 * @see HandleGet
 * @see HandleSocketOpen
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.ANNOTATION_TYPE})
@HandleMessage(MessageType.WEBREQUEST)
public @interface HandleWeb {
    /**
     * Enables {@link BodyBinding#STRICT} when {@link #bodyBinding()} is {@link BodyBinding#DEFAULT}.
     * An explicit {@code STRICT} or {@code EXACT} applies whether this flag is true or false.
     */
    boolean strictBody() default false;

    /**
     * Selects how to bind a typed request body. {@link BodyBinding#DEFAULT} honors {@link #strictBody()}.
     * {@link BodyBinding#STRICT} checks JSON syntax before normal binding. Programmatically supplied
     * typed objects have no JSON syntax to validate. Invalid input maps to HTTP 400 by default.
     * <p>
     * {@link BodyBinding#EXACT} also checks token types and accepts only UTF-8 JSON. Supply the original
     * input, for example with {@link WebRequest.Builder#rawJson(String)}. Exact binding requires
     * one whole typed body. Injected parameters may accompany it. Raw, named body and form parameters
     * cannot be combined with exact binding.
     */
    BodyBinding bodyBinding() default BodyBinding.DEFAULT;

    /**
     * Inclusive byte limit for a single whole request body, independent of the binding policy.
     * A handler may take just a {@link WebRequest} and injected parameters such as path variables,
     * or use {@link FormParam} parameters. For forms, the entire encoded body counts, including multipart
     * boundaries and part headers, and the limit is checked before form binding.
     * Exact binding still requires a typed body. Use the same limit for every route on the method.
     * The limit is checked before the media type.
     * The default {@code -1} disables this check. Counts actual input including whitespace and a socket
     * request envelope. A reply with a pending ID can exceed the limit when identified by its JSON envelope
     * or an explicit binary {@link SocketResponse} type. Untyped binary frames remain bounded.
     * A stream is buffered up to the limit before binding. This is separate from proxy
     * transport limits. A violation produces {@link WebBodyTooLargeException} and HTTP 413 by default.
     */
    int maxBodyBytes() default -1;

    /**
     * Determines how the handler responds when referenced protected data is no longer available.
     */
    MissingProtectedDataPolicy onMissingProtectedData() default MissingProtectedDataPolicy.DEFAULT;

    /**
     * One or more path patterns this handler applies to (e.g. {@code /users}, {@code /accounts/{id}},
     * {@code /accounts/*&#47;users}). If empty, the path is based on the {@link Path} annotation, or {@code /} when no base is declared.
     * <p>
     * Patterns support literal path parts, {@code {name}} parameters, {@code {name:regex}} constrained parameters,
     * and {@code *} wildcards. A non-final {@code *} matches within a single path segment, while a final {@code *}
     * matches the rest of the path. Optional path fragments can be declared with square brackets, for example
     * {@code /users[/{id}]}. Trailing slashes on non-root paths are ignored.
     */
    String[] value() default {};

    /**
     * If {@code true}, disables this handler during discovery.
     */
    boolean disabled() default false;

    /**
     * HTTP or WebSocket methods that this handler supports (e.g. GET, POST, WS_OPEN). Default is
     * {@link HttpRequestMethod#ANY}.
     */
    String[] method() default HttpRequestMethod.ANY;

    /**
     * If {@code true}, the handler will not publish a response to the {@code WebResponse} log.
     */
    boolean passive() default false;

    /**
     * If {@code true}, indexed web request messages whose effective timeout has already expired may be skipped before
     * this handler is invoked.
     * <p>
     * Defaults to {@code true} for HTTP handlers because stale responses are usually no longer useful. WebSocket
     * lifecycle annotations opt out because those messages represent connection events rather than ordinary requests.
     */
    boolean skipExpiredRequests() default true;

    /**
     * If {@code true}, {@code HEAD} requests may be routed to matching {@code GET} handlers when no explicit
     * {@code HEAD} handler is present. Only applies to {@code GET} mappings.
     */
    boolean autoHead() default true;

    /**
     * If {@code true}, matching routes may contribute to automatically generated {@code OPTIONS} responses when no
     * explicit {@code OPTIONS} handler is present.
     */
    boolean autoOptions() default true;
}
