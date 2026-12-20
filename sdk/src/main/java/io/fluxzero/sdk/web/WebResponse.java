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
 *
 */

package io.fluxzero.sdk.web;

import com.fasterxml.jackson.databind.JsonNode;
import io.fluxzero.common.LazyInputStream;
import io.fluxzero.common.ThrowingSupplier;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.serialization.compression.CompressionAlgorithm;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.tracking.handling.ResponseMapper;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.NonNull;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.ToString;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.experimental.FieldDefaults;

import java.beans.ConstructorProperties;
import java.beans.Transient;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.net.HttpCookie;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.fluxzero.common.ObjectUtils.asSupplier;
import static io.fluxzero.common.api.Data.JSON_FORMAT;
import static io.fluxzero.sdk.web.WebUtils.asHeaderMap;
import static java.util.stream.Collectors.toList;

/**
 * Represents a response to a {@link WebRequest} in the Fluxzero Runtime.
 * <p>
 * {@code WebResponse} extends {@link Message} and includes:
 * </p>
 * <ul>
 *   <li>{@code status} – HTTP status code (e.g. 200, 404)</li>
 *   <li>{@code headers} – HTTP headers</li>
 *   <li>{@code cookies} – parsed from {@code Set-Cookie}</li>
 *   <li>{@code contentType} – inferred from headers</li>
 * </ul>
 *
 * <p>
 * The response payload may be encoded and compressed (e.g. gzip) based on metadata.
 * It supports transformation, enrichment, and construction via a {@code Builder}.
 * Serialized GZIP responses received through the SDK request/response gateway are decompressed before payload
 * deserialization. Their Content-Encoding header is removed and any Content-Length reflects the decoded bytes.
 * Empty bodies retain their representation headers, as required for responses such as HEAD and 304.
 * An empty HTTP body does not require a serialized Java type, even when its content type is JSON.
 * </p>
 *
 * @see WebRequest
 * @see ResponseMapper
 * @see WebResponseMapper
 */
@Value
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
public class WebResponse extends Message {
    public static final String headersKey = WebRequest.headersKey, statusKey = "status";
    
    private static final List<String> gzipEncoding = List.of("gzip");

    @NonNull
    Map<String, List<String>> headers;
    Integer status;

    @Getter(lazy = true, value = AccessLevel.PRIVATE)
    Object decodedPayload = decodePayload();

    private WebResponse(Builder builder) {
        super(builder.payload(), asMetadata(builder.status(), builder.headers()));
        this.status = builder.status();
        this.headers = builder.headers();
    }

    @SuppressWarnings("unchecked")
    @ConstructorProperties({"payload", "metadata", "messageId", "timestamp"})
    WebResponse(Object payload, Metadata metadata, String messageId, Instant timestamp) {
        super(payload, metadata, messageId, timestamp);
        this.headers = Optional.ofNullable(metadata.get(headersKey, Map.class))
                .map(map -> asHeaderMap(map)).orElseGet(WebUtils::emptyHeaderMap);
        this.status = Optional.ofNullable(metadata.get(statusKey)).map(Integer::valueOf).orElse(null);
    }

    /**
     * Constructs a new WebResponse instance using the provided Message object.
     *
     * @param m the {@code Message} object from which the payload, metadata, message ID, and timestamp are extracted to
     *          initialize the WebResponse.
     */
    public WebResponse(Message m) {
        this(m.getPayload(), m.getMetadata(), m.getMessageId(), m.getTimestamp());
    }

    /**
     * Creates a 200 OK response with the supplied payload and single-valued headers.
     */
    public static WebResponse ok(Object payload, Map<String, String> headers) {
        return builder().status(200).singleValuedHeaders(headers).payload(payload).build();
    }

    /**
     * Creates a 200 OK response whose body stream is opened lazily through the supplier, with the supplied
     * headers.
     */
    public static WebResponse ok(ThrowingSupplier<? extends InputStream> inputStreamSupplier,
                                 Map<String, String> headers) {
        return ok(new LazyInputStream(asSupplier(inputStreamSupplier::get)), headers);
    }

    /**
     * Creates a 206 Partial Content response with a lazily opened body stream. The caller supplies range headers
     * and the stream for the requested range.
     */
    public static WebResponse partial(ThrowingSupplier<? extends InputStream> inputStreamSupplier,
                                      Map<String, String> headers) {
        return builder().status(206).singleValuedHeaders(headers)
                .payload(new LazyInputStream(asSupplier(inputStreamSupplier::get))).build();
    }

