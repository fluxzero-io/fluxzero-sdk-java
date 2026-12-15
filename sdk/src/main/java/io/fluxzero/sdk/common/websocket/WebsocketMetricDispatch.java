/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.api.JsonType;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.Request;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.modeling.Graph;

/**
 * Identifies a queued request's own metric at the first dispatch interceptor. Neither the metric type nor
 * the public request and session IDs distinguish it from a message published by an application.
 * @hidden
 */
public final class WebsocketMetricDispatch {
    private static final ThreadLocal<WebsocketMetricDispatch> pending = new ThreadLocal<>();

    private final Request request;
    private final Metadata metadata;
    private Object metric;

    private WebsocketMetricDispatch(Request request, Metadata metadata) {
        this.request = request;
        this.metadata = metadata;
    }

    static void publish(AbstractWebsocketClient client, Request request, Metadata metadata) {
        if (!Graph.isApplying()) {
            client.tryPublishMetrics(request, metadata);
            return;
        }
        var previous = pending.get();
        pending.set(new WebsocketMetricDispatch(request, metadata));
        try {
            client.tryPublishMetrics(request, metadata);
        } finally {
            if (previous == null) {
                pending.remove();
            } else {
                pending.set(previous);
            }
        }
    }

    // Only the original request through the protected hook may supply the (possibly redacted) metric.
    static void prepare(JsonType source, Metadata metadata, Object metric) {
        if (source instanceof Request && Graph.isApplying()) {
            var dispatch = pending.get();
            if (dispatch != null && dispatch.request == source && dispatch.metadata == metadata) {
                dispatch.metric = metric;
            }
        }
    }

    /** Consume the exact dispatch before an application interceptor or local handler can republish it. */
    public static boolean claim(Message message) {
        var dispatch = pending.get();
        if (dispatch == null || dispatch.metric == null || dispatch.metric != message.getPayload()
            || dispatch.metadata != message.getMetadata()) {
            return false;
        }
        pending.remove();
        return true;
    }
}
