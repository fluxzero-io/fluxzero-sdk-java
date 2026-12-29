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

package io.fluxzero.common.reflection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fluxzero.common.serialization.JsonUtils;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.Singular;
import lombok.Value;
import lombok.experimental.NonFinal;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.fluxzero.common.reflection.ReflectionUtils.determineCommonAncestors;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedProperties;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedProperty;
import static io.fluxzero.common.reflection.ReflectionUtils.hasProperty;
import static io.fluxzero.common.reflection.ReflectionUtils.readProperty;
import static io.fluxzero.common.reflection.ReflectionUtils.writeProperty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReflectionUtilsTest {

    @Test
    void handwrittenJavaComponentMethodsAreNotKotlinConstructorProperties() throws Exception {
        assertFalse(ReflectionUtils.isKotlinDataClassComponent(JavaComponents.class.getDeclaredMethod("component1")));
    }

    private static class JavaComponents {
        String component1() { return "domain-property"; }
    }

    private static final AtomicInteger genericInitializations = new AtomicInteger();

    @Test
    void cachedClassLookupPreservesCanonicalUnknownAndGenericNames() {
        String canonical = new String(String.class.getName());
        String unknown = new String("unknown.serialization.Type");
        String generic = List.class.getName() + "<java.lang.String>";
        for (int i = 0; i < 2; i++) {
            assertSame(canonical, ReflectionUtils.resolveRegisteredTypeName(canonical));
            assertSame(String.class, ReflectionUtils.classForName(canonical));
            assertTrue(ReflectionUtils.classExists(canonical));
            assertSame(unknown, ReflectionUtils.resolveRegisteredTypeName(unknown));
            assertSame(Object.class, ReflectionUtils.classForName(unknown, Object.class));
            assertFalse(ReflectionUtils.classExists(unknown));
            assertThrows(ClassNotFoundException.class, () -> ReflectionUtils.classForName(unknown));
            assertSame(generic, ReflectionUtils.resolveRegisteredTypeName(generic));
            assertSame(List.class, ReflectionUtils.classForName(generic));
        }
        assertNull(ReflectionUtils.resolveRegisteredTypeName(null));
        assertThrows(NullPointerException.class, () -> ReflectionUtils.classForName(null));
    }

    @Test
    void normalizingAGenericSignatureDoesNotInitializeItsRawClass() {
        String signature = ReflectionUtilsTest.class.getName() + "$ColdGenericType<java.lang.String>";

        assertSame(signature, ReflectionUtils.resolveRegisteredTypeName(signature));
        assertEquals(0, genericInitializations.get());
        assertSame(ColdGenericType.class, ReflectionUtils.classForName(signature));
        assertEquals(1, genericInitializations.get());
        assertSame(signature, ReflectionUtils.resolveRegisteredTypeName(signature));
    }

    private static class ColdGenericType<T> {
        static {
            genericInitializations.incrementAndGet();
        }
    }

    private final MockObject someObject =
            MockObject.builder().propertyWithGetter("thisHasGetter").propertyWithoutGetter("thisHasNoGetter")
                    .child(MockObject.builder().propertyWithGetter("childGetter").propertyWithoutGetter("childNoGetter")
                                   .child(MockObject.builder().propertyWithoutGetter(null)
                                                  .propertyWithGetter("grandChildGetter").build()).build())
                    .child2(MockObject.builder().propertyWithoutGetter("child2Field").build())
                    .children(List.of(
                            MockObject.builder().propertyWithoutGetter("listChild1Field").build(),
                            MockObject.builder().propertyWithoutGetter("listChild2Field").children(List.of(MockObject.builder().propertyWithoutGetter("listChild3Field").build())).build())
                    ).build();

    @Nested
    class ReadTest {
        @Test
        void jsonPropertiesDistinguishMissingFromExplicitNull() {
            ObjectNode node = JsonUtils.valueToTree(java.util.Map.of("text", "value", "number", 12, "flag", false));
            node.putNull("nil");
            node.putObject("child").putNull("nil");
            node.putArray("array").add("element");
            for (String path : List.of("missing", "child/missing", "missing/child")) {
                assertFalse(hasProperty(path, node), path);
                assertTrue(readProperty(path, node).isEmpty(), path);
                assertTrue(ReflectionUtils.getPropertyAnnotation(path, node).isEmpty(), path);
            }
            for (String path : List.of("nil", "child/nil")) {
                assertTrue(hasProperty(path, node), path);
                assertTrue(readProperty(path, node).isEmpty(), path);
                assertTrue(ReflectionUtils.getPropertyAnnotation(path, node).isEmpty(), path);
            }
            assertEquals("value", readProperty("text", node).orElseThrow());
            assertEquals(12, readProperty("number", node).orElseThrow());
            assertEquals(false, readProperty("flag", node).orElseThrow());
            assertSame(node.get("child"), readProperty("child", node).orElseThrow());
            assertSame(node.get("array"), readProperty("array", node).orElseThrow());
            node.put("missing", "now present");
            assertTrue(hasProperty("missing", node));
            assertEquals("now present", readProperty("missing", node).orElseThrow());
        }

        @Test
        void testReadingRootGetter() {
            assertEquals(someObject.getPropertyWithGetter(),
                         readProperty("propertyWithGetter", someObject).orElseThrow());
        }

        @Test
        void testReadingRootField() {
            assertEquals(someObject.propertyWithoutGetter,
                         readProperty("propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testReadingChildGetter() {
            assertEquals(someObject.getChild().getPropertyWithGetter(),
                         readProperty("child/propertyWithGetter", someObject).orElseThrow());
        }

        @Test
        void testReadingChildrenProperties() {
            assertEquals(someObject.children.stream().flatMap(c -> c.children.stream()).map(c -> c.propertyWithoutGetter).toList(),
                         readProperty("children/children/propertyWithoutGetter", someObject).orElseThrow());
            assertEquals(someObject.children.stream().map(c -> c.propertyWithoutGetter).toList(),
                         readProperty("children/propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testReadingChildField() {
            assertTrue(hasProperty("child/propertyWithoutGetter", someObject));
            assertEquals(someObject.getChild().propertyWithoutGetter,
                         readProperty("child/propertyWithoutGetter", someObject).orElseThrow());
            assertEquals(someObject.child2.propertyWithoutGetter,
                         readProperty("child2/propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testReadingGrandChild() {
            assertTrue(hasProperty("child/child/propertyWithGetter", someObject));
            assertTrue(hasProperty("child/child/propertyWithoutGetter", someObject));
            assertEquals(someObject.getChild().getChild().getPropertyWithGetter(),
                         readProperty("child/child/propertyWithGetter", someObject).orElseThrow());
            assertTrue(readProperty("child/child/propertyWithoutGetter", someObject).isEmpty());
        }

        @Test
        void testReadingUnknownProperty() {
            assertFalse(hasProperty("unknown", someObject));
            assertFalse(hasProperty("child/unknown2", someObject));
            assertFalse(hasProperty("unknown1/unknown2", someObject));
            assertTrue(readProperty("unknownGetter", someObject).isEmpty());
        }

        @Test
        void testParameterizedMethodIsNotAProperty() {
            ParameterizedProperty object = new ParameterizedProperty();

            assertFalse(hasProperty("builderProfileId", object));
            assertTrue(readProperty("builderProfileId", object).isEmpty());
            assertFalse(ReflectionUtils.getPropertyPathMetadata(
                    ParameterizedProperty.class, "builderProfileId").exists());
        }

        @Test
        void testZeroArgumentAccessorWinsOverParameterizedOverload() {
            OverloadedProperty object = new OverloadedProperty();

            assertTrue(hasProperty("value", object));
            assertEquals("zero-arg", readProperty("value", object).orElseThrow());
        }
    }

    @Nested
    class WriteTest {
        private final String testString = "test";

        @Test
        void testWriteRootSetter() {
            writeProperty("propertyWithGetter", someObject, testString);
            assertEquals(testString, readProperty("propertyWithGetter", someObject).orElseThrow());
        }

        @Test
        void testWriteRootField() {
            writeProperty("propertyWithoutGetter", someObject, testString);
            assertEquals(testString, readProperty("propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testWritingChildGetter() {
            writeProperty("child/propertyWithGetter", someObject, testString);
            assertEquals(testString, readProperty("child/propertyWithGetter", someObject).orElseThrow());
        }

        @Test
        void testWritingChildField() {
            writeProperty("child/propertyWithoutGetter", someObject, testString);
            assertEquals(testString, readProperty("child/propertyWithoutGetter", someObject).orElseThrow());

            writeProperty("child2/propertyWithoutGetter", someObject, testString);
            assertEquals(testString, readProperty("child2/propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testWritingGrandChild() {
            writeProperty("child/child/propertyWithGetter", someObject, testString);
            assertEquals(testString, readProperty("child/child/propertyWithGetter", someObject).orElseThrow());
        }

        @Test
        void testWritingMissingGrandChild() {
            writeProperty("child.child.propertyWithoutGetter", someObject, testString);
            assertEquals(testString, readProperty("child/child/propertyWithoutGetter", someObject).orElseThrow());
        }

        @Test
        void testWritingUnknownPropertyIgnored() {
            writeProperty("unknownProperty", someObject, testString);
            assertFalse(hasProperty("unknownProperty", someObject));
            writeProperty("child/child/unknownProperty2", someObject, testString);
        }

        @Test
        void testWriteToObjectNode() {
            ObjectNode node = JsonUtils.valueToTree(someObject);
            writeProperty("child/child/propertyWithGetter", node, testString);
            assertEquals(testString,
                         ReflectionUtils.<JsonNode>readProperty("child/child/propertyWithGetter", node)
                                 .map(JsonNode::asText).orElseThrow());
        }

        @Test
        void testWritingMissingObjectNode() {
            ObjectNode node = JsonUtils.valueToTree(someObject);
            writeProperty("child.child.propertyWithoutGetter", node, testString);
            assertEquals(testString, ReflectionUtils.<JsonNode>readProperty(
                    "child/child/propertyWithoutGetter", node).map(JsonNode::asText).orElseThrow());
        }
    }

    @Nested
    class CommonAncestorsTests {
        @Test
        void commonAncestorTest() {
            assertEquals(A.class, determineCommonAncestors(AB.class, AImpl.class).getFirst());
            assertEquals(Object.class, determineCommonAncestors(A.class, B.class, C.class).getFirst());
            assertEquals(A.class, determineCommonAncestors(A.class, AB.class).getFirst());
            assertEquals(A.class, determineCommonAncestors(AImpl.class, ABImpl.class).getFirst());
            assertEquals(A.class, determineCommonAncestors(ABImpl.class, ABImpl2.class).getFirst());
            assertEquals(B.class, determineCommonAncestors(ABImpl.class, ABImpl2.class, BCImpl.class).getFirst());
            assertEquals(Object.class, determineCommonAncestors(AImpl.class, ABImpl.class, ABImpl2.class, BCImpl.class).getFirst());
            assertEquals(AB.class, determineCommonAncestors(AB.class, ABImpl.class).getFirst());
        }

        private interface A {}
        private interface B {}
        private interface AB extends A, B {}
        private interface C {}
        private static class AImpl implements A {}
        private static class ABImpl implements AB {}
        private static class ABImpl2 implements A, B {}
        private static class BCImpl implements B, C {}
    }

    @Nested
    class ReflectionHelperTests {
        @Test
        void resolvesInterfacesAcrossClassHierarchy() {
            assertEquals(List.of(ChildContract.class, ParentContract.class),
                         ReflectionUtils.getAllInterfaces(ChildContractImpl.class));
        }

        @Test
        void boxesAndUnboxesPrimitiveTypes() {
            assertSame(Integer.class, ReflectionUtils.box(int.class));
            assertSame(String.class, ReflectionUtils.box(String.class));
            assertSame(int.class, ReflectionUtils.unbox(Integer.class));
            assertSame(String.class, ReflectionUtils.unbox(String.class));
        }

        @Test
        void resolvesCollectionElementThroughParameterizedSubclasses() {
            Type declaration = GenericTypeResolver.parameterize(MappedCollection.class, Integer.class, String.class);
            Type resolved = ReflectionUtils.getGenericType(declaration, java.util.Collection.class);
            assertEquals(List.of(String.class), ReflectionUtils.getTypeArguments(resolved));
            Type direct = GenericTypeResolver.parameterize(java.util.Collection.class, String.class);
            assertEquals(direct, ReflectionUtils.getGenericType(direct, java.util.Collection.class));
        }

        static class MappedCollection<Tag, Element> extends java.util.ArrayList<Element> {}

        interface History<T> extends java.util.function.Supplier<Map<? super T, List<? extends T[]>[]>> {}

        abstract static class Names implements History<String> {
            java.util.function.Supplier<Map<? super String, List<? extends String[]>[]>> expected;
        }

        @Test
        void preservesWildcardBoundsAndGenericArrayComponentsAcrossInterfaces() throws Exception {
            Type expected = Names.class.getDeclaredField("expected").getGenericType();
            Type resolved = ReflectionUtils.getGenericType(Names.class, java.util.function.Supplier.class);
            assertEquals(expected, resolved);
            assertEquals(resolved, expected);
            assertEquals(expected.hashCode(), resolved.hashCode());
            assertEquals(expected.getTypeName(), resolved.getTypeName());
        }

        @Test
        void createsParameterizedTypes() {
            ParameterizedType type = GenericTypeResolver.parameterize(Map.class, String.class, Integer.class);

            assertSame(Map.class, type.getRawType());
            assertEquals(List.of(String.class, Integer.class), List.of(type.getActualTypeArguments()));
            assertEquals("java.util.Map<java.lang.String, java.lang.Integer>", type.getTypeName());
        }

        @Test
        void parameterizedTypesMatchJdkEqualityAndHashCode() throws Exception {
            ParameterizedType reflected = (ParameterizedType) GenericTypes.class.getDeclaredField("names")
                    .getGenericType();
            ParameterizedType created = GenericTypeResolver.parameterize(List.class, String.class);

            assertEquals(reflected, created);
            assertEquals(created, reflected);
            assertEquals(reflected.hashCode(), created.hashCode());
            Type[] arguments = created.getActualTypeArguments();
            arguments[0] = Integer.class;
            assertEquals(String.class, created.getActualTypeArguments()[0]);
            assertThrows(IllegalArgumentException.class,
                         () -> GenericTypeResolver.parameterize(List.class, new Type[]{null}));
        }

        @Test
        void parameterizedTypesUseEnclosingClassForLocalTypes() {
            class LocalList<E> extends java.util.ArrayList<E> {
            }

            ParameterizedType type = GenericTypeResolver.parameterize(LocalList.class, String.class);

            assertSame(ReflectionHelperTests.class, type.getOwnerType());
            assertEquals(ReflectionHelperTests.class.getName() + ".LocalList<java.lang.String>", type.getTypeName());
        }

        @Test
        void parameterizedTypesRenderBoundedVariablesRecursively() throws Exception {
            Type variable = BoundedGenericTypes.class.getTypeParameters()[0];
            Type nested = BoundedGenericTypes.class.getDeclaredField("values").getGenericType();

            assertEquals("java.util.List<T extends java.lang.Number>",
                         GenericTypeResolver.parameterize(List.class, variable).getTypeName());
            assertEquals("java.util.List<java.util.List<T extends java.lang.Number>>",
                         GenericTypeResolver.parameterize(List.class, nested).getTypeName());
        }

        @Test
        void resolvesConflictingDiamondHierarchyDeterministically() throws Exception {
            Method implementation = DiamondContractImpl.class.getDeclaredMethod("process", String.class);

            assertEquals(List.of(implementation,
                                 RightDiamondContract.class.getDeclaredMethod("process", Object.class),
                                 RootDiamondContract.class.getDeclaredMethod("process", Object.class),
                                 LeftDiamondContract.class.getDeclaredMethod("process", Object.class)),
                         ReflectionUtils.getMethodOverrideHierarchy(implementation).toList());
            assertEquals(List.of(DiamondContractImpl.class, RightDiamondContract.class, RootDiamondContract.class,
                                 LeftDiamondContract.class),
                         ReflectionUtils.getParameterOverrideHierarchy(implementation.getParameters()[0])
                                 .map(p -> p.getDeclaringExecutable().getDeclaringClass()).toList());
            assertEquals("right", ReflectionUtils.getMethodAnnotation(implementation, HierarchyMarker.class)
                    .map(annotation -> ((HierarchyMarker) annotation).value()).orElseThrow());
        }

        @Test
        void resolvesRawClassFromGenericTypes() throws Exception {
            assertSame(List.class, ReflectionUtils.rawClass(field("names").getGenericType()));
            assertSame(List[].class, ReflectionUtils.rawClass(field("nameArrays").getGenericType()));

            ParameterizedType numbers = (ParameterizedType) field("numbers").getGenericType();
            assertSame(Number.class, ReflectionUtils.rawClass(numbers.getActualTypeArguments()[0]));
        }

        private Field field(String name) throws NoSuchFieldException {
            return GenericTypes.class.getDeclaredField(name);
        }

        private interface ParentContract {
        }

        private interface ChildContract extends ParentContract {
        }

        private static class ParentContractImpl implements ParentContract {
        }

        private static class ChildContractImpl extends ParentContractImpl implements ChildContract {
        }

        private static class GenericTypes {
            private List<String> names;
            private List<String>[] nameArrays;
            private List<? extends Number> numbers;
        }

        private static class BoundedGenericTypes<T extends Number> {
            private List<T> values;
        }

        @Retention(RetentionPolicy.RUNTIME)
        @Target({ElementType.METHOD, ElementType.PARAMETER})
        private @interface HierarchyMarker {
            String value();
        }

        private interface RootDiamondContract<T> {
            @HierarchyMarker("root")
            void process(@HierarchyMarker("root") T value);
        }

        private interface LeftDiamondContract<T> extends RootDiamondContract<T> {
            @Override
            @HierarchyMarker("left")
            void process(@HierarchyMarker("left") T value);
        }

        private interface RightDiamondContract<T> extends RootDiamondContract<T> {
            @Override
            @HierarchyMarker("right")
            void process(@HierarchyMarker("right") T value);
        }

        private interface FarLeftDiamondContract<T> extends LeftDiamondContract<T> {
        }

        private interface FarRightDiamondContract<T> extends RightDiamondContract<T> {
        }

        private interface DiamondContract<T> extends FarRightDiamondContract<T>, FarLeftDiamondContract<T> {
        }

        private static class DiamondContractImpl implements DiamondContract<String> {
            @Override
            public void process(String implementationValue) {
            }
        }
    }

    @Nested
    class AnnotationTests {
        @Test
        void findsMetaAnnotatedField() {
            AccessibleObject property = getAnnotatedProperty(MetaAnnotatedField.class, Marker.class).orElseThrow();
            assertInstanceOf(java.lang.reflect.Field.class, property);
            assertEquals("value", ReflectionUtils.getPropertyName(property));
        }

        @Test
        void findsEnclosingClassAnnotationViaGetAnnotation() {
            assertEquals("outer", ReflectionUtils.getAnnotation(EnclosingType.InnerType.class, TypeMarker.class)
                    .map(TypeMarker::value).orElseThrow());
            assertEquals("outer", ReflectionUtils.getAnnotationAs(
                    EnclosingType.InnerType.class, TypeMarker.class, TypeMarkerValue.class)
                    .map(TypeMarkerValue::getValue).orElseThrow());
        }

        @Test
        void findsAnnotatedStaticInterfaceMethod() {
            AccessibleObject property = getAnnotatedProperty(StaticInterfaceMethodImpl.class, Marker.class)
                    .orElseThrow();
            assertInstanceOf(java.lang.reflect.Method.class, property);
            assertEquals("value", ReflectionUtils.getPropertyName(property));
        }

        @Test
        void leavesHasMethodNameAsPropertyName() {
            AccessibleObject property = getAnnotatedProperty(HasGetter.class, Marker.class).orElseThrow();

            assertInstanceOf(java.lang.reflect.Method.class, property);
            assertEquals("hasValue", ReflectionUtils.getPropertyName(property));
        }

        @Test
        void deduplicatesSamePropertyFromFieldAndInterfaceMethod() {
            List<? extends AccessibleObject> properties = getAnnotatedProperties(DuplicateProperty.class, Marker.class);
            assertEquals(1, properties.size());
            assertEquals("value", ReflectionUtils.getPropertyName(properties.getFirst()));
            assertInstanceOf(java.lang.reflect.Field.class, properties.getFirst());
        }

        @Test
        void readsPrivateNestedAnnotationAttributes() {
            AttributeMarker annotation = AttributeAnnotatedType.class.getAnnotation(AttributeMarker.class);

            assertEquals(List.of(annotation), ReflectionUtils.getAnnotations(AttributeAnnotatedType.class));
            assertEquals("custom", ReflectionUtils.getAnnotationAttribute(annotation, "value", String.class)
                    .orElseThrow());
            assertEquals(42, ReflectionUtils.getAnnotationAttribute(annotation, "number", int.class)
                    .orElseThrow());
            assertEquals(Map.of("value", "custom", "number", 42),
                         ReflectionUtils.getAnnotationAttributes(annotation));
            assertTrue(ReflectionUtils.hasNonDefaultAnnotationAttribute(annotation, "value"));
            assertFalse(ReflectionUtils.hasNonDefaultAnnotationAttribute(annotation, "number"));

            ArrayAttributeMarker arrayAnnotation = ArrayAttributeAnnotatedType.class.getAnnotation(
                    ArrayAttributeMarker.class);
            assertFalse(ReflectionUtils.hasNonDefaultAnnotationAttribute(arrayAnnotation, "names"));
        }
    }

    @Nested
    class TypeMetadataTests {
        @Test
        void cachesMethodsFieldsAndPropertyAccessorsPerType() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(MockObject.class);

            assertSame(metadata, ReflectionUtils.getTypeMetadata(MockObject.class));
            assertEquals("getPropertyWithGetter", metadata.method("getPropertyWithGetter").orElseThrow().getName());
            assertEquals("propertyWithoutGetter", metadata.field("propertyWithoutGetter").orElseThrow().getName());
            assertSame(metadata.getter("child/propertyWithGetter"), metadata.getter("child.propertyWithGetter"));
            assertSame(metadata.setter("child/propertyWithGetter"), metadata.setter("child.propertyWithGetter"));
        }

        @Test
        void cachesAnnotatedPropertyInvokersInsideTypeMetadata() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(MetaAnnotatedField.class);

            MemberInvoker invoker = metadata.annotatedPropertyInvoker(Marker.class).orElseThrow();
            assertSame(invoker, metadata.annotatedPropertyInvoker(Marker.class).orElseThrow());
            assertEquals("test", invoker.invoke(new MetaAnnotatedField()));
        }

        @Test
        void cachesPropertyPathMetadataInsideTypeMetadata() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(MockObject.class);

            var timestampPath = metadata.propertyPath("child.timestamp");
            assertSame(timestampPath, metadata.propertyPath("child/timestamp"));
            assertTrue(timestampPath.isExists());
            assertEquals(Instant.class, timestampPath.getLeafType());
            assertFalse(metadata.propertyPath("child/unknown").isExists());
        }

        @Test
        void findsAnnotatedMethodsAndConstructorsAsExecutables() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(ExecutableFixture.class);

            assertEquals(List.of("create", "io.fluxzero.common.reflection.ReflectionUtilsTest$ExecutableFixture"),
                         metadata.annotatedExecutables(ExecutableMarker.class).stream()
                                 .map(executable -> executable instanceof Method
                                         ? executable.getName() : executable.getDeclaringClass().getName())
                                 .toList());
        }

        @Test
        void ownsSpecializedStructuralMetadata() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(MockObject.class);
            AtomicInteger invocations = new AtomicInteger();

            SpecializedFixture first = metadata.specializedMetadata(
                    SpecializedFixture.class,
                    type -> new SpecializedFixture(type, invocations.incrementAndGet()));
            SpecializedFixture second = metadata.specializedMetadata(
                    SpecializedFixture.class,
                    type -> new SpecializedFixture(Object.class, invocations.incrementAndGet()));

            assertSame(first, second);
            assertSame(MockObject.class, first.type());
            assertEquals(1, first.computation());
            assertEquals(1, invocations.get());
        }

        @Test
        void supportsReentrantSpecializedMetadataConstruction() {
            ReflectionUtils.TypeMetadata metadata = ReflectionUtils.getTypeMetadata(ReentrantFixture.class);
            SpecializedFixture nested = new SpecializedFixture(ReentrantFixture.class, 1);

            SpecializedFixture result = metadata.specializedMetadata(
                    SpecializedFixture.class,
                    type -> {
                        assertSame(nested, metadata.specializedMetadata(
                                SpecializedFixture.class, ignored -> nested));
                        return new SpecializedFixture(type, 2);
                    });

            assertSame(nested, result);
            assertSame(result, metadata.specializedMetadata(
                    SpecializedFixture.class, ignored -> new SpecializedFixture(Object.class, 3)));
        }
    }

    @Nested
    class NullableTests {
        @Test
        void javaNullabilityDoesNotInvokeKotlinReflection() throws Exception {
            try (var kotlin = org.mockito.Mockito.mockStatic(KotlinReflectionUtils.class)) {
                var method = JavaOnlyNullability.class.getDeclaredMethod("accept", String.class);
                assertFalse(ReflectionUtils.isNullable(method.getParameters()[0]));
                var constructor = JavaOnlyNullability.class.getDeclaredConstructor(String.class);
                assertTrue(ReflectionUtils.isNullable(constructor.getParameters()[0]));
                kotlin.verifyNoInteractions();
            }
        }

        @Test
        void detectsParameterNullableAnnotation() throws Exception {
            Parameter parameter = NullableFixture.class.getDeclaredMethod("parameterNullable", String.class)
                    .getParameters()[0];

            assertTrue(ReflectionUtils.isNullable(parameter));
        }

        @Test
        void detectsTypeUseNullableAnnotation() throws Exception {
            Parameter parameter = NullableFixture.class.getDeclaredMethod("typeUseNullable", String.class)
                    .getParameters()[0];

            assertTrue(ReflectionUtils.isNullable(parameter));
        }

        @Test
        void ignoresNullableTypeArgumentWhenParameterItselfIsNotNullable() throws Exception {
            Parameter parameter = NullableFixture.class.getDeclaredMethod("nullableElement", List.class)
                    .getParameters()[0];

            assertFalse(ReflectionUtils.isNullable(parameter));
        }

        @Test
        void detectsRenamedNullableParameterOnGenericInterface() throws Exception {
            Method method = GenericNullableFixture.class.getDeclaredMethod("accept", String.class);

            assertEquals(List.of(method, GenericNullableContract.class.getDeclaredMethod("accept", Object.class)),
                         ReflectionUtils.getMethodOverrideHierarchy(method).toList());
            assertTrue(ReflectionUtils.isNullable(method.getParameters()[0]));
        }

        @Test
        void detectsRenamedNullableParameterThroughGenericInterfaceHierarchy() throws Exception {
            Parameter parameter = NestedGenericNullableFixture.class.getDeclaredMethod("accept", String.class)
                    .getParameters()[0];

            assertTrue(ReflectionUtils.isNullable(parameter));
        }

        @Test
        void resolvesSelfReferentialGenericOverrideHierarchy() throws Exception {
            Method method = SelfReferentialFixture.class.getDeclaredMethod("accept", SelfReferentialFixture.class);

            assertEquals(List.of(method, SelfReferentialContract.class.getDeclaredMethod("accept", Object.class)),
                         ReflectionUtils.getMethodOverrideHierarchy(method).toList());
        }
    }

    @Marker
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.METHOD})
    private @interface MetaMarker {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.FIELD, ElementType.METHOD, ElementType.ANNOTATION_TYPE})
    private @interface Marker {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
    private @interface ExecutableMarker {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target({ElementType.TYPE, ElementType.ANNOTATION_TYPE})
    private @interface TypeMarker {
        String value();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    private @interface AttributeMarker {
        String value() default "default";

        int number() default 42;
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    private @interface ArrayAttributeMarker {
        String[] names() default {"default"};
    }

    private static class MetaAnnotatedField {
        @MetaMarker
        private final String value = "test";
    }

    private static class ExecutableFixture {
        @ExecutableMarker
        ExecutableFixture() {
        }

        @ExecutableMarker
        void create() {
        }
    }

    private record SpecializedFixture(Class<?> type, int computation) {
    }

    private static class ReentrantFixture {
    }

    @TypeMarker("outer")
    private static class EnclosingType {
        private static class InnerType {
        }
    }

    @AttributeMarker("custom")
    private static class AttributeAnnotatedType {
    }

    @ArrayAttributeMarker
    private static class ArrayAttributeAnnotatedType {
    }

    @Value
    private static class TypeMarkerValue {
        String value;
    }

    private interface StaticInterfaceMethod {
        @Marker
        static String getValue() {
            return "test";
        }
    }

    private static class StaticInterfaceMethodImpl implements StaticInterfaceMethod {
    }

    private static class HasGetter {
        @Marker
        boolean hasValue() {
            return true;
        }
    }

    private interface DuplicatePropertyContract {
        @Marker
        String getValue();
    }

    private static class DuplicateProperty implements DuplicatePropertyContract {
        @Marker
        private final String value = "test";

        @Override
        public String getValue() {
            return value;
        }
    }

    private static class ParameterAnnotations {
        @Retention(RetentionPolicy.RUNTIME)
        @Target(ElementType.PARAMETER)
        private @interface Nullable {
        }
    }

    private static class TypeUseAnnotations {
        @Retention(RetentionPolicy.RUNTIME)
        @Target(ElementType.TYPE_USE)
        private @interface Nullable {
        }
    }

    private static class JavaOnlyNullability {
        JavaOnlyNullability(@ParameterAnnotations.Nullable String value) {
        }

        void accept(String value) {
        }
    }

    private static class NullableFixture {
        void parameterNullable(@ParameterAnnotations.Nullable String value) {
        }

        void typeUseNullable(@TypeUseAnnotations.Nullable String value) {
        }

        void nullableElement(List<@TypeUseAnnotations.Nullable String> values) {
        }
    }

    private interface GenericNullableContract<T> {
        void accept(@ParameterAnnotations.Nullable T contractValue);
    }

    private interface NestedGenericNullableContract<T> extends GenericNullableContract<T> {
    }

    private static class GenericNullableFixture implements GenericNullableContract<String> {
        @Override
        public void accept(String implementationValue) {
        }
    }

    private static class NestedGenericNullableFixture implements NestedGenericNullableContract<String> {
        @Override
        public void accept(String implementationValue) {
        }
    }

    private interface SelfReferentialContract<T> {
        void accept(T value);
    }

    private static class SelfReferentialFixture<T extends SelfReferentialFixture<T>>
            implements SelfReferentialContract<T> {
        @Override
        public void accept(T value) {
        }
    }

    private record Sender(String userId) {
    }

    private interface BuilderProfileUpdate {
        default String builderProfileId(Sender sender) {
            return sender.userId();
        }
    }

    private static class ParameterizedProperty implements BuilderProfileUpdate {
    }

    private static class OverloadedProperty {
        String value(String ignored) {
            throw new AssertionError("Parameterized overload must not be used as a property accessor");
        }

        String value() {
            return "zero-arg";
        }
    }

    @Value
    @Builder(toBuilder = true)
    private static class MockObject {
        @NonFinal
        @Setter
        String propertyWithGetter;
        @Getter(AccessLevel.NONE)
        String propertyWithoutGetter;
        MockObject child;
        @Getter(AccessLevel.NONE)
        MockObject child2;
        @Getter(AccessLevel.NONE)
        @Singular( "listChild")
        List<MockObject> children;
        Instant timestamp;

        public String getOther() {
            return "someOtherValue";
        }
    }
}
