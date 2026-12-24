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
 */

package io.fluxzero.sdk.web;

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.DeserializingObject;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;

/**
 * The JSON body of a received HTTP request as the caller sent it. The message serializer reads
 * {@code application/json} as a tree first, which loses whitespace, number notation and duplicate keys.
 *
 * @hidden
 */
public final class ReceivedJsonBody {
    private final Data<byte[]> data;

    private ReceivedJsonBody(Data<byte[]> data) {
        this.data = data;
    }

    /**
     * Returns the body as text, bytes or a stream, or uses the regular payload conversion for any other type.
     */
    @SuppressWarnings("unchecked")
    public static <R> R getPayloadAs(DeserializingObject<byte[], SerializedMessage> request, Type type) {
        if (!WebPayloadParameterResolver.isRaw(type) || !isHttpJson(request.getSerializedObject())) {
            return request.getPayloadAs(type);
        }
        if (isTextOrBinary(request.getSerializedObject().getData())) {
            // The sender supplied the body as a String or byte[], which the serializer wrapped in a JSON string.
            return WebUtils.convertPayload(request.getPayload(), type, Data.JSON_FORMAT);
        }
        var body = of(request.getSerializedObject());
        return body == null ? request.getPayloadAs(type) : (R) body.as(type);
    }

    /**
     * Returns the received JSON, or {@code null} if there is none or if the decoded payload itself is the body.
     */
    public static ReceivedJsonBody of(SerializedMessage request) {
        if (!isHttpJson(request)) {
            return null;
        }
        var data = request.getData();
        boolean absent = data.byteArrayView() == null && data.getValue() == null || Void.class.getName().equals(data.getType());
        return absent || isTextOrBinary(data) ? null : new ReceivedJsonBody(data);
    }

    /** Returns the body, or {@code null} if the request has an empty body. */
    Object as(Type type) {
        if (isEmpty()) {
            return null;
        }
        if (type == byte[].class) {
            return data.getValue();
        }
        var view = data.byteArrayView();
        byte[] bytes = view == null ? data.getValue() : view.array();
        int offset = view == null ? 0 : view.offset();
        int length = view == null ? bytes.length : view.length();
        return type == String.class ? new String(bytes, offset, length, StandardCharsets.UTF_8)
                : new ByteArrayInputStream(bytes, offset, length);
    }

    private boolean isEmpty() {
        var view = data.byteArrayView();
        return (view == null ? data.getValue().length : view.length()) == 0;
    }

    private static boolean isHttpJson(SerializedMessage request) {
        return Data.JSON_FORMAT.equals(request.getData().getFormat())
               && !HttpRequestMethod.isWebsocket(request.getMetadataValue(WebRequest.methodKey));
    }

    private static boolean isTextOrBinary(Data<byte[]> data) {
        Class<?> type = data.getType() == null ? null : ReflectionUtils.classForName(data.getType(), null);
        return type == String.class || type == byte[].class;
    }
}
