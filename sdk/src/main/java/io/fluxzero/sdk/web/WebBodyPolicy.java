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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.internal.BinaryWire;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializationException;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

record WebBodyPolicy(BodyBinding binding, int maxBytes) {
    private static final byte[] EMPTY = new byte[0];
    private static final byte[] JSON_NULL = "null".getBytes(StandardCharsets.UTF_8);
    private static final WebBodyPolicy DEFAULT = new WebBodyPolicy(BodyBinding.DEFAULT, -1);
    private static final WebBodyPolicy STRICT = new WebBodyPolicy(BodyBinding.STRICT, -1);
    private static final WebBodyPolicy EXACT = new WebBodyPolicy(BodyBinding.EXACT, -1);

    static WebBodyPolicy forHandler(Executable method) {
        var policy = of(method);
        var routes = WebUtils.bodyAnnotations(method);
        if (routes.size() > 1) {
            boolean explicit = false, conflict = false;
            for (var route : routes) {
                var options = ReflectionUtils.getAnnotationAs(route, HandleWeb.class, Map.class).orElseThrow();
                var other = of(method, options);
                explicit |= other.maxBytes >= 0
                            || options.get("bodyBinding") instanceof BodyBinding mode && mode != BodyBinding.DEFAULT;
                conflict |= !policy.equals(other);
            }
            if (explicit && conflict) {
                throw new IllegalArgumentException("Use separate methods for different body bindings or limits on " + method);
            }
        }
        return policy;
    }

    static WebBodyPolicy of(Executable method) {
        return of(method, ReflectionUtils.getAnnotationAs(method, HandleWeb.class, Map.class).orElse(Map.of()));
    }

    private static WebBodyPolicy of(Executable method, Map<?, ?> options) {
        var binding = BodyBinding.of(options);
        int limit = options.get("maxBodyBytes") instanceof Number n ? n.intValue() : -1;
        if (limit < -1) {
            throw new IllegalArgumentException("Invalid maxBodyBytes on " + method);
        }
        return limit >= 0 ? new WebBodyPolicy(binding, limit) : switch (binding) {
            case DEFAULT -> DEFAULT;
            case STRICT -> STRICT;
            case EXACT -> EXACT;
        };
    }

    boolean requiresInput() {
        return binding == BodyBinding.EXACT || maxBytes >= 0;
    }

    record Input(HasMessage message, byte[] bytes, int offset, int length, boolean envelope) {
        Input(HasMessage message, byte[] bytes, boolean envelope) {
            this(message, bytes, 0, bytes.length, envelope);
        }

        Object bindExact(Type type) {
            return ExactJsonBinding.bind(bytes, offset, length, type, envelope);
        }
    }

    Object checkedRequest(DeserializingMessage message) {
        if (message instanceof ChunkedDeserializingMessage chunks) {
            checkLength(chunks.getPayloadSize());
        } else if (message instanceof DefaultSocketSession.RequestMessage wrapped) {
            checkLength(wrapped.frame.length);
        } else if (message.getSerializedObjectIfPresent().isPresent()) {
            var data = message.getSerializedObject().getData();
            if (!isAbsentBody(data) && tooLarge(data, maxBytes)) {
                throw new WebBodyTooLargeException(maxBytes);
            }
        } else {
            Object body = message.getPayload();
            if (body instanceof InputStream stream) {
                return new WebRequest(new ByteArrayInputStream(readStream(message, stream)), message.getMetadata(),
                                      message.getMessageId(), message.getTimestamp());
            }
            if (body instanceof String text) {
                checkLength(text.length());
                checkLength(BinaryWire.utf8Length(text));
            } else if (body != null) {
                checked(message, body instanceof byte[] bytes ? bytes : null);
            }
        }
        return message.toMessage();
    }

    Input read(HasMessage message) {
        if (binding == BodyBinding.EXACT && maxBytes < 0) {
            ExactJsonBinding.requireJson(message);
        }
        var input = readInput(message);
        if (binding == BodyBinding.EXACT && maxBytes >= 0) {
            ExactJsonBinding.requireJson(message);
        }
        return input;
    }