    /**
     * Creates a bodyless 304 Not Modified response with the supplied headers.
     */
    public static WebResponse notModified(Map<String, String> headers) {
        return builder().status(304).singleValuedHeaders(headers).build();
    }

    /**
     * Creates a 404 Not Found response containing the supplied reason as its payload.
     */
    public static WebResponse notFound(String reason) {
        return builder().status(404).payload(reason).build();
    }

    /**
     * Serializes the response using the content type if applicable. An object payload with a JSON content type, such
     * as {@code application/json; charset=utf-8} or {@code application/problem+json}, is serialized as JSON; the
     * {@code Content-Type} header is sent as given. A Graph payload is sent as its composed JSON document, not as a
     * reconstructible Graph implementation. Content filtering must precede serialization.
     */
    @Override
    public SerializedMessage serialize(Serializer serializer) {
        SerializedMessage result = headers.getOrDefault("Content-Type", List.of()).stream().findFirst().map(
                        contentType -> new SerializedMessage(serializer.serialize(
                                getEncodedPayload(), WebUtils.serializationFormat(getEncodedPayload(), contentType)),
                                getMetadata(),
                                                        getMessageId(), getTimestamp().toEpochMilli()))
                .orElseGet(() -> super.serialize(serializer));
        if (getEncodedPayload() instanceof Graph<?> graph
            && JSON_FORMAT.equals(result.getData().getFormat())
            && graph.getClass().getName().equals(result.getData().getType())) {
            // Graph serialization already produced the complete JSON. Correct only its envelope, without composing
            // or copying it again. Preserve serializers that supply their own response type or non-JSON format.
            return result.withData(result.getData().withType(JsonNode.class.getName()).withRevision(0));
        }
        return result;
    }

    /**
     * Constructs a Metadata object containing the provided status code and headers.
     *
     * @param statusCode the HTTP status code to be included in the metadata
     * @param headers    a map of HTTP headers where each key is a header name and the corresponding value is a list of
     *                   header values
     * @return a Metadata object containing the status code and headers
     */
    public static Metadata asMetadata(int statusCode, Map<String, List<String>> headers) {
        Metadata metadata = Metadata.of(statusKey, statusCode);
        return headers == null || headers.isEmpty() ? metadata : metadata.with(headersKey, headers);
    }

    @Override
    public WebResponse withMetadata(Metadata metadata) {
        return new WebResponse(super.withMetadata(metadata));
    }

    @Override
    public WebResponse addMetadata(Metadata metadata) {
        return (WebResponse) super.addMetadata(metadata);
    }

    @Override
    public WebResponse addMetadata(String key, Object value) {
        return (WebResponse) super.addMetadata(key, value);
    }

    @Override
    public WebResponse addMetadata(Object... keyValues) {
        return (WebResponse) super.addMetadata(keyValues);
    }

    @Override
    public WebResponse addMetadata(Map<String, ?> values) {
        return (WebResponse) super.addMetadata(values);
    }

    @Override
    public WebResponse addUser(User user) {
        return (WebResponse) super.addUser(user);
    }

    @Override
    public WebResponse withPayload(Object payload) {
        if (payload == getPayload()) {
            return this;
        }
        return toBuilder().payload(payload).build();
    }

    @Override
    public WebResponse withMessageId(String messageId) {
        return new WebResponse(super.withMessageId(messageId));
    }

    @Override
    public WebResponse withTimestamp(Instant timestamp) {
        return new WebResponse(super.withTimestamp(timestamp));
    }

    /**
     * Converts this WebResponse instance into a builder, which can be used to create a modified copy of the instance.
     *
     * @return a new {@code WebResponse.Builder} initialized with the properties of the current WebResponse instance.
     */
    public WebResponse.Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * Creates a new {@link WebResponse.Builder} instance for constructing {@link WebResponse} objects.
     *
     * @return a new instance of the {@link WebResponse.Builder}.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Retrieves a case-insensitive map of headers from the provided Metadata object.
     *
     * @param metadata the Metadata object from which headers should be extracted
     * @return a map of headers where the keys are header names and the values are lists of header values; if no headers
     * are found, returns an empty case-insensitive map
     */
    public static Map<String, List<String>> getHeaders(Metadata metadata) {
        return WebUtils.getHeaders(metadata);
    }

