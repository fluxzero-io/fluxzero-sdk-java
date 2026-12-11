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

package io.fluxzero.sdk.scheduling;

import org.junit.jupiter.api.Test;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlineProcessorTest {

    @Test
    void twoUnnamedDeadlinesOnOneTypeFailCompilation() {
        var diagnostics = compile("""
                package sample;
                import io.fluxzero.sdk.scheduling.Deadline;
                public class Order {
                    @Deadline(delay = 1) String reminder() { return "reminder"; }
                    @Deadline(delay = 2) String expiry() { return "expiry"; }
                }
                """);
        List<String> errors = errors(diagnostics);
        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("sample.Order declares more than one @Deadline with category \"default\": "
                                              + "reminder(), expiry(). Give each its own category"), errors::toString);
    }

    @Test
    void twoDeadlinesSharingAnExplicitNameFailCompilation() {
        List<String> errors = errors(compile("""
                package sample;
                import io.fluxzero.sdk.scheduling.Deadline;
                public class Order {
                    @Deadline(value = "expiry", delay = 1) String first() { return "first"; }
                    @Deadline(value = "expiry", delay = 2) String second() { return "second"; }
                    @Deadline(delay = 3) String unnamed() { return "unnamed"; }
                }
                """));
        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("with category \"expiry\": first(), second()"), errors::toString);
    }

    @Test
    void distinctNamesAndDeadlinesOnDifferentTypesCompile() {
        assertEquals(List.of(), errors(compile("""
                package sample;
                import io.fluxzero.sdk.scheduling.Deadline;
                public class Order {
                    @Deadline(delay = 1) String unnamed() { return "unnamed"; }
                    @Deadline(value = "expiry", delay = 2) String expiry() { return "expiry"; }
                    public static class Line {
                        @Deadline(delay = 1) String unnamed() { return "unnamed"; }
                    }
                    public static class SpecialLine extends Line {
                        @Deadline(value = "special", delay = 1) String special() { return "special"; }
                    }
                }
                """)));
    }

    @Test
    void deadlineThatClashesWithAnInheritedOneFailsCompilation() {
        List<String> errors = errors(compile("""
                package sample;
                import io.fluxzero.sdk.scheduling.Deadline;
                public class Order {
                    public static class Base {
                        @Deadline(delay = 1) String reminder() { return "reminder"; }
                    }
                    public interface Expiring {
                        @Deadline(value = "expiry", delay = 1) default String expiry() { return "expiry"; }
                    }
                    public static class Child extends Base implements Expiring {
                        @Deadline(delay = 2) String other() { return "other"; }
                        @Deadline(value = "expiry", delay = 2) String otherExpiry() { return "expiry"; }
                    }
                }
                """));
        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.stream().anyMatch(e -> e.contains(
                "sample.Order.Child declares more than one @Deadline with category \"default\": other(), "
                + "Base.reminder()")), errors::toString);
        assertTrue(errors.stream().anyMatch(e -> e.contains(
                "with category \"expiry\": otherExpiry(), Expiring.expiry()")), errors::toString);
    }

    @Test
    void overridingADeadlineMethodIsNotADuplicate() {
        assertEquals(List.of(), errors(compile("""
                package sample;
                import io.fluxzero.sdk.scheduling.Deadline;
                public class Order {
                    public static class Base {
                        @Deadline(delay = 1) String reminder() { return "reminder"; }
                        @Deadline(value = "expiry", delay = 1) String expiry() { return "expiry"; }
                    }
                    public static class Child extends Base {
                        @Override @Deadline(delay = 2) String reminder() { return "later"; }
                        @Override String expiry() { return "later"; }
                        @Deadline(value = "extra", delay = 2) String extra() { return "extra"; }
                    }
                }
                """)));
    }

    private static List<String> errors(DiagnosticCollector<JavaFileObject> diagnostics) {
        return diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                .map(d -> d.getMessage(null)).toList();
    }

    private static DiagnosticCollector<JavaFileObject> compile(String source) {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var unit = new SimpleJavaFileObject(URI.create("string:///sample/Order.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        var task = ToolProvider.getSystemJavaCompiler().getTask(
                null, null, diagnostics,
                List.of("-classpath", System.getProperty("java.class.path"), "-proc:only",
                        "-processor", DeadlineProcessor.class.getName()),
                null, List.of(unit));
        boolean success = task.call();
        assertFalse(success && diagnostics.getDiagnostics().stream()
                .anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR));
        return diagnostics;
    }
}
