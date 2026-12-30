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

package io.fluxzero.sdk.tracking.handling;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.common.Message;
import io.fluxzero.sdk.test.TestFixture;
import org.joor.CompileOptions;
import org.joor.Reflect;
import org.joor.ReflectException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.ParameterizedType;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class RequestAnnotationProcessorTest {

    @Nested
    class GenericResponseTypeTests {
        static class StringRequest implements Request<String> {
        }

        @Test
        void testStringRequest() {
            assertEquals(String.class, new StringRequest().responseType());
        }

        static class GenericListRequest implements Request<List<String>> {
        }

        @Test
        void testGenericListRequest() {
            var type = new GenericListRequest().responseType();
            assertTrue(type instanceof ParameterizedType pt
                       && pt.getActualTypeArguments().length == 1 && pt.getActualTypeArguments()[0] == String.class);
            assertSame(type, new GenericListRequest().responseType());
        }

        static abstract class AbstractClassRequest<R> implements Request<R> {
        }

        static class ConcreteClassRequest extends AbstractClassRequest<String> {
        }

        @Test
        void testConcreteClassRequest() {
            assertEquals(String.class, new ConcreteClassRequest().responseType());
        }

        @SuppressWarnings("rawtypes")
        static class RawRequest implements Request {
        }

        @SuppressWarnings("rawtypes")
        static class RawConcreteClassRequest extends AbstractClassRequest {
        }

        @Test
        void testRawRequest() {
            assertEquals(Object.class, new RawRequest().responseType());
            assertEquals(Object.class, new RawConcreteClassRequest().responseType());
        }

        static abstract class BoundRequest<R extends CharSequence> implements Request<R> {
        }

        static class BoundConcreteClassRequest extends BoundRequest<String> {
        }

        @Test
        void testBoundRequest() {
            assertEquals(String.class, new BoundConcreteClassRequest().responseType());
        }

        interface ListResponse<R> extends List<R> {
        }

        static class ListResponseRequest implements Request<ListResponse<String>> {
        }

        @Test
        void testListResponseRequest() {
            assertTrue(new ListResponseRequest().responseType() instanceof ParameterizedType pt
                       && pt.getRawType() == ListResponse.class && pt.getActualTypeArguments()[0] == String.class);
        }
    }

    record Item(String id) {}
    record Batch<T>(List<T> items) {}
    interface GetBatch<T> extends Request<Batch<T>> {}
    record GetItems() implements GetBatch<Item> {}
    record GetNames() implements GetBatch<String> {}

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainsTheElementTypeOfGenericResponses(boolean async) {
        var items = new Batch<>(List.of(new Item("one")));
        var names = new Batch<>(List.of("two"));
        var handler = new Object() {
            @HandleQuery
            CompletableFuture<Batch<Item>> handle(GetItems query) {
                return CompletableFuture.completedFuture(items);
            }

            @HandleQuery
            Batch<String> handle(GetNames query) {
                return names;
            }
        };
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .whenApplying(fc -> {
                    var single = Fluxzero.queryAndWait(new GetItems());
                    var results = fc.queryGateway().sendForMessages(new Message(new GetNames()), new Message(new GetItems()));
                    return List.of(single, results.getFirst().join().getPayload(), results.getLast().join().getPayload());
                }).expectResult(List.of(items, names, items));
    }

    interface Versioned {
        @JsonCreator
        static Versioned read(String id) {
            return new VersionedItem(id, 1);
        }
    }

    record VersionedItem(@JsonValue String id, int version) implements Versioned {}
    record BoundedBatch<T extends Versioned>(List<T> items) {}
    record GetBounded() implements Request<BoundedBatch<VersionedItem>> {}
    record GetText() implements GetBatch<CharSequence> {}

    @Test
    void keepsTheDefaultReaderForBoundedOrAbstractArguments() {
        var bounded = new BoundedBatch<>(List.of(new VersionedItem("one", 1)));
        var text = new Batch<CharSequence>(List.of("two"));
        var handler = new Object() {
            @HandleQuery
            BoundedBatch<VersionedItem> handle(GetBounded query) {
                return bounded;
            }

            @HandleQuery
            Batch<CharSequence> handle(GetText query) {
                return text;
            }
        };
        TestFixture.createAsync(handler).whenApplying(fc -> List.of(
                Fluxzero.queryAndWait(new GetBounded()), Fluxzero.queryAndWait(new GetText())))
                .expectResult(List.of(bounded, text));
    }

    record Key(String id, int version) {}
    record Index<T>(Map<T, String> values) {}
    record GetIndex() implements Request<Index<Key>> {}

    @Test
    void readsAnEmptyIndexEvenWhenJacksonHasNoKeyReader() {
        var empty = new Index<Key>(Map.of());
        var handler = new Object() {
            @HandleQuery
            Index<Key> handle(GetIndex query) {
                return empty;
            }
        };
        TestFixture.createAsync(handler).whenApplying(fc -> Fluxzero.queryAndWait(new GetIndex())).expectResult(empty);
    }

    @Test
    void testQueryReturnTypeIsFixed() {
        var handler = new Object() {
            @HandleQuery
            String handle(MockQuery query) {
                return "foo";
            }
        };
        TestFixture.create(handler)
                .whenApplying(fc -> Fluxzero.queryAndWait(new MockQuery()))
                .expectResult("foo");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void unwrapsFutureTaskWithoutBlockingTheCaller(boolean async) {
        var task = new FutureTask<>(() -> "foo");
        var handler = new Object() {
            @HandleQuery
            FutureTask<String> handle(MockQuery query) {
                return task;
            }
        };
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .whenApplying(fc -> {
                    var result = Fluxzero.query(new MockQuery());
                    assertFalse(result.isDone());
                    task.run();
                    return result.join();
                }).expectResult("foo");
    }

    record StageHandler<T extends Optional<String>>(T value) {
        @HandleQuery
        CompletionStage<T> handle(MockQuery query) {
            return CompletableFuture.completedStage(value);
        }
    }

    @Test
    void acceptsAStageThatOnlySupportsCompletionStageOperations() {
        var handler = new StageHandler<>(Optional.of("foo"));
        TestFixture.create(handler).whenApplying(fc -> Fluxzero.queryAndWait(new MockQuery())).expectResult("foo");
    }

    @Test
    void unwrapsOnlyTheOuterOptional() {
        record NestedQuery() implements Request<Optional<String>> {}
        var handler = new Object() {
            @HandleQuery
            Optional<Optional<String>> handle(NestedQuery query) {
                return Optional.of(Optional.of("foo"));
            }
        };
        TestFixture.create(handler).whenApplying(fc -> Fluxzero.queryAndWait(new NestedQuery()).orElseThrow())
                .expectResult("foo");
    }

    @Test
    void transportsAnEmptyOptionalAsAnAbsentResult() {
        var handler = new Object() {
            @HandleQuery
            Optional<String> handle(MockQuery query) {
                return Optional.empty();
            }
        };
        TestFixture.createAsync(handler).whenApplying(fc -> Fluxzero.queryAndWait(new MockQuery())).expectNoResult();
    }

    static class Callback extends CompletableFuture<Optional<String>> implements java.io.Serializable {}

    record CallbackHandler<T extends java.io.Serializable & CompletionStage<Optional<String>>>(T callback) {
        @HandleQuery
        T handle(MockQuery query) {
            return callback;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unwrapsOptionalInsideFuture(boolean async) {
        var callback = new Callback();
        callback.complete(Optional.of("foo"));
        var handler = new CallbackHandler<>(callback);
        (async ? TestFixture.createAsync(handler) : TestFixture.create(handler))
                .whenApplying(fc -> Fluxzero.queryAndWait(new MockQuery())).expectResult("foo");
    }

    @Test
    void testRequestWithCorrectType() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.CorrectHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class CorrectHandler {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery
                                String handle(io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.MockQuery query) {
                                    return "foo";
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void testRequestWithCorrectFutureType() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.CorrectHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class CorrectHandler {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery
                                java.util.concurrent.Future<String> handle(io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.MockQuery query) {
                                    return java.util.concurrent.CompletableFuture.completedFuture("foo");
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void resolvesInheritedResponseTypesAtTheHandler() {
        Reflect.compile("io.fluxzero.sdk.tracking.handling.BatchHandler", """
                package io.fluxzero.sdk.tracking.handling;
                import java.util.List;
                import java.util.concurrent.CompletableFuture;

                public class BatchHandler {
                    interface GetBatch<T> extends Request<List<T>> {}
                    record GetNames() implements GetBatch<String> {}
                    static class Names extends java.util.ArrayList<String> {}
                    static class BatchFuture<T> extends CompletableFuture<List<T>> {}
                    static class Unknown<T> implements Request<T> {}

                    @HandleQuery CompletableFuture<Names> names(GetNames query) { return null; }
                    @HandleQuery BatchFuture<String> batch(Request<List<String>> query) { return null; }
                    @HandleQuery java.util.concurrent.CompletionStage<java.util.Optional<String>> stage(
                            Request<String> query) { return null; }
                    static class HiddenGraph extends CompletableFuture<io.fluxzero.sdk.modeling.Graph<String>> {}
                    @HandleQuery HiddenGraph graph(Request<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                    record Typed<R>(Class<R> responseType) implements Request<R> {}
                    @HandleQuery HiddenGraph custom(Typed<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                    @HandleQuery String raw(Unknown query) { return null; }
                    @HandleQuery List<String> any(Request<List<?>> query) { return null; }

                    static class Bound<R extends com.fasterxml.jackson.databind.JsonNode> implements Request<R> {}
                    @HandleQuery io.fluxzero.sdk.modeling.Graph<String> graph(
                            Bound<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                    @HandleQuery io.fluxzero.sdk.modeling.Graph<String> object(
                            Bound<com.fasterxml.jackson.databind.node.ObjectNode> query) { return null; }

                    static class Handler<Q extends Request<String>, F extends CompletableFuture<String>> {
                        F result;
                        @HandleQuery F handle(Q query) { return result; }
                    }

                    interface History<T> extends Request<List<? extends T[]>> {}
                    @HandleQuery List<String[]> history(History<String> query) { return null; }

                    static class Generic<T> implements Request<List<T>> {
                        @HandleQuery List<T> handle() { return null; }
                    }
                }
                """, new CompileOptions().processors(new RequestAnnotationProcessor()));
    }

    @Test
    void rejectsIncompatibleInheritedResultsWithResolvedTypes() {
        var error = assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.WrongBatch", """
                package io.fluxzero.sdk.tracking.handling;
                import java.util.List;

                public class WrongBatch {
                    interface GetBatch<T> extends Request<List<T>> {}
                    @HandleQuery List<Integer> handle(GetBatch<Number> query) { return null; }
                    @HandleQuery List<Integer> unsafe(GetBatch<?> query) { return null; }
                    static class Fixed<T> implements Request<String> {}
                    @HandleQuery Integer raw(Fixed query) { return null; }
                    class Owner<T> { class Query implements Request<String> {} }
                    @HandleQuery Integer member(Owner.Query query) { return null; }
                    static class Unknown<T> implements Request<T> {}
                    @HandleQuery void missing(Unknown query) {}
                    static class Strings<T> extends java.util.ArrayList<String> {}
                    @HandleQuery Strings<io.fluxzero.sdk.modeling.Graph<String>> unrelated(
                            GetBatch<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                }
                """, new CompileOptions().processors(new RequestAnnotationProcessor())));
        assertTrue(error.getMessage().contains("Should be java.util.List<java.lang.Number>"), error::getMessage);
        assertTrue(error.getMessage().contains("unsafe(GetBatch<?> query)"), error::getMessage);
        assertTrue(error.getMessage().contains("raw(Fixed query)"), error::getMessage);
        assertTrue(error.getMessage().contains("member(Owner.Query query)"), error::getMessage);
        assertTrue(error.getMessage().contains("Should be java.lang.Object"), error::getMessage);
        assertTrue(error.getMessage().contains("Should be java.util.List<com.fasterxml.jackson.databind.JsonNode>"),
                   error::getMessage);
        assertTrue(error.getMessage().contains("Should be java.lang.String"), error::getMessage);
    }

    @Test
    void rejectsIncompatibleFutureAndErasedGraphConversions() {
        var error = assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.WrongFuture", """
                package io.fluxzero.sdk.tracking.handling;
                import java.util.List;
                import java.util.concurrent.CompletableFuture;

                public class WrongFuture {
                    static class BatchFuture<T> extends CompletableFuture<List<T>> {}
                    @HandleQuery BatchFuture<String> handle(Request<String> query) { return null; }
                    @HandleQuery java.util.concurrent.CompletionStage<Integer> stage(Request<String> query) { return null; }
                    record Lookup<R>() implements Request<R> {}
                    static class Hidden extends CompletableFuture<io.fluxzero.sdk.modeling.Graph<String>> {}
                    @HandleQuery Hidden graph(Lookup<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                    class Outer<R> { class Member implements Request<R> {} }
                    @HandleQuery Hidden nested(Outer<com.fasterxml.jackson.databind.JsonNode>.Member query) {
                        return null;
                    }
                    static class Batch<T> implements Request<List<T>> {}
                    @HandleQuery List<io.fluxzero.sdk.modeling.Graph<String>> erased(
                            Batch<com.fasterxml.jackson.databind.JsonNode> query) { return null; }
                }
                """, new CompileOptions().processors(new RequestAnnotationProcessor())));
        assertTrue(error.getMessage().contains("Should be java.lang.String"), error::getMessage);
        assertTrue(error.getMessage().contains("stage(Request<String> query)"), error::getMessage);
        assertTrue(error.getMessage().contains("graph(Lookup<"), error::getMessage);
        assertTrue(error.getMessage().contains("nested(Outer<"), error::getMessage);
        assertTrue(error.getMessage().contains("Should be java.util.List<com.fasterxml.jackson.databind.JsonNode>"),
                   error::getMessage);
    }

    @Test
    void testRequestWithWrongTypeAllowedIfPassive() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.PassiveHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class PassiveHandler {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery(passive = true)
                                Boolean handle(io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.MockQuery query) {
                                    return true;
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void testRequestWithWrongReturnType() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.WrongHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class WrongHandler {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery
                                Boolean handle(io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.MockQuery query) {
                                    return true;
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get());
    }

    @Test
    void permitsGraphImplementationBehindJsonRequestContract() {
        RequestAnnotationProcessor p =
                new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.GraphJsonHandler",
                """
                        package io.fluxzero.sdk.tracking.handling;
                        public class GraphJsonHandler implements Request<com.fasterxml.jackson.databind.node.ObjectNode> {
                            @HandleQuery
                            io.fluxzero.sdk.modeling.Graph<Model> handle() {
                                return null;
                            }
                            record Model(String id) {}
                        }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void permitsGraphListImplementationBehindJsonListContract() {
        RequestAnnotationProcessor p =
                new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.GraphJsonListHandler",
                """
                        package io.fluxzero.sdk.tracking.handling;
                        public class GraphJsonListHandler implements Request<java.util.List<com.fasterxml.jackson.databind.JsonNode>> {
                            @HandleQuery
                            java.util.List<io.fluxzero.sdk.modeling.Graph<Model>> handle() {
                                return java.util.List.of();
                            }
                            record Model(String id) {}
                        }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void rejectsGraphImplementationBehindNonJsonRequestContract() {
        RequestAnnotationProcessor p =
                new RequestAnnotationProcessor();
        assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.InvalidGraphHandler",
                """
                        package io.fluxzero.sdk.tracking.handling;
                        public class InvalidGraphHandler implements Request<String> {
                            @HandleQuery
                            io.fluxzero.sdk.modeling.Graph<Model> handle() {
                                return null;
                            }
                            record Model(String id) {}
                        }
                        """, new CompileOptions().processors(p)
        ).create().get());
    }

    @Test
    void rejectsUnsupportedGraphResponseContainer() {
        RequestAnnotationProcessor p =
                new RequestAnnotationProcessor();
        assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.InvalidGraphContainerHandler",
                """
                        package io.fluxzero.sdk.tracking.handling;
                        public class InvalidGraphContainerHandler implements Request<java.util.stream.Stream<com.fasterxml.jackson.databind.JsonNode>> {
                            @HandleQuery
                            java.util.stream.Stream<io.fluxzero.sdk.modeling.Graph<Model>> handle() {
                                return java.util.stream.Stream.empty();
                            }
                            record Model(String id) {}
                        }
                        """, new CompileOptions().processors(p)
        ).create().get());
    }

    @Test
    void testPayloadHandlerWithCorrectType() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.Request<String> {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery
                                String handle() {
                                    return "foo";
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get();
    }

    @Test
    void testPayloadHandlerWithWrongType() {
        RequestAnnotationProcessor p = new RequestAnnotationProcessor();
        assertThrows(ReflectException.class, () -> Reflect.compile(
                "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                """
                            package io.fluxzero.sdk.tracking.handling;
                            public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.Request<String> {
                                @io.fluxzero.sdk.tracking.handling.HandleQuery
                                Integer handle() {
                                    return 2;
                                }
                            }
                        """, new CompileOptions().processors(p)
        ).create().get());
    }

    @SuppressWarnings("unused")
    static class MockQuery implements Request<String> {
    }

    @Nested
    class ExtendedRequestTests {
        @Test
        void testStringRequestWithCorrectType() {
            RequestAnnotationProcessor p = new RequestAnnotationProcessor();
            Reflect.compile(
                    "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                    """
                                package io.fluxzero.sdk.tracking.handling;
                                public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.ExtendedRequestTests.StringRequest {
                                    @io.fluxzero.sdk.tracking.handling.HandleQuery
                                    String handle() {
                                        return "foo";
                                    }
                                }
                            """, new CompileOptions().processors(p)
            ).create().get();
        }

        @Test
        void testStringRequestWithIncorrectType() {
            RequestAnnotationProcessor p = new RequestAnnotationProcessor();
            assertThrows(ReflectException.class, () -> Reflect.compile(
                    "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                    """
                                package io.fluxzero.sdk.tracking.handling;
                                public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.ExtendedRequestTests.StringRequest {
                                    @io.fluxzero.sdk.tracking.handling.HandleQuery
                                        Integer handle() {
                                        return 2;
                                    }
                                }
                            """, new CompileOptions().processors(p)
            ).create().get());
        }

        @SuppressWarnings("unused")
        public interface StringRequest extends Request<String> {
        }

        @Test
        void testExtendedRequestWithCorrectType() {
            RequestAnnotationProcessor p = new RequestAnnotationProcessor();
            Reflect.compile(
                    "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                    """
                                package io.fluxzero.sdk.tracking.handling;
                                public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.ExtendedRequestTests.ExtendedRequest<String> {
                                    @io.fluxzero.sdk.tracking.handling.HandleQuery
                                    String handle() {
                                        return "foo";
                                    }
                                }
                            """, new CompileOptions().processors(p)
            ).create().get();
        }

        @Test
        void testExtendedRequestWithIncorrectType() {
            RequestAnnotationProcessor p = new RequestAnnotationProcessor();
            assertThrows(ReflectException.class, () -> Reflect.compile(
                    "io.fluxzero.sdk.tracking.handling.CorrectPayloadHandler",
                    """
                                package io.fluxzero.sdk.tracking.handling;
                                public class CorrectPayloadHandler implements io.fluxzero.sdk.tracking.handling.RequestAnnotationProcessorTest.ExtendedRequestTests.ExtendedRequest<String> {
                                    @io.fluxzero.sdk.tracking.handling.HandleQuery
                                    Integer handle() {
                                        return 2;
                                    }
                                }
                            """, new CompileOptions().processors(p)
            ).create().get());
        }

        @SuppressWarnings("unused")
        public interface ExtendedRequest<R> extends Request<R> {
        }

    }
}
