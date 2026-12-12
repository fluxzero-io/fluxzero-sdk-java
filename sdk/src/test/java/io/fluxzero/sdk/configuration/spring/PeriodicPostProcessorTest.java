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

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.FluxzeroBuilder;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads.BeanPayload;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads.HandledElsewhere;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads.NoArgPayload;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads.ParamPayload;
import io.fluxzero.sdk.configuration.spring.periodicscan.PeriodicScanPayloads.SelfTrackedPayload;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.fluxzero.sdk.scheduling.SchedulingInterceptor.AUTO_START_SELF_HANDLING_PROPERTY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeriodicPostProcessorTest {

    @Test
    void registersAndStartsSelfHandlingPayloadsWhenEnabled() {
        try (var context = context(true)) {
            Fluxzero fluxzero = context.getBean(Fluxzero.class);
            assertTrue(started(fluxzero, NoArgPayload.class));
            assertTrue(started(fluxzero, ParamPayload.class));
            assertTrue(started(fluxzero, BeanPayload.class));
            assertTrue(started(fluxzero, SelfTrackedPayload.class));
            assertFalse(started(fluxzero, HandledElsewhere.class));
        }
    }

    @Test
    void leavesSelfHandlingPayloadsAloneWhenDisabled() {
        try (var context = context(false)) {
            Fluxzero fluxzero = context.getBean(Fluxzero.class);
            assertFalse(started(fluxzero, NoArgPayload.class));
            assertFalse(started(fluxzero, ParamPayload.class));
            assertFalse(started(fluxzero, BeanPayload.class));
        }
    }

    @Test
    void discoversOnlyPayloadsThatHandleTheirOwnSchedules() {
        assertTrue(PeriodicPostProcessor.handlesOwnSchedules(NoArgPayload.class));
        assertTrue(PeriodicPostProcessor.handlesOwnSchedules(ParamPayload.class));
        assertFalse(PeriodicPostProcessor.handlesOwnSchedules(SelfTrackedPayload.class));
        assertFalse(PeriodicPostProcessor.handlesOwnSchedules(HandledElsewhere.class));
        assertFalse(PeriodicPostProcessor.handlesOwnSchedules(PeriodicScanPayloads.class));
    }

    @Test
    void addsDiscoveredPayloadsOnceAndOnlyWhenEnabled() {
        var bean = new BeanPayload();
        List<Object> handlers = List.of(bean);
        List<Object> springBeans = List.of(bean, new PeriodicPostProcessor.SelfHandlingPeriodicType(BeanPayload.class),
                                           new PeriodicPostProcessor.SelfHandlingPeriodicType(NoArgPayload.class));
        assertEquals(List.of(bean, NoArgPayload.class), PeriodicPostProcessor.withSelfHandlingPeriodicTypes(
                handlers, springBeans, new SimplePropertySource(Map.of(AUTO_START_SELF_HANDLING_PROPERTY, "true"))));
        assertEquals(handlers, PeriodicPostProcessor.withSelfHandlingPeriodicTypes(
                handlers, springBeans, new SimplePropertySource(Map.of(AUTO_START_SELF_HANDLING_PROPERTY, "false"))));
    }

    private static boolean started(Fluxzero fluxzero, Class<?> payloadType) {
        return fluxzero.messageScheduler().getSchedule(payloadType.getName()).isPresent();
    }

    private static AnnotationConfigApplicationContext context(boolean enabled) {
        var context = new AnnotationConfigApplicationContext();
        Map<String, Object> properties = new HashMap<>(Map.of("periodicScanTest", "true"));
        properties.put(AUTO_START_SELF_HANDLING_PROPERTY, Boolean.toString(enabled));
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("periodicScanTest", properties));
        context.register(ScanConfig.class);
        context.refresh();
        return context;
    }

    @Configuration
    @ConditionalOnProperty("periodicScanTest")
    @Import(FluxzeroSpringConfig.class)
    @ComponentScan(basePackageClasses = PeriodicScanPayloads.class)
    static class ScanConfig {
        @Autowired
        void configure(FluxzeroBuilder builder) {
            builder.makeApplicationInstance(false);
        }
    }
}
