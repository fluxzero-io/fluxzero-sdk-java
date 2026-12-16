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
import io.fluxzero.common.api.Metadata;
import io.fluxzero.sdk.common.exception.FunctionalException;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.configuration.ApplicationProperties;
import io.fluxzero.sdk.tracking.handling.NotFoundException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.validation.ValidationException;

import java.util.concurrent.TimeoutException;

/**
 * Default implementation of {@link WebResponseMapper} that converts handler return values into {@link WebResponse} objects.
 * <p>
 * This mapper is used internally to standardize responses from {@code @HandleWeb} methods or forwarded HTTP requests.
 * It maps return values based on their type, applying common HTTP status codes and payload formatting conventions.
 *
 * <h2>Mapping Rules</h2>
 * The logic follows these conventions:
 * <ul>
 *   <li>If the response is already a {@link WebResponse}, it is returned unchanged</li>
 *   <li>If the response is a known {@link Throwable}, a corresponding HTTP error code and message are assigned:
 *     <ul>
 *       <li>{@link WebBodyTooLargeException} → 413 Content Too Large</li>
 *       <li>{@link ValidationException} or other {@link DeserializationException} → 400 Bad Request</li>
 *       <li>{@link UnauthenticatedException} → 401 Unauthorized</li>
 *       <li>{@link UnauthorizedException} → 401 Unauthorized, or 403 Forbidden when
 *       {@link ApplicationProperties#WEB_FORBIDDEN_STATUS_PROPERTY} is enabled, which
 *       {@code fluxzero.defaults.version} 2026.12.10 and later do by default</li>
 *       <li>{@link NotFoundException} → 404 Not Found</li>
 *       <li>other {@link FunctionalException}s → 403 Forbidden</li>
 *       <li>{@link java.util.concurrent.TimeoutException} or Fluxzero's own {@code TimeoutException} → 503 Service Unavailable</li>
 *       <li>Any other {@code Throwable} → 500 Internal Server Error</li>
 *     </ul>
 *   </li>
 *   <li>If the response is {@code null}, the status is set to 204 No Content</li>
 *   <li>Otherwise, the response is treated as a normal payload with status 200 OK</li>
 * </ul>
 *
 * <p>Functional exception messages, including validation and application-defined authorization messages, are
 * intended for the caller and are preserved. Deserialization failures receive a fixed bad-request message;
 * their technical details and causes remain available on the original exception for internal diagnostics.
 *
 * <p>Automatically mapped responses are eligible for best-effort content negotiation against the request
 * {@code Accept} header before they are serialized. Explicit {@link WebResponse} instances and explicit
 * {@code Content-Type} response metadata are left unchanged.
 *
 * <p>In all cases, the provided {@link Metadata} is added to the resulting response.
 *
 * @see WebResponseMapper
 * @see WebResponse
 * @see HandleWeb
 */
public class DefaultWebResponseMapper implements WebResponseMapper {

    /**
     * Maps a raw handler return value and associated metadata into a {@link WebResponse}.
     *
     * @param response the return value (may be a {@link WebResponse}, a regular object, or a {@link Throwable})
     * @param metadata metadata to attach to the response
     * @return a mapped {@link WebResponse} object
     */
    @Override
    public WebResponse map(Object response, Metadata metadata) {
        if (response instanceof WebResponse r) {
            return stripHeadPayload(r);
        }
        boolean explicitContentType = WebResponse.getHeaders(metadata).containsKey("Content-Type");
        WebResponse.Builder builder = WebResponse.builder();
        if (response instanceof Throwable) {
            if (response instanceof WebBodyTooLargeException) {
                builder.status(413).payload("The request body is too large.");
            } else if (response instanceof DeserializationException) {
                builder.status(400).payload("The request could not be read. Please check its format.");
            } else if (response instanceof ValidationException) {
                builder.status(400).payload(((Exception) response).getMessage());
            } else if (response instanceof UnauthenticatedException) {
                builder.status(401).payload(((Exception) response).getMessage());
            } else if (response instanceof UnauthorizedException) {
                builder.status(ApplicationProperties.webForbiddenStatus() ? 403 : 401)
                        .payload(((Exception) response).getMessage());
            } else if (response instanceof NotFoundException) {
                builder.status(404).payload(((Exception) response).getMessage());
            } else if (response instanceof FunctionalException) {
                builder.status(403).payload(((Exception) response).getMessage());
            } else if (response instanceof TimeoutException
                       || response instanceof io.fluxzero.sdk.publishing.TimeoutException) {
                builder.status(503).payload("The request has timed out. Please try again later.");
            } else {
                builder.status(500).payload("An unexpected error occurred.");
            }
        } else {
            builder.status(response == null ? 204 : 200).payload(response);
        }
        WebResponse result = builder.build().addMetadata(metadata);
        result = explicitContentType ? result : WebResponseContentNegotiator.markNegotiable(result);
        return stripHeadPayload(result);
    }

    private WebResponse stripHeadPayload(WebResponse response) {
        DeserializingMessage request = DeserializingMessage.getCurrent();
        if (request == null || request.getMessageType() != MessageType.WEBREQUEST
            || !HttpRequestMethod.HEAD.equals(WebRequest.getMethod(request.getMetadata()))) {
            return response;
        }
        return response.withPayload(null);
    }
}
