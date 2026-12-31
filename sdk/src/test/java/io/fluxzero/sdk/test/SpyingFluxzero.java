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

package io.fluxzero.sdk.test;

import io.fluxzero.common.FileWatcher;
import io.fluxzero.common.MessageType;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import io.fluxzero.common.ThrowingConsumer;
import io.fluxzero.common.WatchedFile;
import io.fluxzero.common.application.PropertySource;
import io.fluxzero.common.caching.Cache;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.Memoization;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.common.IdentityProvider;
import io.fluxzero.sdk.common.serialization.Serializer;
import io.fluxzero.sdk.configuration.FluxzeroConfiguration;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.modeling.Graph;
import io.fluxzero.sdk.persisting.eventsourcing.EventStore;
import io.fluxzero.sdk.persisting.eventsourcing.SnapshotStore;
import io.fluxzero.sdk.persisting.keyvalue.KeyValueStore;
import io.fluxzero.sdk.persisting.repository.AggregateRepository;
import io.fluxzero.sdk.persisting.repository.ModelRepository;
import io.fluxzero.sdk.persisting.search.DocumentStore;
import io.fluxzero.sdk.publishing.CommandGateway;
import io.fluxzero.sdk.publishing.ErrorGateway;
import io.fluxzero.sdk.publishing.EventGateway;
import io.fluxzero.sdk.publishing.GenericGateway;
import io.fluxzero.sdk.publishing.MetricsGateway;
import io.fluxzero.sdk.publishing.QueryGateway;
import io.fluxzero.sdk.publishing.ResultGateway;
import io.fluxzero.sdk.publishing.WebRequestGateway;
import io.fluxzero.sdk.publishing.correlation.CorrelationDataProvider;
import io.fluxzero.sdk.scheduling.MessageScheduler;
import io.fluxzero.sdk.tracking.Tracking;
import io.fluxzero.sdk.tracking.handling.authentication.UserProvider;
import lombok.AllArgsConstructor;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A {@link Fluxzero} implementation that wraps another instance and spies on its major components using Mockito.
 * <p>
 * This class is used internally by {@link io.fluxzero.sdk.test.TestFixture#spy()} to enable verification
 * of interactions with {@link Fluxzero} infrastructure such as gateways, stores, repositories, and schedulers.
 * <p>
 * Components that are wrapped with {@link Mockito#spy(Object)} include:
 * <ul>
 *     <li>{@link AggregateRepository}</li>
 *     <li>{@link ModelRepository}</li>
 *     <li>{@link CommandGateway}</li>
 *     <li>{@link QueryGateway}</li>
 *     <li>{@link EventGateway}</li>
 *     <li>{@link EventStore}</li>
 *     <li>{@link SnapshotStore}</li>
 *     <li>{@link ResultGateway}</li>
 *     <li>{@link ErrorGateway}</li>
 *     <li>{@link MetricsGateway}</li>
 *     <li>{@link MessageScheduler}</li>
 *     <li>{@link GenericGateway} (via {@code customGateway(...)})</li>
 *     <li>{@link Tracking}</li>
 *     <li>{@link KeyValueStore}</li>
 *     <li>{@link DocumentStore}</li>
 *     <li>{@link Cache}</li>
 * </ul>
 * Other methods delegate directly to the original (non-spied) {@link Fluxzero} instance.
 *
 * @see SpyingClient
 */
@AllArgsConstructor
public class SpyingFluxzero implements Fluxzero {

    /** Weakly-held cache of all spy-decorated components. */
    private final Map<Object, Object> spiedComponents = new WeakHashMap<>();

    /** The actual underlying {@link Fluxzero} instance. */
    private final Fluxzero delegate;

    /**
     * Wraps a component in a spy, or returns the previously created spy from the cache.
     *
     * @param component the component to spy
     * @param <T>       the type of the component
     * @return the spied version of the component
     */
    @SuppressWarnings("unchecked")
    protected <T> T decorate(T component) {
        return (T) spiedComponents.computeIfAbsent(component, Mockito::spy);
    }

    /**
     * Resets all previously created spies, clearing any captured interactions or stubbing.
     */
    public void resetMocks() {
        spiedComponents.values().forEach(Mockito::reset);
    }

    @Override
    public AggregateRepository aggregateRepository() {
        return decorate(delegate.aggregateRepository());
    }

    @Override
    public ModelRepository modelRepository() {
        return decorate(delegate.modelRepository());
    }

    @Override
    public EventStore eventStore() {
        return decorate(delegate.eventStore());
    }

    @Override
    public SnapshotStore snapshotStore() {
        return decorate(delegate.snapshotStore());
    }

    @Override
    public MessageScheduler messageScheduler() {
        return decorate(delegate.messageScheduler());
    }

    @Override
    public CommandGateway commandGateway() {
        return decorate(delegate.commandGateway());
    }

    @Override
    public QueryGateway queryGateway() {
        return decorate(delegate.queryGateway());
    }

    @Override
    public EventGateway eventGateway() {
        return decorate(delegate.eventGateway());
    }

    @Override
    public ResultGateway resultGateway() {
        return decorate(delegate.resultGateway());
    }

    @Override
    public ErrorGateway errorGateway() {
        return decorate(delegate.errorGateway());
    }

    @Override
    public MetricsGateway metricsGateway() {
        return decorate(delegate.metricsGateway());
    }

    @Override
    public GenericGateway customGateway(String topic) {
        return decorate(delegate.customGateway(topic));
    }

    @Override
    public Tracking tracking(MessageType messageType) {
        return decorate(delegate.tracking(messageType));
    }

    @Override
    public KeyValueStore keyValueStore() {
        return decorate(delegate.keyValueStore());
    }

    @Override
    public DocumentStore documentStore() {
        return decorate(delegate.documentStore());
    }

    @Override
    public Cache cache() {
        return decorate(delegate.cache());
    }

    @Override
    public WatchedFile watchFile(Path path, ThrowingConsumer<FileWatcher.Change> onChange,
                                 Consumer<FileWatcher.Update> observer) {
        return delegate.watchFile(path, change -> execute(f -> onChange.accept(change)),
                                  observer == null ? null : update -> execute(f -> observer.accept(update)));
    }

    @Override
    public WebRequestGateway webRequestGateway() {
        return delegate.webRequestGateway(); // intentionally not spied
    }

    @Override
    public void withClock(Clock clock) {
        delegate.withClock(clock);
    }

    @Override
    public UserProvider userProvider() {
        return delegate.userProvider();
    }

    @Override
    public CorrelationDataProvider correlationDataProvider() {
        return delegate.correlationDataProvider();
    }

    @Override
    public Serializer serializer() {
        return delegate.serializer();
    }

    @Override
    public Clock clock() {
        return delegate.clock();
    }

    @Override
    public IdentityProvider identityProvider() {
        return delegate.identityProvider();
    }

    @Override
    public PropertySource propertySource() {
        return delegate.propertySource();
    }

    @Override
    public TaskScheduler taskScheduler() {
        return delegate.taskScheduler();
    }

    @Override
    public Memoization memoization() {
        return delegate.memoization();
    }

    @Override
    public FluxzeroConfiguration configuration() {
        return delegate.configuration();
    }

    @Override
    public CompletableFuture<Void> executeModelCommit(Message update) {
        return delegate.executeModelCommit(update);
    }

    @Override
    public CompletableFuture<Void> executeModelCommit(
            Message update, String modelId, Class<?> modelType) {
        return delegate.executeModelCommit(update, modelId, modelType);
    }

    @Override
    public CompletableFuture<Void> executeModelApply(Message update, String modelId, Class<?> modelType) {
        return delegate.executeModelApply(update, modelId, modelType);
    }

    @Override
    public CompletableFuture<Void> executeModelCommits(List<Message> updates) {
        return delegate.executeModelCommits(updates);
    }

    @Override
    public CompletableFuture<Void> executeStoredModelEvent(Message event) {
        return delegate.executeStoredModelEvent(event);
    }

    @Override
    public CompletableFuture<Void> executeModelAssertions(Message update) {
        return delegate.executeModelAssertions(update);
    }

    @Override
    public CompletableFuture<Void> executeModelAssertions(Message update, Graph<?> target) {
        return delegate.executeModelAssertions(update, target);
    }

    @Override
    public Client client() {
        return delegate.client();
    }

    @Override
    public Registration beforeShutdown(Runnable task) {
        return delegate.beforeShutdown(task);
    }

    @Override
    public void close(boolean silently) {
        delegate.close(silently);
    }
}
