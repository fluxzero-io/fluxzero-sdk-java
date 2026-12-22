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

package io.fluxzero.sdk.test;

import io.fluxzero.common.MessageType;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.tracking.ConsumerFilter;
import io.fluxzero.common.handling.Handler;
import io.fluxzero.common.handling.HandlerInvoker;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.web.WebRequest;

import java.io.InputStream;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Lets a handler of a request to an external URL, typically an HTTP stub, receive the body as it is sent.
 * <p>
 * In production, the proxy or native client sends the serialized payload. The external service never sees the Java
 * type of the payload, nor the requirements declared on that type, such as {@code @RequiresAnyRole}. Without this view,
 * a stub in a fixture would get the Java object itself, and with it the authorization of the sending application.
 * <p>
 * The handler sees the body as an application endpoint behind the proxy would: without a type, as a JSON tree when the
 * request's {@code Content-Type} is {@code application/json} and as bytes otherwise. Typed body parameters are read
 * from that JSON. Body conversion preserves the metadata and headers as dispatched, and leaves the published message
 * used by {@code expectWebRequests} intact. An external URL can use any scheme, including {@code ws://}. Requests to
 * application routes (paths) and bodies that are already bytes, text or a stream are left untouched.
 */
final class ExternalWebRequests {

    private ExternalWebRequests() {
    }

    /**
     * Wraps a handler so that it is matched and invoked with the sent form of an external web request.
     */
    static Handler<DeserializingMessage> deliverAsSent(Handler<DeserializingMessage> handler) {
        return new Handler.DelegatingHandler<>(handler) {
            @Override
            public ConsumerFilter getConsumerFilter() {
                return delegate.getConsumerFilter();
            }

            @Override
            public Optional<HandlerInvoker> getInvoker(DeserializingMessage message) {
                return Optional.ofNullable(getInvokerOrNull(message));
            }

            @Override
            public HandlerInvoker getInvokerOrNull(DeserializingMessage message) {
                DeserializingMessage sent = asSent(message);
                if (sent == message) {
                    return delegate.getInvokerOrNull(message);
                }
                HandlerInvoker invoker = delegate.getInvokerOrNull(sent);
                return invoker == null ? null : new HandlerInvoker.DelegatingHandlerInvoker(invoker) {
                    @Override
                    public Object invoke(BiFunction<Object, Object, Object> combiner) {
                        return sent.apply(m -> invoker.invoke(combiner));
                    }
                };
            }
        };
    }

    static DeserializingMessage asSent(DeserializingMessage message) {
        if (message.getMessageType() != MessageType.WEBREQUEST
            || !isAbsoluteUrl(message.getMetadataValue(WebRequest.urlKey))) {
            return message;
        }
        Class<?> payloadClass;
        try {
            payloadClass = message.getPayloadClass();
        } catch (RuntimeException unknownType) {
            return message; // leave the existing handling, including its failure, unchanged
        }
        if (payloadClass == null || payloadClass == Void.class || payloadClass == byte[].class
            || payloadClass == String.class || InputStream.class.isAssignableFrom(payloadClass)) {
            return message;
        }
        // Copies of a message share its context, so the cached conversion is only reused for this instance
        Sent sent = message.computeContextIfAbsent(Sent.class, m -> new Sent(m, convert(m)));
        return sent.source() == message ? sent.message() : convert(message);
    }

    /*
        The body is what the proxy sends: the payload as the application serialized it. The data is shaped as the
        proxy publishes a received request: raw bytes without a type, in the format of the request's content type.
     */
    private static DeserializingMessage convert(DeserializingMessage message) {
        byte[] body = message.getSerializedObject().getData().getValue();
        String format = WebRequest.getHeader(message.getMetadata(), "Content-Type")
                .orElse("application/octet-stream");
        return message.withData(new Data<>(body, null, 0, format));
    }

    static boolean isHttpUrl(String url) {
        return url != null && (url.regionMatches(true, 0, "http://", 0, 7)
                               || url.regionMatches(true, 0, "https://", 0, 8));
    }

    /*
        An RFC 3986 scheme followed by "://": a letter, then letters, digits, '+', '-' or '.'.
     */
    static boolean isAbsoluteUrl(String url) {
        if (url == null || url.isEmpty() || !isAsciiLetter(url.charAt(0))) {
            return false;
        }
        for (int i = 1; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == ':') {
                return url.startsWith("//", i + 1);
            }
            if (!isAsciiLetter(c) && !(c >= '0' && c <= '9') && c != '+' && c != '-' && c != '.') {
                return false;
            }
        }
        return false;
    }

    private static boolean isAsciiLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private record Sent(DeserializingMessage source, DeserializingMessage message) {
    }
}
