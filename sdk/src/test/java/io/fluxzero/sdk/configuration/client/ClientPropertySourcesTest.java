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

package io.fluxzero.sdk.configuration.client;

import io.fluxzero.common.application.DefaultPropertySource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientPropertySourcesTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"properties", "json"})
    void readsCanonicalFilesAndPreservesEnvironmentJvmAndLegacyBehavior(String extension) throws Exception {
        Path file = directory.resolve("config." + extension);
        Files.writeString(file, extension.equals("properties") ? """
                fluxzero.base-url=ws://localhost:8080
                fluxzero.application.name=file-app
                fluxzero.application.id=file-id
                fluxzero.namespace=file-namespace
                """ : """
                {"fluxzero":{"base-url":"ws://localhost:8080","application":{"name":"file-app","id":"file-id"},
                  "namespace":"file-namespace"}}
                """);
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-DFLUXZERO_CONFIG_LOCATIONS=" + file,
                "-DFLUXZERO_CLIENT_ID=jvm-client",
                "-Dfluxzero.application.id=jvm-application",
                "-cp", System.getProperty("java.class.path"), Probe.class.getName());
        builder.environment().keySet().removeIf(key -> key.startsWith("FLUX") || key.startsWith("JAVA_")
                || key.equals("JDK_JAVA_OPTIONS") || key.equals("_JAVA_OPTIONS") || key.equals("ENVIRONMENT"));
        builder.environment().put("FLUXZERO_NAMESPACE", "env-namespace");
        builder.environment().put("FLUX_APPLICATION_NAME", "legacy-env-app");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Configuration probe did not finish");
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
        } finally {
            process.destroyForcibly();
        }
    }

    public static class Probe {
        public static void main(String[] args) {
            var config = WebSocketClient.ClientConfig.fromProperties(new DefaultPropertySource());
            verify(config);
            verify(WebSocketClient.ClientConfig.builder().build());
            var local = LocalClient.newInstance();
            try {
                assertEquals("file-app", local.name());
                assertEquals("jvm-application", local.applicationId());
            } finally {
                local.shutDown();
            }
        }

        private static void verify(WebSocketClient.ClientConfig config) {
            assertEquals("ws://localhost:8080", config.getRuntimeBaseUrl());
            // Preferred application name in a file still wins over the environment's legacy name.
            assertEquals("file-app", config.getName());
            assertEquals("env-namespace", config.getNamespace());
            assertEquals("jvm-application", config.getApplicationId());
            assertEquals("jvm-client", config.getId());
        }
    }
}