    private Input readInput(HasMessage message) {
        boolean exact = binding == BodyBinding.EXACT;
        if (message instanceof ChunkedDeserializingMessage chunks) {
            if (maxBytes >= 0) {
                checkLength(chunks.getPayloadSize());
            }
            return new Input(message, chunks.getAggregatedPayloadBytes(), false);
        }
        if (message instanceof DeserializingMessage wire && wire.getSerializedObjectIfPresent().isPresent()) {
            var request = wire instanceof DefaultSocketSession.RequestMessage wrapped ? wrapped : null;
            var data = wire.getSerializedObject().getData();
            if (request != null) {
                checkLength(request.frame.length);
                return new Input(message, exact ? request.frame : data.getValue(), true);
            }
            if (maxBytes >= 0 && isAbsentBody(data)) {
                return new Input(message, EMPTY, false);
            }
            var view = data.byteArrayView();
            if (view != null) {
                checkLength(view.length());
                return new Input(message, view.array(), view.offset(), view.length(), false);
            }
            return checked(message, data.getValue());
        }
        Object body = message.getPayload();
        if (body == null && !exact) {
            return new Input(message, EMPTY, false);
        }
        if (body instanceof InputStream stream) {
            var bytes = readStream(message, stream);
            if (!exact) {
                message = message instanceof DeserializingMessage wire
                        ? wire.withPayload(bytes) : message.toMessage().withPayload(bytes);
            }
            return new Input(message, bytes, false);
        }
        if (body instanceof String text) {
            checkLength(text.length());
            return checked(message, text.getBytes(StandardCharsets.UTF_8));
        }
        return checked(message, body instanceof byte[] bytes ? bytes : null);
    }

    private Input checked(HasMessage message, byte[] bytes) {
        if (bytes == null) {
            throw new DeserializationException("Expected original request bytes or JSON text");
        }
        checkLength(bytes.length);
        return new Input(message, bytes, false);
    }

    private byte[] readStream(HasMessage message, InputStream stream) {
        if (maxBytes < 0 || !(message instanceof DeserializingMessage wire)) {
            return readStream(stream);
        }
        return wire.computeContextIfAbsent(BufferedStream.class, ignored -> new BufferedStream()).read(stream, this);
    }

    private static final class BufferedStream {
        private InputStream source;
        private byte[] bytes;
        private RuntimeException failure;

        synchronized byte[] read(InputStream stream, WebBodyPolicy policy) {
            if (source != stream) {
                source = stream;
                try {
                    bytes = policy.readStream(stream);
                    failure = null;
                } catch (RuntimeException e) {
                    failure = e;
                }
            }
            if (failure != null) {
                throw failure;
            }
            policy.checkLength(bytes.length);
            return bytes;
        }
    }

    private byte[] readStream(InputStream stream) {
        try {
            var bytes = maxBytes < 0 ? stream.readAllBytes() : stream.readNBytes(maxBytes);
            if (bytes.length == maxBytes && stream.read() != -1) {
                throw new WebBodyTooLargeException(maxBytes);
            }
            return bytes;
        } catch (IOException e) {
            throw new DeserializationException("Could not read web request body", e);
        }
    }

    private static boolean isAbsentBody(Data<byte[]> data) {
        // The SDK serializes an absent payload as Void. An explicit JSON null still counts as four bytes.
        if (!Void.class.getName().equals(data.getType()) || !WebUtils.isJsonContentType(data.getFormat())) {
            return false;
        }
        var view = data.byteArrayView();
        return view == null ? Arrays.equals(data.getValue(), JSON_NULL)
                : Arrays.equals(view.array(), view.offset(), view.offset() + view.length(), JSON_NULL, 0, JSON_NULL.length);
    }

    static boolean tooLarge(Data<byte[]> data, int maxBytes) {
        var view = data.byteArrayView();
        if (view != null) {
            return view.length() > maxBytes;
        }
        byte[] value = data.getValue();
        return value != null && value.length > maxBytes;
    }

    private void checkLength(long length) {
        if (maxBytes >= 0 && length > maxBytes) {
            throw new WebBodyTooLargeException(maxBytes);
        }
    }
}