    /**
     * Retrieves the status code from the provided metadata.
     *
     * @param metadata the metadata containing information associated with the response
     * @return the status code as an Integer if present; otherwise, null
     */
    public static Integer getStatusCode(Metadata metadata) {
        return Optional.ofNullable(metadata.get(statusKey)).map(Integer::valueOf).orElse(null);
    }

    /**
     * Retrieves the decoded payload from the response and casts it to the specified type.
     *
     * @param <R> The type to which the payload will be cast.
     * @return The decoded payload of the response, cast to the specified type.
     */
    @SuppressWarnings("unchecked")
    @Override
    public <R> R getPayload() {
        return (R) getDecodedPayload();
    }

    /**
     * Retrieves the payload and converts it to the specified type.
     * Gzip-encoded streams are decoded when converted to a body value; consuming a stream remains a one-shot operation.
     * Requesting the stream itself (or {@code Object}) does not consume or decode it, and its owner remains responsible
     * for closing it.
     * Streamed responses received through the request gateway have a byte-array payload, including when their
     * content type is JSON. Use this method to convert those bytes to a desired body type.
     *
     * @param <R>  the desired type of the returned payload
     * @param type the target type to which the payload should be converted
     * @return the payload converted to the specified type R
     */
    @Override
    public <R> R getPayloadAs(Type type) {
        Object payload = getPayload();
        if (payload instanceof InputStream && !(type instanceof Class<?> c && c.isInstance(payload))
            && Objects.equals(getHeaders("Content-Encoding"), gzipEncoding)) {
            byte[] encoded = WebUtils.convertPayload(payload, byte[].class, getContentType());
            payload = CompressionAlgorithm.GZIP.decompress(encoded);
        }
        return WebUtils.convertPayload(payload, type, getContentType());
    }

    /**
     * Retrieves the list of header values associated with the given header name. If no headers are found for the
     * provided name, an empty list is returned.
     *
     * @param name the name of the header to retrieve
     * @return a list of header values associated with the specified name, or an empty list if none are found
     */
    public List<String> getHeaders(String name) {
        return headers.getOrDefault(name, Collections.emptyList());
    }

    /**
     * Retains only the specified headers from the current WebResponse. Any headers not listed in the provided header
     * names will be removed.
     *
     * @param headerNames the names of headers to be retained in the WebResponse
     * @return a new WebResponse instance containing only the specified headers
     */
    public WebResponse retainHeaders(String... headerNames) {
        var filtered = WebUtils.asHeaderMap(headers);
        filtered.keySet().retainAll(Arrays.asList(headerNames));
        return toBuilder().clearHeaders().headers(filtered).build();
    }

    /**
     * Retrieves the value of the first occurrence of the specified header name.
     *
     * @param name the name of the HTTP header to retrieve
     * @return the first value associated with the specified header name, or null if the header is not present
     */
    public String getHeader(String name) {
        return getHeaders(name).stream().findFirst().orElse(null);
    }

    /**
     * Reads the server's minimum delay from a single {@code Retry-After} header, independently of retry settings.
     * Pass the response receipt time as {@code now} to evaluate HTTP dates. Delay seconds are returned as given,
     * capped at {@link Long#MAX_VALUE} seconds. Check your time budget before adding the delay to an instant.
     *
     * @return an empty optional for a missing, repeated or malformed value, or a nonnegative delay
     *         (zero for an expired date or an explicit zero)
     */
    public Optional<Duration> retryAfter(@NonNull Instant now) {
        return RetryAfter.delay(this, () -> now);
    }

    /**
     * Retrieves a list of cookies from the response's "Set-Cookie" headers. The cookies are parsed from the headers
     * using the {@code WebUtils.parseResponseCookieHeader} method.
     *
     * @return a list of {@code HttpCookie} objects parsed from the "Set-Cookie" headers; an empty list if there are no
     * cookies or the headers are absent
     */
    @Transient
    public List<HttpCookie> getCookies() {
        return WebUtils.parseResponseCookieHeader(getHeaders("Set-Cookie"));
    }

    /**
     * Retrieves the value of the "Content-Type" header from the HTTP response. If the header is not present, returns
     * null.
     *
     * @return the value of the "Content-Type" header, or null if the header is absent
     */
    public String getContentType() {
        return getHeader("Content-Type");
    }

