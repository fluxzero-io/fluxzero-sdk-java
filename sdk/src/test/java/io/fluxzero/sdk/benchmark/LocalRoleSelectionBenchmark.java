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

package io.fluxzero.sdk.benchmark;

import com.sun.management.ThreadMXBean;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.publishing.QueryGateway;
import io.fluxzero.sdk.tracking.handling.HandleQuery;
import io.fluxzero.sdk.tracking.handling.LocalHandler;
import io.fluxzero.sdk.tracking.handling.authentication.FixedUserProvider;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.User;

import java.lang.management.ManagementFactory;

/**
 * Cross-version local query benchmark. Run with the SDK test classpath. Swapping the two declarations
 * exposes both possible legacy winners. The checksum indicates which method actually answered.
 * Set {@code -DreuseUser=true} to measure an authoritative local sender with the same role check.
 */
public class LocalRoleSelectionBenchmark {
    private static final int iterations = Integer.getInteger("iterations", 100_000);
    private static volatile int checksum;

    record Query() {}

    @LocalHandler
    static class Ordinary {
        @HandleQuery int read(Query q) { return 1; }
    }

    @LocalHandler
    static class First {
        @HandleQuery int read(Query q) { return 1; }
        @HandleQuery @RequiresAnyRole("admin") int edit(Query q) { return 2; }
    }

    @LocalHandler
    static class Second {
        @HandleQuery @RequiresAnyRole("admin") int read(Query q) { return 2; }
        @HandleQuery int edit(Query q) { return 1; }
    }

    public static void main(String[] args) {
        var admin = new MockUser("admin");
        var provider = Boolean.getBoolean("reuseUser") ? new FixedUserProvider(admin) {
            @Override
            public boolean canReuseUserForMethodSelection(User user) {
                return user == admin;
            }
        } : new FixedUserProvider(admin);
        for (Object target : new Object[]{new Ordinary(), new First(), new Second()}) {
            try (Fluxzero fluxzero = DefaultFluxzero.builder().makeApplicationInstance(false)
                    .registerUserProvider(provider)
                    .build(LocalClient.newInstance(null))) {
                QueryGateway gateway = fluxzero.queryGateway();
                gateway.registerHandler(target);
                fluxzero.apply(f -> {
                    measure(target, gateway);
                    return null;
                });
            }
        }
    }

    private static void measure(Object target, QueryGateway gateway) {
        ThreadMXBean bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        Query query = new Query();
        for (int round = 0; round < 8; round++) {
            int sum = 0;
            long bytes = bean.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                sum += gateway.<Integer>sendAndWait(query);
            }
            long elapsed = System.nanoTime() - start;
            long allocated = bean.getCurrentThreadAllocatedBytes() - bytes;
            checksum = sum;
            if (round >= 4) {
                System.out.printf("%s %.1f ns/op %.1f bytes/op result=%d%n", target.getClass().getSimpleName(),
                                  (double) elapsed / iterations, (double) allocated / iterations, sum / iterations);
            }
        }
    }
}
