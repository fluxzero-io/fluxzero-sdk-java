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

package io.fluxzero.testserver;

import io.fluxzero.sdk.configuration.client.WebSocketClient;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestServerExitTest {
    @Test
    void stoppingEmbeddedServersAllowsTheJvmToExit(@TempDir Path directory) throws Exception {
        assertProcessExits(directory, "key-value");
    }

    @Test
    void lookingUpAMissingScheduleAllowsTheJvmToExit(@TempDir Path directory) throws Exception {
        assertProcessExits(directory, "scheduling");
    }

    private static void assertProcessExits(Path directory, String clientType) throws Exception {
        Path output = directory.resolve("server.log");
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                TestServerExitTest.class.getName(), clientType)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), "Server process did not exit. " + Files.readString(output));
            assertEquals(0, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var address = new InetSocketAddress("127.0.0.1", 0);
        var first = TestServer.startServer(address);
        var second = TestServer.startServer(address);
        int port = ((ServerConnector) second.getConnectors()[0]).getLocalPort();
        boolean scheduling = args.length > 0 && "scheduling".equals(args[0]);
        openNamespace(port, "other", scheduling);
        if (scheduling) {
            int firstPort = ((ServerConnector) first.getConnectors()[0]).getLocalPort();
            openNamespace(firstPort, "other", true);
        }
        var firstMetrics = TestServer.getMetricsMessageStore(first, "public");
        var metrics = TestServer.getMetricsMessageStore(second, "public");
        var other = TestServer.getMetricsMessageStore(second, "other");
        int beforeStop = other.getBatch(0L, 10, true).size();
        assertTrue(beforeStop > 0);

        first.stop();
        first.join();
        assertEquals(2, firstMetrics.getBatch(0L, 10, true).size());

        // The second server must still be able to append its own shutdown metric.
        assertEquals(1, metrics.getBatch(0L, 10, true).size());
        if (scheduling) {
            openNamespace(port, "other", true);
        }
        second.stop();
        second.join();
        assertEquals(2, metrics.getBatch(0L, 10, true).size());
        assertTrue(other.getBatch(0L, 10, true).size() > beforeStop);

        if (!scheduling) {
            verifyRejectedStarts(address);
        }

        Thread.getAllStackTraces().keySet().stream()
                .filter(t -> !t.isDaemon() && t != Thread.currentThread())
                .forEach(t -> System.out.println("Still running after join: " + t.getName()));
    }

    private static void verifyRejectedStarts(InetSocketAddress address) {
        // A rejected startup gives the caller no server handle to close.
        assertThrows(IllegalArgumentException.class, () ->
                TestServer.startServer(address, false, ignored -> {}, Duration.ofSeconds(-1)));
        assertThrows(ArithmeticException.class, () ->
                TestServer.startServer(address, false, ignored -> {}, Duration.ofSeconds(Long.MAX_VALUE)));

        // Applying this retention fails when the first lifecycle metric is stored, after Jetty has bound its port.
        System.setProperty("fluxzero.log.retention", Duration.ofSeconds(Long.MAX_VALUE).toString());
        var failure = assertThrows(CompletionException.class, () -> TestServer.startServer(address));
        assertInstanceOf(DateTimeException.class, failure.getCause());
    }

    private static void openNamespace(int port, String namespace, boolean scheduling) {
        var client = WebSocketClient.newInstance(WebSocketClient.ClientConfig.builder()
                .runtimeBaseUrl("ws://127.0.0.1:" + port).name("server-exit")
                .namespace(namespace).disableMetrics(true).build());
        try {
            if (scheduling) {
                assertNull(client.getSchedulingClient().getSchedule("missing"));
            } else {
                client.getKeyValueClient().getValue("missing");
            }
        } finally {
            client.shutDown();
        }
    }
}