    /**
     * Returns all HTTP headers associated with the current response.
     */
    public @NonNull Map<String, List<String>> getHeaders() {
        return headers;
    }

    /**
     * Returns the HTTP status code associated with the current response.
     */
    public Integer getStatus() {
        return status;
    }

    Object getEncodedPayload() {
        return super.getPayload();
    }

    @SneakyThrows
    Object decodePayload() {
        Object result = getEncodedPayload();
        if (result instanceof byte[] bytes && bytes.length > 0
            && Objects.equals(getHeaders("Content-Encoding"), gzipEncoding)) {
            return CompressionAlgorithm.GZIP.decompress(bytes);
        }
        return result;
    }

    /**
     * Fluent builder for {@link WebResponse}. Use {@link #builder()} to start building.
     */
    @Data
    @NoArgsConstructor
    @Accessors(fluent = true, chain = true)
    @FieldDefaults(level = AccessLevel.PRIVATE)
    public static class Builder {
        final Map<String, List<String>> headers = WebUtils.emptyHeaderMap();
        @Setter(AccessLevel.NONE)
        List<HttpCookie> cookies = new ArrayList<>();
        Object payload;
        Integer status;

        protected Builder(WebResponse response) {
            payload(response.getEncodedPayload());
            status(response.getStatus());
            headers(response.getHeaders());
        }

        /**
         * Sets the payload and returns this builder. If no content type is set, strings default to {@code
         * text/plain}, and byte arrays or streams to {@code application/octet-stream}.
         */
        public Builder payload(Object payload) {
            this.payload = payload;
            if (!headers().containsKey("Content-Type")) {
                if (payload instanceof String) {
                    return contentType("text/plain");
                }
                if (payload instanceof byte[] || payload instanceof InputStream) {
                    return contentType("application/octet-stream");
                }
            }
            return this;
        }

        /**
         * Appends each non-null single-valued header and returns this builder.
         */
        public Builder singleValuedHeaders(Map<String, String> headers) {
            headers.forEach(this::header);
            return this;
        }

        /**
         * Replaces header values for the supplied keys, retaining other headers, and returns this builder.
         */
        public Builder headers(Map<String, List<String>> headers) {
            this.headers.putAll(headers);
            return this;
        }

        /**
         * Appends the supplied values to the header and returns this builder.
         */
        public Builder header(String key, Collection<String> values) {
            headers.computeIfAbsent(key, k -> new ArrayList<>()).addAll(values);
            return this;
        }

        /**
         * Appends a header value and returns this builder; a null value is ignored.
         */
        public Builder header(String key, String value) {
            return value == null ? this : header(key, List.of(value));
        }

        /**
         * Removes all values for the header and returns this builder.
         */
        public Builder clearHeader(String key) {
            headers.computeIfPresent(key, (k, v) -> null);
            return this;
        }

        /**
         * Removes all currently stored headers and returns this builder. Cookies retained separately by the
         * builder are still emitted when headers are assembled.
         */
        public Builder clearHeaders() {
            headers.clear();
            return this;
        }

        /**
         * Adds a response cookie and returns this builder.
         */
        public Builder cookie(HttpCookie cookie) {
            cookies.add(cookie);
            return this;
        }

        /**
         * Sets the single {@code Content-Type}, replacing any inferred or previously configured value.
         * A null value leaves the current header unchanged.
         */
        public Builder contentType(String contentType) {
            return contentType == null ? this : clearHeader("Content-Type").header("Content-Type", contentType);
        }

        /**
         * Returns the builder's mutable header map, first replacing {@code Set-Cookie} values with any cookies
         * registered on the builder.
         */
        public Map<String, List<String>> headers() {
            if (!cookies.isEmpty()) {
                clearHeader("Set-Cookie").header(
                        "Set-Cookie", cookies.stream().map(WebUtils::toResponseHeaderString).collect(toList()));
            }
            return headers;
        }

        /**
         * Returns the configured status, defaulting to 204 for a null payload and 200 otherwise.
         */
        public Integer status() {
            return status == null ? (payload == null ? 204 : 200) : status;
        }

        /**
         * Builds a response using the builder's payload, resolved status, metadata, and headers.
         */
        public WebResponse build() {
            return new WebResponse(this);
        }
    }
}
