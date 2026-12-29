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

package io.fluxzero.sdk.persisting.keyvalue;

import io.fluxzero.common.Guarantee;
import io.fluxzero.common.api.Data;
import io.fluxzero.sdk.common.AbstractNamespaced;
import io.fluxzero.sdk.common.AsyncCompletionScope;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.ApplyReads;
import io.fluxzero.sdk.modeling.CommitAttempt;
import io.fluxzero.sdk.persisting.keyvalue.client.KeyValueClient;
import lombok.Getter;

import java.util.concurrent.CompletableFuture;

/**
 * The default implementation of the {@link KeyValueStore} interface that provides operations for storing, retrieving,
 * and deleting key-value pairs using a {@link KeyValueClient} and a {@link Serializer}. This class handles
 * serialization and deserialization of values and ensures that operations conform to the guarantees provided by the
 * client.
 */
public class DefaultKeyValueStore extends AbstractNamespaced<KeyValueStore> implements KeyValueStore {

    private final Client client;
    private final Serializer serializer;
    private Guarantee defaultGuarantee = Guarantee.STORED;

    @Getter(lazy = true)
    private final KeyValueClient keyValueClient = client.getKeyValueClient();

    public DefaultKeyValueStore(Client client, Serializer serializer) {
        this.client = client;
        this.serializer = serializer;
    }

    @Override
    protected KeyValueStore createForNamespace(String namespace) {
        Client namespacedClient = client.forNamespace(namespace);
        return namespacedClient == client ? this : new DefaultKeyValueStore(namespacedClient, serializer).withDefaultGuarantee(defaultGuarantee);
    }

    /** Resolves the application-relative namespace before emitting managed references. */
    public String protectedNamespace(String namespace) {
        return io.fluxzero.sdk.common.ClientUtils.protectedNamespace(client.forNamespace(namespace));
    }

    /** Uses the destination peer's namespace rules for managed references. */
    public boolean sameProtectedNamespace(String existing, String target, boolean allowNegotiation) {
        String owner = protectedNamespace(existing);
        String destination = protectedNamespace(target);
        return owner.equals(destination) || allowNegotiation && client.forNamespace(target).getEventStoreClient()
                .sameProtectedNamespaceForWrite(owner, destination);
    }

    /** Check the Model destination before creating event copies that could never be submitted. */
    public void checkProtectedModelWrite(String ownerNamespace, String modelNamespace) {
        var events = client.forNamespace(modelNamespace).getEventStoreClient();
        if (events.sameProtectedNamespaceForWrite(protectedNamespace(ownerNamespace), protectedNamespace(modelNamespace))
            && !events.supportsProtectedValueErasure()) {
            throw new UnsupportedOperationException("Cannot commit managed protected values without event store support");
        }
    }

    /** Stores a new message-owned value with a durable acknowledgement before dispatch. */
    public CompletableFuture<Void> storeProtected(String messageId, String key, Object value) {
        return AsyncCompletionScope.register(AsyncCompletionScope.takeOwnership(
                () -> getKeyValueClient().putProtectedValue(messageId, key, serializer.serialize(value))));
    }

    @Override
    public CompletableFuture<Void> store(String key, Object value, Guarantee guarantee) {
        CommitAttempt.beforeEffect();
        try {
            return AsyncCompletionScope.register(AsyncCompletionScope.takeOwnership(() -> getKeyValueClient().putValue(key, serializer.serialize(value),
                    guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee)).exceptionally(failure -> {
                        throw new KeyValueStoreException(String.format("Could not store a value for key %s", key), failure);
                    }));
        } catch (Exception e) {
            throw new KeyValueStoreException(String.format("Could not store a value for key %s", key), e);
        }
    }

    @Override
    public CompletableFuture<Boolean> storeIfAbsent(String key, Object value) {
        ApplyReads.noteOther();
        CommitAttempt.beforeEffect();
        try {
            return AsyncCompletionScope.register(AsyncCompletionScope.takeOwnership(() -> getKeyValueClient().putValueIfAbsent(key, serializer.serialize(value)))
                    .exceptionally(failure -> {
                        throw new KeyValueStoreException(String.format("Could not store a value for key %s", key), failure);
                    }));
        } catch (Exception e) {
            throw new KeyValueStoreException(String.format("Could not store a value for key %s", key), e);
        }
    }

    @Override
    public <R> R get(String key) {
        ApplyReads.noteOther();
        try {
            Data<byte[]> value = getKeyValueClient().getValue(key);
            return value == null ? null : serializer.deserialize(value);
        } catch (Exception e) {
            throw new KeyValueStoreException(String.format("Could not get the value for key %s", key), e);
        }
    }

    @Override
    public CompletableFuture<Void> delete(String key, Guarantee guarantee) {
        CommitAttempt.beforeEffect();
        try {
            return AsyncCompletionScope.register(AsyncCompletionScope.takeOwnership(() -> getKeyValueClient().deleteValue(key,
                    guarantee == Guarantee.DEFAULT ? defaultGuarantee : guarantee)).exceptionally(failure -> {
                        throw new KeyValueStoreException(String.format("Could not delete the value at key %s", key), failure);
                    }));
        } catch (Exception e) {
            throw new KeyValueStoreException(String.format("Could not delete the value at key %s", key), e);
        }
    }
    /** Configures the concrete application delivery default before first use; namespace stores inherit it. */
    public DefaultKeyValueStore withDefaultGuarantee(Guarantee guarantee) {
        if (java.util.Objects.requireNonNull(guarantee) == Guarantee.DEFAULT) {
            throw new IllegalArgumentException("The default delivery guarantee must be concrete");
        }
        defaultGuarantee = guarantee;
        return this;
    }
}
