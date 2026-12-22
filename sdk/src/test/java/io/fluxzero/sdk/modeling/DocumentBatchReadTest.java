/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.modeling;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.Client;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import io.fluxzero.sdk.persisting.search.client.SearchClient;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DocumentBatchReadTest {
    @Model(persistence = ModelPersistence.DOCUMENT, eventPublication = EventPublication.NEVER)
    public record Item(@EntityId(prefix = "item:") String itemId, int value) {}

    public record PutItem(String itemId, int value) {
        @Apply Item apply() { return new Item(itemId, value); }
    }

    @Test
    void aColdReadOfKnownIdsFetchesEachDocumentSeparately() {
        int size = 10;
        Client storage = LocalClient.newInstance(null);
        AtomicInteger documentReads = new AtomicInteger();
        List<String> ids = IntStream.range(0, size).mapToObj(i -> "record-" + i).toList();
        List<Item> expected = IntStream.range(0, size).mapToObj(i -> new Item(ids.get(i), i)).toList();
        try (Fluxzero writer = app(storage)) {
            expected.forEach(item -> writer.apply(fc -> fc.executeModelCommit(
                    new Message(new PutItem(item.itemId(), item.value()))).join()));
            try (Fluxzero reader = app(countReads(storage, documentReads))) {
                reader.cache().clear();
                List<Item> actual = reader.apply(fc -> Fluxzero.loadModels(ids, Item.class).stream()
                        .map(Entity::get).toList());
                assertEquals(expected, actual);
                assertEquals(size, documentReads.get());
            }
        }
    }

    private static Fluxzero app(Client client) {
        return DefaultFluxzero.builder().disableKeepalive().disableShutdownHook().build(client);
    }

    private static Client countReads(Client delegate, AtomicInteger count) {
        return Client.class.cast(Proxy.newProxyInstance(Client.class.getClassLoader(), new Class<?>[]{Client.class},
                (proxy, method, args) -> {
                    Object result = invoke(delegate, method, args);
                    if (method.getName().equals("forNamespace")) return countReads((Client) result, count);
                    if (!method.getName().equals("getSearchClient")) return result;
                    SearchClient search = (SearchClient) result;
                    return Proxy.newProxyInstance(SearchClient.class.getClassLoader(), new Class<?>[]{SearchClient.class},
                            (searchProxy, searchMethod, searchArgs) -> {
                                if (searchMethod.getName().equals("fetchModelDocument")) count.incrementAndGet();
                                return invoke(search, searchMethod, searchArgs);
                            });
                }));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException e) { throw e.getCause(); }
    }
}
