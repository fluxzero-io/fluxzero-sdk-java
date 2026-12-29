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

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.HasMetadata;
import io.fluxzero.common.api.Metadata;
import io.fluxzero.common.api.SerializedMessage;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.exception.FluxzeroErrors;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.publishing.DispatchInterceptor;
import io.fluxzero.sdk.publishing.GatewayException;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.publishing.client.GatewayClient;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.With;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static io.fluxzero.common.MessageType.WEBRESPONSE;
import static io.fluxzero.sdk.web.HttpRequestMethod.HEAD;

/**
 * Specialized implementation of the {@link ResultGateway} interface for sending web response messages.
 * <p>
 * This class is responsible for handling responses to web requests, dispatching the result message to the specified
 * target using a {@link GatewayClient}.
 * <p>
 * The dispatch process utilizes the {@link DispatchInterceptor} and {@link WebResponseMapper} to modify or monitor
 * {@link WebResponse web responses} before they are sent.
 *
 * @see ResultGateway
 */
@AllArgsConstructor
public class WebResponseGateway extends AbstractNamespaced<ResultGateway> implements ResultGateway {

    public static final int MAX_RESPONSE_SIZE = 2 * 1024 * 1024;

    public WebResponseGateway(Client client, Serializer serializer, DispatchInterceptor dispatchInterceptor, WebResponseMapper webResponseMapper) {
        this.client = client;
        this.serializer = serializer;
        this.dispatchInterceptor = dispatchInterceptor;
        this.webResponseMapper = webResponseMapper;
    }

    @With
    private final Client client;
    private Guarantee defaultGuarantee = Guarantee.STORED;
    private final Serializer serializer;
    private final DispatchInterceptor dispatchInterceptor;
    private final WebResponseMapper webResponseMapper;

    @Getter(lazy = true)
    private final GatewayClient gatewayClient = client.getGatewayClient(WEBRESPONSE);

    @Override
    protected WebResponseGateway createForNamespace(String namespace) {
        return withClient(client.forNamespace(namespace));
    }

    @Override
    public CompletableFuture<Void> respond(Object payload, Metadata metadata, String target, Integer requestId,
                                           Guarantee guarantee) {
        CommitAttempt.beforeEffect();
        return respond(webResponseMapper.map(payload, metadata), target, requestId, guarantee);
    }

    private CompletableFuture<Void> respond(WebResponse rawResponse, String target, Integer requestId,
                                            Guarantee guarantee) {

        rawResponse = WebResponseContentNegotiator.negotiate(rawResponse);
        WebResponse response = (WebResponse) dispatchInterceptor.interceptDispatch(
                rawResponse, WEBRESPONSE, null, client.namespace());
        if (response == null) {
            return CompletableFuture.completedFuture(null);
        }
        Function<SerializedMessage, CompletableFuture<Void>> dispatcher = input -> {
            try {
                SerializedMessage serializedMessage =
                        dispatchInterceptor.modifySerializedMessage(input, response, WEBRESPONSE, null);
                if (serializedMessage != null) {
                    dispatchInterceptor.monitorDispatch(response, WEBRESPONSE, null, client.namespace(), false);
                    serializedMessage.setTarget(target);
                    serializedMessage.setRequestId(requestId);
                    return getGatewayClient().append(resolveGuarantee(guarantee), serializedMessage);
                }
                return CompletableFuture.completedFuture(null);
            } catch (Exception e) {
                throw new GatewayException(FluxzeroErrors.responseDispatchFailed(
                        response.getPayloadClass().getName(), target, requestId, e), e);
            }
        };
        return AsyncCompletionScope.register(sendResponse(response, dispatcher));
    }

    protected CompletableFuture<Void> sendResponse(WebResponse response,
                                                   Function<SerializedMessage, CompletableFuture<Void>> dispatcher) {
        if (isHeadRequest()) {
            Data<byte[]> emptyBody = new Data<>(new byte[0], null, 0, response.getContentType());
            SerializedMessage message = new SerializedMessage(emptyBody, response.getMetadata(),
                                                              response.getMessageId(),
                                                              response.getTimestamp().toEpochMilli());
            return dispatcher.apply(message);
        }
        if (response.getPayload() instanceof InputStream inputStream) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            boolean[] firstChunk = {true};
            long[] chunkIndex = {0L};
            try (OutputStreamCapturer capturer = new OutputStreamCapturer(MAX_RESPONSE_SIZE, (chunk, last) -> {
                Metadata metadata = response.getMetadata()
                        .with(HasMetadata.CHUNK_INDEX, Long.toString(chunkIndex[0]++))
                        .with(HasMetadata.FIRST_CHUNK, Boolean.toString(firstChunk[0]))
                        .with(HasMetadata.FINAL_CHUNK, last.toString());
                SerializedMessage message = new SerializedMessage(new Data<>(chunk, null, 0),
                                                                  metadata, response.getMessageId(),
                                                                  response.getTimestamp().toEpochMilli());
                firstChunk[0] = false;
                futures.add(dispatcher.apply(message));
            })) {
                try (inputStream) {
                    inputStream.transferTo(capturer);
                }
            } catch (Throwable e) {
                return CompletableFuture.failedFuture(e);
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        } else {
            return dispatcher.apply(response.serialize(serializer));
        }
    }

    private boolean isHeadRequest() {
        DeserializingMessage request = DeserializingMessage.getCurrent();
        return request != null && request.getMessageType() == io.fluxzero.common.MessageType.WEBREQUEST
               && HEAD.equals(WebRequest.getMethod(request.getMetadata()));
    }

    /** Configures the concrete application delivery default before first use; namespace copies inherit it. */
    public WebResponseGateway withDefaultGuarantee(Guarantee guarantee) {
        if (java.util.Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        return this;
    }

    private Guarantee resolveGuarantee(Guarantee guarantee) {
        return guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee;
    }
}
