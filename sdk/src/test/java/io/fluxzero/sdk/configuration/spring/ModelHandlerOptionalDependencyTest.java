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
package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.sdk.modeling.EntityId;
import io.fluxzero.sdk.modeling.EntityMetadata;
import io.fluxzero.sdk.modeling.Model;
import io.fluxzero.sdk.persisting.eventsourcing.Apply;
import org.junit.jupiter.api.Test;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelHandlerOptionalDependencyTest {
    @Test
    void missingOptionalTypeOnlyExcludesNewShapeCandidates() throws Exception {
        ClassLoader isolated = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(OptionalType.class.getName())) { throw new ClassNotFoundException(name); }
                if (!name.startsWith(ModelHandlerOptionalDependencyTest.class.getName() + "$")) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) {
                        try (var bytes = getResourceAsStream(name.replace('.', '/') + ".class")) {
                            if (bytes == null) { throw new ClassNotFoundException(name); }
                            byte[] definition = bytes.readAllBytes();
                            type = defineClass(name, definition, 0, definition.length);
                        } catch (IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) { resolveClass(type); }
                    return type;
                }
            }
        };
        var processor = new ModelHandlerPostProcessor();
        var metadata = new CachingMetadataReaderFactory(isolated);
        assertTrue(processor.getTargetTypeFilter().match(metadata.getMetadataReader(ShapeCommand.class.getName()), metadata));
        Class<?> shape = Class.forName(ShapeCommand.class.getName(), false, isolated);
        NoClassDefFoundError shapeFailure = assertThrows(NoClassDefFoundError.class, () -> EntityMetadata.of(shape));
        assertTrue(shapeFailure.getMessage().contains("OptionalType"));
        assertEquals(List.of(), processor.expandCandidateTypes(List.of(shape), List.of(), null, null, null).toList());

        // The pre-existing Model route must still expose a broken application dependency.
        assertTrue(processor.getTargetTypeFilter().match(metadata.getMetadataReader(BrokenModel.class.getName()), metadata));
        Class<?> model = Class.forName(BrokenModel.class.getName(), false, isolated);
        NoClassDefFoundError modelFailure = assertThrows(NoClassDefFoundError.class,
                () -> processor.expandCandidateTypes(List.of(model), List.of(), null, null, null).toList());
        assertTrue(modelFailure.getMessage().contains("OptionalType"));
    }

    static class OptionalType {}
    record MemberValue(String value) {}
    record ShapeCommand(OptionalType dependency) {
        @Apply MemberValue apply() { return new MemberValue("value"); }
    }
    @Model(searchable = false)
    record BrokenModel(@EntityId String id, OptionalType dependency) {}
}
